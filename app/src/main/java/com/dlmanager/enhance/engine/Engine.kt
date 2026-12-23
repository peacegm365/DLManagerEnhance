package com.dlmanager.enhance.engine

import android.content.Context
import android.os.Bundle
import android.util.Base64
import com.dlmanager.enhance.xposed.Trace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * HTTP/HTTPS 下载在宿主进程内运行，参考 aria2 的任务调度与 AB 的分段文件写入。
 *
 * - `split` / `min-split-size` / `max-connection-per-server`：Range 分段与并发连接
 * - `max-concurrent-downloads`：全局任务许可证，排队任务保持 QUEUED
 * - `max-overall-download-limit` / `max-download-limit`：全局与单任务令牌桶
 * - `max-tries` / `retry-wait` / `connect-timeout` / `timeout`：重试与超时
 * - `all-proxy` / `no-proxy` / `user-agent` / `referer` / `http-accept-gzip`
 * - `continue` + `auto-save-session`：分段游标与会话文件（等价 save-session/input-file）
 */
object Engine {
    private const val MAX_RETRY_WAIT_MS = 30_000L
    private class InvalidZipException(message: String) : IOException(message)

    enum class State { IDLE, QUEUED, CONNECTING, DOWNLOADING, PAUSED, COMPLETED, ERROR }

    class Segment(val from: Long, @Volatile var to: Long, @Volatile var current: Long) {
        // Accessed under the task's segment lock by the writer and planner.
        internal var pending: Int = 0
        internal var requestStart = 0L
        internal var requestOffset = 0L

        internal fun rate(now: Long): Double {
            val elapsed = now - requestStart
            return if (elapsed < 1_500_000_000L) 0.0 else (current - requestOffset) * 1e9 / elapsed
        }

        val length: Long get() = if (to >= from) to - from + 1 else 0
        /** 0 未开始 / 1 连接中 / 2 接收数据 / 3 完成 / 4 失败 */
        @Volatile var status: Int = 0
        val finished: Boolean get() = to >= from && current > to
    }

    class Task(
        val id: Long,
        var hostId: Long,
        val url: String,
        var folder: String,
        var name: String,
        val headers: Map<String, String>?,
    ) {
        @Volatile internal var nameResolved = false
        internal var automaticName = false
        @Volatile var state: State = State.IDLE
        @Volatile var total: Long = -1L
        @Volatile var speed: Long = 0L
        @Volatile var activeConnections: Int = 0
        @Volatile var errorMessage: String? = null
        @Volatile var rangeSupported: Boolean = true
        @Volatile var job: Job? = null
        @Volatile var configuredConnections: Int = 0
        val segments = mutableListOf<Segment>()
        val writer = Mutex()
        val partsDir: File get() = File(folder, ".dlmen-parts-$id")

        val path: File get() = File(folder, name)

        fun downloadedSize(): Long = synchronized(segments) {
            var sum = 0L
            for (s in segments) {
                val pos = if (s.to >= s.from) s.current.coerceAtMost(s.to + 1) else s.current
                sum += (pos - s.from).coerceAtLeast(0)
            }
            sum
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = SupervisorJob(scope.coroutineContext[Job])
    private val downloadScope = CoroutineScope(scope.coroutineContext + downloads)
    private val lock = Any()

    fun stopIfIdle(): Boolean = synchronized(lock) {
        if (downloads.children.any { !it.isCompleted }) return false
        scope.coroutineContext[Job]?.cancel()
        true
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false
    @Volatile private var permits: Semaphore = Semaphore(3)
    @Volatile private var settings: Settings.Values = Settings.Values()

    private val tasks = LinkedHashMap<Long, Task>()
    private val deletedHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val lastBytes = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val taskBuckets = java.util.concurrent.ConcurrentHashMap<Long, Bucket>()
    private val globalBucket = Bucket()
    private var nextId = 1L
    private val clientLock = Any()
    private var clientCache: OkHttpClient? = null
    private var rangeClient: OkHttpClient? = null
    private var clientKey: String? = null

    // ------------------------------------------------------------------ 生命周期

    fun ensureInit(context: Context): Boolean {
        if (initialized) return true
        synchronized(lock) {
            if (initialized) return true
            appContext = context.applicationContext
            settings = runCatching { Settings.load() }
                .onFailure { Trace.log("engine: settings unavailable at init ($it)") }
                .getOrDefault(Settings.Values())
            applySettings(settings)
            initialized = true
            runCatching { restore(context) }.onFailure { Trace.log("session restore failed", it) }
            scope.launch { sampler() }
            Trace.log("engine ready: ${settings.asMap().size} options")
            return true
        }
    }

    @Synchronized
    fun applySettings(v: Settings.Values) {
        settings = v
        permits = Semaphore(v.int("max-concurrent-downloads").coerceIn(1, 32))
        globalBucket.limit = v.bytes("max-overall-download-limit")
        Trace.setEnabled(v.debugLog)
    }

    fun applySettings() = applySettings(runCatching { Settings.load() }.getOrDefault(settings))

    // ------------------------------------------------------------------ HTTP 客户端

    /** 客户端随连接类选项变化重建（超时 / 代理），其余设置不需要重建 */
    private fun client(task: Task, parallel: Boolean = false): OkHttpClient = synchronized(clientLock) {
        val options = settings
        val proxy = if (bypassProxy(task.url)) null else options.get("all-proxy").trim()
        val timeoutKey = "${options.int("connect-timeout")}/${options.int("timeout")}/$proxy"
        if (clientKey == timeoutKey) (if (parallel) rangeClient else clientCache)?.let { return it }
        val builder = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply {
                maxRequests = Int.MAX_VALUE
                maxRequestsPerHost = Int.MAX_VALUE
            })
            .connectTimeout(options.int("connect-timeout").toLong(), TimeUnit.SECONDS)
            .readTimeout(options.int("timeout").toLong(), TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(64, 5, TimeUnit.MINUTES))
        if (proxy == null) builder.proxy(Proxy.NO_PROXY)
        else if (proxy.isNotEmpty()) runCatching { builder.proxy(parseProxy(proxy)) }
        val built = builder.build()
        clientCache = built
        // aria2-next HttpTask::startWorker uses independent TCP connections for parallel Range.
        val ranges = built.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()
        rangeClient = ranges
        clientKey = timeoutKey
        if (parallel) ranges else built
    }

    private fun parseProxy(raw: String): Proxy {
        val text = if (raw.contains("://")) raw else "http://$raw"
        val uri = java.net.URI(text)
        val port = if (uri.port > 0) uri.port else 8080
        val type = when (uri.scheme?.lowercase()) {
            "socks", "socks5", "socks5h" -> Proxy.Type.SOCKS
            else -> Proxy.Type.HTTP
        }
        return Proxy(type, InetSocketAddress(uri.host, port))
    }

    private fun bypassProxy(url: String): Boolean {
        val hosts = settings.get("no-proxy").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (hosts.isEmpty()) return false
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return false
        return hosts.any { host == it.lowercase() || host.endsWith(".${it.lowercase()}") }
    }

    // ------------------------------------------------------------------ 任务

    fun addTask(
        url: String,
        folder: String,
        name: String,
        headers: Map<String, String>?,
        connections: Int?,
        speedLimit: Long,
        hostId: Long,
        automaticName: Boolean = false,
    ): Long {
        val ctx = appContext ?: return -1L
        ensureInit(ctx)
        // 设置页在 UI 进程改值后，provider 侧的引擎缓存必须刷新，否则本次任务仍用旧参数
        runCatching { applySettings(Settings.load()) }
            .onFailure { Trace.log("addTask: refresh settings FAIL: $it") }
        if (hostId >= 0) {
            mappedTask(hostId)?.let { id ->
                val existing = task(id)
                if (existing != null) {
                    if (existing.state != State.COMPLETED) resume(id)
                    return id
                }
            }
        }
        val task = synchronized(lock) {
            val id = nextId++
            // aria2 `dir`：设置了绝对路径就以它为准（覆盖宿主传入的目录）
            val configuredDir = settings.get("dir").trim()
            val targetFolder = if (configuredDir.startsWith("/")) configuredDir else folder
            val t = Task(id, hostId, url, targetFolder, name, headers)
            t.automaticName = automaticName
            t.configuredConnections = minOf(settings.int("split"), connections ?: settings.int("max-connection-per-server"))
            val limit = if (speedLimit > 0) speedLimit else settings.bytes("max-download-limit")
            if (limit > 0) taskBuckets.getOrPut(id) { Bucket() }.limit = limit
            tasks[id] = t
            t
        }
        if (hostId >= 0) rememberTask(hostId, task.id)
        runCatching { File(task.folder).mkdirs() }
        // aria2: allow-overwrite / auto-file-renaming 决定同名文件的处理方式
        if (!automaticName) task.name = resolveConflict(File(task.folder, task.name))
        Trace.log("addTask id=${task.id} host=$hostId name=${task.name}")
        launch(task)
        save()
        return task.id
    }

    /**
     * 同名文件处理（对应 aria2 `allow-overwrite` / `auto-file-renaming`）：
     * 允许覆盖 → 原样返回；否则自动加序号 name.1.ext。
     */
    private fun resolveConflict(target: File): String {
        val name = target.name
        if (!target.exists()) return name
        if (settings.bool("allow-overwrite")) return name
        if (!settings.bool("auto-file-renaming")) {
            // 既不覆盖也不重命名：沿用原文件继续写（等价于只续传）
            return name
        }
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var index = 1
        while (index < 10000) {
            val candidate = "$base.$index$ext"
            if (!File(target.parentFile, candidate).exists()) return candidate
            index++
        }
        return name
    }

    private fun launch(task: Task) = synchronized(task) {
        val previous = task.job
        if (previous?.isActive == true || task.state == State.COMPLETED) return@synchronized
        task.state = State.QUEUED
        task.job = downloadScope.launch {
            try {
                val gate = permits
                gate.acquire()
                try {
                    task.writer.withLock { runTask(task) }
                } finally {
                    gate.release()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                synchronized(task) {
                    if (isActive) {
                        task.errorMessage = t.message ?: t.javaClass.simpleName
                        task.state = State.ERROR
                        Trace.log("task ${task.id} failed: ${task.errorMessage}")
                    }
                }
            } finally {
                save()
            }
        }
    }

    private suspend fun runTask(task: Task, zipRetries: Int = 0) {
        val runContext = currentCoroutineContext()
        synchronized(task) {
            runContext.ensureActive()
            task.errorMessage = null
            task.state = State.CONNECTING
        }
        if (task.total < 0 || task.segments.isEmpty()) probe(task)
        runContext.ensureActive()
        val dynamic = settings.bool("dynamic-split")
        val minSplit = Settings.parseSize(settings.get("min-split-size")).coerceIn(64L shl 10, 1L shl 30)
        val lanes = plan(task, minSplit, dynamic)
        task.partsDir.mkdirs()
        val parallel = task.rangeSupported && lanes > 1
        val http = client(task, parallel)
        Trace.log("task ${task.id} lanes=$lanes protocol=${if (parallel) "http/1.1" else "auto"}")
        synchronized(task) {
            runContext.ensureActive()
            task.state = State.DOWNLOADING
        }
        coroutineScope {
            repeat(lanes) {
                launch {
                    var previous: Segment? = null
                    while (true) {
                        val seg = synchronized(task.segments) {
                            val next = task.segments.firstOrNull { it.status == 0 }
                                ?: if (parallel && dynamic) splitTail(task, minSplit, previous) else null
                            next?.apply {
                                status = 1
                            }
                        } ?: break
                        downloadSegment(task, seg, partFile(task, seg), http)
                        previous = seg
                    }
                }
            }
        }
        runContext.ensureActive()
        val segments = synchronized(task.segments) { task.segments.toList() }
        if (segments.any { it.current != it.to + 1 || it.status != 3 }) throw IOException("incomplete download")
        if (task.total < 0) task.total = task.downloadedSize()
        try {
            assemble(task, segments, segments.map { partFile(task, it) }, runContext)
        } catch (e: InvalidZipException) {
            if (zipRetries >= 1) throw e
            Trace.log("task ${task.id}: invalid ZIP after download, retrying once")
            task.partsDir.deleteRecursively()
            synchronized(task.segments) { task.segments.clear() }
            task.total = -1L
            runTask(task, zipRetries + 1)
            return
        }
        task.partsDir.deleteRecursively()
        Trace.log("task ${task.id} completed ${task.downloadedSize()}/${task.total} -> ${task.path.absolutePath}")
    }

    private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")

    private fun checkRange(response: okhttp3.Response, start: Long, end: Long, total: Long) {
        if (response.code != 206 || response.header("Content-Range") != "bytes $start-$end/$total") {
            throw IOException("HTTP ${response.code}: mismatched response range")
        }
    }

    /** Range 探测总长与分段支持（等价 aria2 的 HEAD/Range 探测） */
    private fun probe(task: Task) {
        var serverName: String? = null
        fun attempt(useRange: Boolean): Pair<Long, Boolean>? {
            val builder = Request.Builder().url(task.url)
            applyHeaders(builder, task)
            if (useRange) builder.header("Range", "bytes=0-0")
            val request = builder.build()
            return runCatching {
                client(task).newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        serverName = Names.fromContentDisposition(resp.header("Content-Disposition"))?.takeIf(Names::isValid)
                    }
                    if (resp.code == 206) {
                        if (!useRange) return@use null
                        val range = contentRange.matchEntire(resp.header("Content-Range").orEmpty())
                        val total = range?.groupValues?.get(3)?.toLongOrNull() ?: -1L
                        if (total > 0 && range?.groupValues?.get(1) == "0" && range.groupValues[2] == "0") {
                            total to true
                        } else null
                    } else if (resp.code == 200) {
                        (resp.header("Content-Length")?.toLongOrNull() ?: -1L) to false
                    } else null
                }
            }.onFailure { Trace.log("probe ${task.id} failed: $it") }.getOrNull()
        }
        val result = attempt(true) ?: attempt(false)
        if (task.automaticName && !task.nameResolved) {
            task.name = resolveConflict(File(task.folder, serverName ?: task.name))
            task.nameResolved = true
        }
        if (result != null) {
            task.total = result.first
            task.rangeSupported = result.second
            Trace.log("probe ${task.id} total=${result.first} range=${result.second}")
        } else {
            task.total = -1L
            task.rangeSupported = false
            Trace.log("probe ${task.id} unknown length, single connection")
        }
    }

    private fun partFile(task: Task, seg: Segment) = File(task.partsDir, seg.from.toString())

    private fun plan(task: Task, minSplit: Long, dynamic: Boolean): Int = synchronized(task.segments) {
        val segments = task.segments
        val lanes = if (task.total > 0 && task.rangeSupported) minOf(
            task.configuredConnections, (task.total / minSplit).coerceIn(1, 64).toInt(),
        ).coerceAtLeast(1) else 1
        val resume = settings.bool("continue") && task.rangeSupported && segments.isNotEmpty() &&
            segments.last().to == task.total - 1
        if (!resume) {
            segments.clear()
            task.partsDir.deleteRecursively()
            // AB-style balanced initial ranges, with the existing minimum and lane cap.
            val size = task.total.coerceAtLeast(0) / lanes
            var start = 0L
            repeat(lanes) { index ->
                val end = start + size + if (index < task.total % lanes) 1 else 0
                segments += Segment(start, end - 1, start)
                start = end
            }
        }
        for (seg in segments) {
            val file = partFile(task, seg)
            val length = file.length()
            if (length > seg.length) file.delete()
            seg.current = seg.from + if (file.isFile && length <= seg.length) length else 0L
            seg.status = if (seg.finished && file.isFile) 3 else 0
        }
        // Resume at the saved offsets, even when the connection count changed.
        while (resume && dynamic && segments.count { it.status == 0 } < lanes) {
            splitTail(task, minSplit) ?: break
        }
        lanes
    }

    // Called under the segment lock. Pending writes stay with the original worker.
    private fun splitTail(task: Task, least: Long, helper: Segment? = null): Segment? {
        if (!task.rangeSupported || task.total <= 0) return null
        val now = System.nanoTime()
        val rate = if (globalBucket.limit == 0L && (taskBuckets[task.id]?.limit ?: 0L) == 0L)
            helper?.rate(now) ?: 0.0 else 0.0
        fun weight(s: Segment): Double {
            val speed = if (s.status == 2) s.rate(now) else 0.0
            return if (speed > 0 && rate >= 1.5 * speed) minOf(4.0, rate / speed) else 1.0
        }
        fun remaining(s: Segment) = s.to + 1 - s.current - s.pending
        val target = task.segments.asSequence()
            .filter { it.status in 0..2 && remaining(it) / 2 >= least }
            .maxByOrNull { remaining(it) * weight(it) } ?: return null
        val start = target.current + target.pending
        val end = target.to + 1
        val bytes = end - start
        val ratio = weight(target)
        val keep = if (ratio == 1.0) bytes - bytes / 2 else (bytes / (1 + ratio)).toLong().coerceAtLeast(least)
        var cut = start + keep
        val aligned = cut - cut % 4096
        if (aligned >= start + least) cut = aligned
        target.to = cut - 1
        return Segment(cut, end - 1, cut).also { task.segments.add(task.segments.indexOf(target) + 1, it) }
    }

    private suspend fun downloadSegment(task: Task, seg: Segment, partFile: File, http: OkHttpClient) {
        var attempt = 0
        val maxTries = settings.int("max-tries").let { if (it <= 0) Int.MAX_VALUE else it }
        val runContext = currentCoroutineContext()
        while (!seg.finished || !partFile.isFile) {
            runContext.ensureActive()
            try {
                seg.status = 1
                val builder = Request.Builder().url(task.url)
                applyHeaders(builder, task)
                seg.requestOffset = seg.current
                seg.requestStart = System.nanoTime()
                val requestedEnd = seg.to
                if (task.rangeSupported) builder.header("Range", "bytes=${seg.current}-$requestedEnd")
                else seg.current = seg.from
                http.newCall(builder.build()).execute().use { resp ->
                    if (task.rangeSupported) checkRange(resp, seg.current, requestedEnd, task.total)
                    else if (resp.code != 200) throw IOException("HTTP ${resp.code}")
                    if (!resp.header("Content-Encoding", "identity").equals("identity", true)) {
                        throw IOException("unexpected HTTP content encoding")
                    }
                    seg.status = 2
                    synchronized(task) { task.activeConnections++ }
                    try {
                        val input = resp.body.byteStream()
                        val buffer = ByteArray(64 * 1024)
                        RandomAccessFile(partFile, "rw").use { out ->
                            val offset = seg.current - seg.from
                            out.setLength(offset)
                            out.seek(offset)
                            while (true) {
                                runContext.ensureActive()
                                val read = input.read(buffer)
                                runContext.ensureActive()
                                if (read < 0) break
                                val count = synchronized(task.segments) {
                                    if (task.total >= 0 && read > requestedEnd - seg.current + 1) {
                                        throw IOException("response exceeded requested range")
                                    }
                                    val remaining = if (task.total >= 0) seg.to + 1 - seg.current else read.toLong()
                                    minOf(read.toLong(), remaining).toInt().also { seg.pending = it }
                                }
                                try {
                                    out.write(buffer, 0, count)
                                } catch (e: IOException) {
                                    synchronized(task.segments) { seg.pending = 0 }
                                    out.setLength(seg.current - seg.from)
                                    throw e
                                }
                                synchronized(task.segments) {
                                    seg.current += count
                                    seg.pending = 0
                                }
                                throttle(task, count)
                                if (seg.to < requestedEnd && seg.finished) break
                            }
                            synchronized(task.segments) {
                                if (task.total < 0) seg.to = seg.current - 1
                                else if (seg.current != seg.to + 1) throw IOException("incomplete HTTP response")
                            }
                        }
                    } finally {
                        synchronized(task) { task.activeConnections-- }
                    }
                }
                seg.status = 3
                return
            } catch (e: IOException) {
                runContext.ensureActive()
                // 如果读取最后一个字节之后仍然出错，就不能把这次响应判为成功。
                if (seg.finished) {
                    partFile.delete()
                    seg.current = seg.from
                }
                if (++attempt >= maxTries) {
                    seg.status = 4
                    throw e
                }
                seg.status = 1
                Trace.log("segment ${task.id}[${seg.from}-${seg.to}] try $attempt: ${e.message}")
                delay(minOf(settings.int("retry-wait").toLong() * 1000L, MAX_RETRY_WAIT_MS))
            }
        }
        seg.status = 3
    }

    /** 拼接到同一文件系统上的临时文件，再发布完整目标。 */
    private fun assemble(task: Task, segments: List<Segment>, parts: List<File>, runContext: kotlin.coroutines.CoroutineContext) {
        val target = task.path
        val tmp = File(task.partsDir, "assembled")
        RandomAccessFile(tmp, "rw").use { out ->
            out.setLength(if (settings.get("file-allocation").equals("prealloc", true)) task.total else 0L)
            val buffer = ByteArray(256 * 1024)
            var written = 0L
            for ((i, seg) in segments.withIndex()) {
                val part = parts[i]
                if (seg.from != written || !part.isFile || part.length() != seg.length) {
                    throw IOException("invalid part $i")
                }
                part.inputStream().use { input ->
                    while (true) {
                        runContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        written += read
                    }
                }
            }
            if (written != task.total) throw IOException("assembled length mismatch")
        }
        if (DownloadIntegrity.isZipDownload(target.name, task.url) && !DownloadIntegrity.isCompleteZip(tmp)) {
            throw InvalidZipException("downloaded ZIP failed directory or CRC validation")
        }
        synchronized(task) {
            runContext.ensureActive()
            if (!tmp.renameTo(target)) throw IOException("cannot publish download")
            task.speed = 0L
            task.state = State.COMPLETED
        }
    }

    private suspend fun throttle(task: Task, bytes: Int) {
        val wait = maxOf(globalBucket.delayFor(bytes), taskBuckets[task.id]?.delayFor(bytes) ?: 0L)
        if (wait > 0) delay(wait)
    }

    private fun applyHeaders(builder: Request.Builder, task: Task) {
        var hasUa = false
        var hasReferer = false
        task.headers?.forEach { (key, value) ->
            if (key.equals("Host", true)) return@forEach
            if (key.equals("User-Agent", true)) hasUa = true
            if (key.equals("Referer", true)) hasReferer = true
            runCatching { builder.header(key, value) }
        }
        builder.removeHeader("Range")
        builder.header("Accept-Encoding", "identity")
        if (!hasUa) builder.header("User-Agent", settings.get("user-agent").ifBlank { DEFAULT_UA })
        if (!hasReferer && settings.get("referer").isNotBlank()) {
            builder.header("Referer", settings.get("referer"))
        }
        if (settings.bool("http-no-cache")) {
            builder.header("Cache-Control", "no-cache")
            builder.header("Pragma", "no-cache")
        }
    }

    // ------------------------------------------------------------------ 控制

    fun task(id: Long): Task? = synchronized(lock) { tasks[id] }

    fun pause(id: Long) {
        val task = task(id) ?: return
        synchronized(task) {
            if (task.state == State.COMPLETED) return
            task.job?.cancel()
            task.state = State.PAUSED
            task.speed = 0L
        }
        Trace.log("pause $id at ${task.downloadedSize()}/${task.total}")
        save()
    }

    fun resume(id: Long) {
        val task = task(id) ?: return
        if (task.state == State.DOWNLOADING || task.state == State.QUEUED) return
        if (task.state == State.COMPLETED) return
        launch(task)
    }

    fun deleteHostTask(hostId: Long, context: Context?, removeFile: Boolean = false) {
        if (hostId < 0) return
        deletedHosts.add(hostId)
        val id = mappedTask(hostId) ?: return
        remove(id, removeFile)
        mapping(context)?.edit()?.remove(hostId.toString())?.apply()
    }

    fun remove(id: Long, removeFile: Boolean) {
        val task = synchronized(lock) { tasks.remove(id) } ?: return
        synchronized(task) {
            task.job?.cancel()
            task.state = State.PAUSED
        }
        taskBuckets.remove(id)
        downloadScope.launch {
            task.writer.withLock {
                task.partsDir.deleteRecursively()
                if (removeFile) task.path.delete()
            }
        }
        Trace.log("remove $id removeFile=$removeFile")
        save()
    }

    fun isQueued(id: Long): Boolean = task(id)?.state == State.QUEUED

    fun setTaskSpeedLimit(id: Long, bytesPerSec: Long) {
        taskBuckets.getOrPut(id) { Bucket() }.limit = bytesPerSec.coerceAtLeast(0L)
    }

    fun stateOf(id: Long): State = task(id)?.state ?: State.IDLE

    fun downloadedSize(id: Long): Long = task(id)?.downloadedSize() ?: 0L

    // ------------------------------------------------------------------ 分段快照

    fun partSnapshot(context: Context, hostId: Long): Bundle {
        val result = Bundle()
        val id = mappedTask(hostId) ?: return result
        val task = task(id) ?: return result
        val segments = synchronized(task.segments) { task.segments.toList() }
        if (segments.isEmpty()) return result
        val starts = LongArray(segments.size)
        val ends = LongArray(segments.size)
        val currents = LongArray(segments.size)
        val statuses = IntArray(segments.size)
        segments.forEachIndexed { index, seg ->
            starts[index] = seg.from
            ends[index] = seg.to
            currents[index] = if (seg.finished) seg.to + 1 else seg.current
            statuses[index] = when {
                task.state == State.COMPLETED -> 3
                seg.finished -> 3
                seg.status == 4 -> 4
                task.state == State.DOWNLOADING && seg.status == 2 -> 2
                (task.state == State.CONNECTING || task.state == State.DOWNLOADING) && seg.status == 1 -> 1
                else -> 0
            }
        }
        result.putBoolean("found", true)
        result.putBoolean("completed", task.state == State.COMPLETED)
        result.putLongArray("starts", starts)
        result.putLongArray("ends", ends)
        result.putLongArray("currents", currents)
        result.putIntArray("statuses", statuses)
        result.putInt("active", segments.count { it.status == 1 || it.status == 2 })
        result.putInt("configured", task.configuredConnections)
        if (Names.isGenerated(task.name)) {
            Names.fromUrl(task.url)?.let { result.putString("display_name", it) }
        }
        return result
    }

    // ------------------------------------------------------------------ 宿主映射

    private fun mapping(context: Context?) =
        (context ?: appContext)?.getSharedPreferences("engine_host_mapping", Context.MODE_PRIVATE)

    fun mappedTask(hostId: Long): Long? {
        if (hostId < 0) return null
        val id = mapping(null)?.getLong(hostId.toString(), -1L) ?: -1L
        return if (id >= 0) id else null
    }

    fun rememberTask(hostId: Long, id: Long): Boolean = hostId >= 0 &&
        (mapping(null)?.edit()?.putLong(hostId.toString(), id)?.commit() == true)

    // ------------------------------------------------------------------ 速度采样

    private suspend fun sampler() {
        var lastAt = System.currentTimeMillis()
        while (true) {
            delay(1000)
            val now = System.currentTimeMillis()
            val elapsed = (now - lastAt).coerceAtLeast(1L)
            lastAt = now
            for (task in synchronized(lock) { tasks.values.toList() }) {
                if (task.state != State.DOWNLOADING) {
                    if (task.state != State.QUEUED) task.speed = 0L
                    continue
                }
                val downloaded = task.downloadedSize()
                val previous = lastBytes.put(task.id, downloaded) ?: downloaded
                val instant = ((downloaded - previous).coerceAtLeast(0L)) * 1000L / elapsed
                task.speed = (task.speed * 2 + instant) / 3
            }
        }
    }

    // ------------------------------------------------------------------ 会话持久化

    private fun sessionFile(context: Context?) =
        (context ?: appContext)?.let { File(it.filesDir, "engine/session.tsv") }

    @Synchronized
    private fun save() {
        val file = sessionFile(null) ?: return
        val snapshot = synchronized(lock) { tasks.values.toList() }
        runCatching {
            file.parentFile?.mkdirs()
            val text = buildString {
                appendLine("v1")
                appendLine("next=$nextId")
                for (task in snapshot) {
                    if (task.state == State.COMPLETED) continue
                    val segments = synchronized(task.segments) {
                        task.segments.joinToString(",") { "${it.from}:${it.to}:${it.current}" }
                    }
                    val headers = task.headers?.entries?.joinToString("\n") { "${it.key}=${it.value}" } ?: ""
                    append(
                        listOf(
                            task.id.toString(),
                            task.hostId.toString(),
                            task.state.name,
                            task.total.toString(),
                            b64(task.folder),
                            b64(task.name),
                            b64(task.url),
                            b64(headers),
                            segments.ifBlank { "-" },
                        ).joinToString("|")
                    )
                    appendLine()
                }
            }
            file.writeText(text)
        }.onFailure { Trace.log("session save failed: $it") }
    }

    private fun restore(context: Context) {
        val file = sessionFile(context) ?: return
        if (!file.exists()) return
        val lines = runCatching { file.readLines() }.getOrNull() ?: return
        nextId = maxOf(nextId, lines.getOrNull(1)?.substringAfter("next=")?.toLongOrNull() ?: 1L)
        if (!settings.bool("auto-save-session")) return
        val restored = ArrayList<Task>()
        for (line in lines.drop(2)) {
            if (line.isBlank()) continue
            val parts = line.split("|")
            if (parts.size < 9) continue
            val id = parts[0].toLongOrNull() ?: continue
            val hostId = parts[1].toLongOrNull() ?: -1L
            val folder = unb64(parts[4])
            val name = unb64(parts[5])
            val url = unb64(parts[6])
            if (url.isBlank() || name.isBlank()) continue
            val headerText = unb64(parts[7])
            val headers = if (headerText.isBlank()) null else headerText.lineSequence()
                .mapNotNull { row ->
                    val at = row.indexOf('=')
                    if (at <= 0) null else row.substring(0, at) to row.substring(at + 1)
                }.toMap()
            val task = Task(id, hostId, url, folder, name, headers)
            // 旧 session 不记录 Range 支持；恢复时先重新探测。
            task.state = State.PAUSED
            val segText = parts[8]
            if (segText != "-") {
                for (item in segText.split(",")) {
                    val fields = item.split(":")
                    if (fields.size != 3) continue
                    val from = fields[0].toLongOrNull() ?: continue
                    val to = fields[1].toLongOrNull() ?: continue
                    val current = fields[2].toLongOrNull() ?: continue
                    task.segments += Segment(from, to, current)
                }
            }
            // Saved ranges include completed parts and dynamically reassigned tails.
            task.configuredConnections = minOf(settings.int("split"), settings.int("max-connection-per-server"))
            restored += task
            if (id >= nextId) nextId = id + 1
        }
        if (restored.isEmpty()) return
        synchronized(lock) { for (task in restored) tasks[task.id] = task }
        Trace.log("session restored ${restored.size} tasks")
    }

    private fun b64(value: String) =
        Base64.encodeToString(value.toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE)

    private fun unb64(value: String) =
        runCatching { String(Base64.decode(value, Base64.NO_WRAP or Base64.URL_SAFE)) }.getOrDefault("")

    /** 令牌桶：返回需要等待的毫秒数 */
    private class Bucket {
        @Volatile var limit: Long = 0
        private var nextFree = 0L

        fun delayFor(bytes: Int): Long {
            val rate = limit
            if (rate <= 0L) return 0L
            synchronized(this) {
                val now = System.nanoTime()
                val base = if (nextFree > now) nextFree else now
                nextFree = base + bytes.toLong() * 1_000_000_000L / rate
                return (base - now) / 1_000_000L
            }
        }
    }

    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
}