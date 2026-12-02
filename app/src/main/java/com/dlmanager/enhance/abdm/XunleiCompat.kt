package com.dlmanager.enhance.abdm

import android.content.Context
import android.os.Environment
import com.dlmanager.enhance.xposed.Trace
import ir.amirab.downloader.downloaditem.DownloadJobStatus
import ir.amirab.downloader.downloaditem.DownloadStatus
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 迅雷 SDK → ABDM 的桥。
 *
 * 关键时序（RE 自 XLDownloadThread.startTask）：
 *  1. createP2spTask(param, outTaskId)   —— 只是建句柄
 *  2. setHttpHeaderProperty(tid,k,v) × N —— 逐个补 HTTP 头（UA/Referer/Cookie…）
 *  3. setFileName / setTaskUidWithPid / … —— 各种属性
 *  4. startTask(tid)                     —— 真正开始
 *  5. getTaskInfo(tid, …) × N            —— 轮询进度
 *  6. stopTask / releaseTask
 *
 * 所以 ABDM 任务必须**等到 startTask** 才创建，否则 headers 拿不到（CDN 会返回 408/403）。
 */
object XunleiCompat {
    /** 迅雷 SDK 成功码 */
    const val LXL_SUCCESS = 9000
    private const val LXL_FAIL = 1

    /** getTaskInfo 采样诊断：限频记录上报给上层的值 */
    private val lastInfoLog = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    // 迅雷任务状态（XLConstant$XLTaskStatus）
    private const val TASK_IDLE = 0
    private const val TASK_RUNNING = 1
    private const val TASK_SUCCESS = 2
    private const val TASK_FAILED = 3
    private const val TASK_STOPPED = 4

    /** 一个迅雷任务：参数先收集，startTask 时才交给 ABDM */
    class TaskEntry(
        val url: String,
        var name: String,
        var folder: String,
        val hostId: Long,
    ) {
        @Volatile
        var abdmId: Long = -1L
        /** 探测到的总大小（ABDM item.contentLength 常为 0，用它兜底，避免 mFileSize 被当成已完成） */
        @Volatile
        var fileSize: Long = 0L

        /** 迅雷后置设置的 HTTP 头 */
        val headers = ConcurrentHashMap<String, String>()

        @Volatile
        var removeFileOnRelease: Boolean = false
        @Volatile
        var deletedOnRelease: Boolean = false
        @Volatile
        var pendingSpeedLimit: Long = 0L
    }

    private val tasks = ConcurrentHashMap<Long, TaskEntry>()
    private val tidGen = AtomicLong(1000)

    // 速度采样
    private val lastBytes = ConcurrentHashMap<Long, Long>()
    private val lastTick = ConcurrentHashMap<Long, Long>()
    private val curSpeed = ConcurrentHashMap<Long, Long>()

    @Volatile
    private var appCtx: Context? = null

    fun attach(context: Context) {
        appCtx = context.applicationContext
        runCatching { AbdmEngine.ensureInit(context) }
            .onFailure { Trace.log("engine init failed", it) }
    }

    val taskCount: Int get() = tasks.size

    /** 该 taskId 是否由本引擎持有（否则是原生迅雷任务，必须放行） */
    fun hasTask(tid: Long): Boolean = tasks.containsKey(tid)

    // ------------------------------------------------------------------ 1) 建句柄

    fun createP2spTask(context: Context?, param: Any, getTaskId: Any?, hostId: Long, requestedName: String?): Int {
        return runCatching {
            attach(context ?: appCtx ?: return LXL_FAIL)

            val url = str(param, "mUrl") ?: return LXL_FAIL
            if (url.isBlank()) return LXL_FAIL

            val rawFileName = str(param, "mFileName")
            val rawFilePath = str(param, "mFilePath")

            var folder = rawFilePath?.takeIf { it.isNotBlank() }
            var name = rawFileName?.takeIf { it.isNotBlank() }
            if (name == null && folder != null) {
                val f = File(folder)
                if (f.extension.isNotEmpty()) {
                    name = f.name
                    folder = f.parent
                }
            }

            // 目录优先级：用户设置的存储目录 > 迅雷传入 > 系统 Download
            val configured = AbdmSettings.load().downloadDir
            if (configured.isNotBlank()) folder = configured
            else if (folder.isNullOrBlank()) folder = defaultDownloadDir()
            folder = normalizeDir(folder)
            runCatching { File(folder!!).mkdirs() }

            if (name.isNullOrBlank()) name = guessNameFromUrl(url)
            if (DownloadName.isGenerated(name)) name = DownloadName.fromUrl(url) ?: name
            // An explicit file:// destination is the name chosen in the host dialog.
            // Never replace it with a name inferred from the URL.
            requestedName?.takeIf {
                it.isNotBlank() && it != "." && it != ".." && it == File(it).name &&
                    ir.amirab.util.FileNameValidator.isValidFileName(it)
            }?.let { name = it }

            // param 里的 cookie / referer 也先收下
            val cookie = str(param, "mCookie")
            val refUrl = str(param, "mRefUrl")
            val user = str(param, "mUser")
            val pass = str(param, "mPass")

            val tid = tidGen.incrementAndGet()
            val entry = TaskEntry(url, name!!, folder!!, hostId)
            if (!cookie.isNullOrBlank()) entry.headers["Cookie"] = cookie
            if (!refUrl.isNullOrBlank()) entry.headers["Referer"] = refUrl
            if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
                val token = android.util.Base64.encodeToString(
                    "$user:$pass".toByteArray(), android.util.Base64.NO_WRAP
                )
                entry.headers["Authorization"] = "Basic $token"
            }
            tasks[tid] = entry
            if (getTaskId != null) setField(getTaskId, "mTaskId", tid)
            Trace.log("createP2spTask tid=$tid name=$name folder=$folder (task deferred to startTask)")
            LXL_SUCCESS
        }.onFailure { Trace.log("createP2spTask failed", it) }.getOrDefault(LXL_FAIL)
    }

    // ------------------------------------------------------------------ 2) 属性/头

    /** setHttpHeaderProperty(tid, key, value)：收集起来给 ABDM 用 */
    fun setHeader(tid: Long, key: String?, value: String?) {
        val e = tasks[tid] ?: return
        if (key.isNullOrBlank()) return
        // Host 交给 OkHttp 自己算，强行设置会打乱重定向
        if (key.equals("Host", true)) return
        if (value.isNullOrBlank()) e.headers.remove(key) else e.headers[key] = value
        Trace.log("setHeader tid=$tid $key=${if (key.equals("Cookie", true)) "<len ${value?.length}>" else value}")
    }

    // ------------------------------------------------------------------ 3) 启动（此时才建 ABDM 任务）

    fun startTask(tid: Long): Int {
        val e = tasks[tid] ?: return LXL_FAIL
        return runCatching {
            if (e.abdmId < 0) {
                File(e.folder).mkdirs()
                val headers = if (e.headers.isEmpty()) null else HashMap(e.headers)
                Trace.log("startTask tid=$tid -> addTask headers=${headers?.keys}")
                val id = AbdmEngine.addTask(
                    url = e.url,
                    folder = e.folder,
                    name = e.name,
                    headers = headers,
                    connections = null,
                    speedLimit = e.pendingSpeedLimit,
                    hostId = e.hostId,
                )
                if (id < 0) {
                    Trace.log("startTask: ABDM addTask FAILED tid=$tid")
                    return@runCatching LXL_FAIL
                }
                e.abdmId = id
                Trace.log("startTask tid=$tid ABDM job=$id started")
            } else {
                AbdmEngine.resume(e.abdmId)
            }
            LXL_SUCCESS
        }.onFailure { Trace.log("startTask failed tid=$tid", it) }.getOrDefault(LXL_FAIL)
    }

    // ------------------------------------------------------------------ 4) 控制

    /** 只在宿主明确报告取消/删除时标记；暂停不清除文件。 */
    fun markTaskDeleted(tid: Long) {
        tasks[tid]?.deletedOnRelease = true
    }

    fun stopTask(tid: Long): Int {
        Trace.log("stopTask called tid=$tid")
        Throwable("stopTask stack").stackTrace.take(14).forEach { Trace.log("  at $it") }
        val e = tasks[tid] ?: return LXL_FAIL
        if (e.abdmId >= 0 && !e.deletedOnRelease) AbdmEngine.pause(e.abdmId)
        return LXL_SUCCESS
    }

    fun releaseTask(tid: Long): Int {
        Trace.log("releaseTask called tid=$tid")
        Throwable("releaseTask stack").stackTrace.take(14).forEach { Trace.log("  at $it") }
        val e = tasks.remove(tid) ?: return LXL_SUCCESS
        lastBytes.remove(tid); lastTick.remove(tid); curSpeed.remove(tid)
        if (e.deletedOnRelease || e.removeFileOnRelease) {
            appCtx?.let { AbdmEngine.deleteHostTask(e.hostId, it) }
        } else if (e.abdmId >= 0) {
            val item = AbdmEngine.findItem(e.abdmId)
            if (item == null || item.status != DownloadStatus.Completed) AbdmEngine.pause(e.abdmId)
        }
        return LXL_SUCCESS
    }

    fun deleteTask(tid: Long, removeFile: Boolean): Int {
        val e = tasks[tid]
        e?.removeFileOnRelease = removeFile
        e?.deletedOnRelease = true
        return releaseTask(tid)
    }

    /** MIUI 历史别名归一化到真实可写路径（/storage/sdcard0 等 → /storage/emulated/0） */
    private fun normalizeDir(p: String?): String? {
        if (p.isNullOrBlank()) return p
        val ext = "/storage/emulated/0"
        for (pre in listOf("/storage/sdcard0", "/sdcard", "/mnt/sdcard", "/storage/self/primary")) {
            if (p == pre) return ext
            if (p.startsWith("$pre/")) return ext + p.substring(pre.length)
        }
        return p
    }

    fun setSpeedLimit(tid: Long, limit: Long): Int {
        val entry = tasks[tid] ?: return LXL_FAIL
        entry.pendingSpeedLimit = limit.coerceAtLeast(0L)
        entry.abdmId.takeIf { it >= 0 }?.let { AbdmEngine.setTaskSpeedLimit(it, entry.pendingSpeedLimit) }
        return LXL_SUCCESS
    }

    // ------------------------------------------------------------------ 5) 进度

    fun getTaskInfo(tid: Long, info: Any): Int {
        return runCatching {
            val e = tasks[tid]
            if (e == null) {
                setField(info, "mTaskId", tid)
                setField(info, "mTaskStatus", TASK_FAILED)
                setField(info, "mErrorCode", 1)
                return LXL_SUCCESS
            }

            // 还没开始下载：报 IDLE，让上层继续等
            if (e.abdmId < 0) {
                setField(info, "mTaskId", tid)
                setField(info, "mTaskStatus", TASK_IDLE)
                setField(info, "mDownloadSize", 0L)
                setField(info, "mFileSize", 0L)
                setField(info, "mDownloadSpeed", 0L)
                setField(info, "mErrorCode", 0)
                setField(info, "mFileName", e.name)
                return LXL_SUCCESS
            }

            val jobStatus = AbdmEngine.statusOf(e.abdmId)
            val item = AbdmEngine.findItem(e.abdmId)
            val rawDownloaded = AbdmEngine.downloadedSize(e.abdmId)
            // Finished 的 job 会被官方管理器移除；已完成记录中的长度才是完成后的进度。
            val downloaded = if (item?.status == DownloadStatus.Completed) {
                item.contentLength.takeIf { it > 0 } ?: e.fileSize.takeIf { it > 0 } ?: rawDownloaded
            } else rawDownloaded
            // 总大小优先用 prepareState 探测到的 e.fileSize（GET Range 值，与 provider
            // 侧 GET 响应的 Content-Length 一致），避免 ABDM 自己 HEAD 探测到更大的值
            // 后被 getTaskInfo 上报，触发迅雷 checkFileSize mismatch 停机。
            val total = e.fileSize.takeIf { it > 0 } ?: (item?.contentLength ?: 0L).takeIf { it > 0 } ?: -1L
            val speed = if (item?.status == DownloadStatus.Completed || jobStatus is DownloadJobStatus.Finished) 0L else sampleSpeed(tid, downloaded)
            val mapped0 = if (AbdmEngine.isQueued(e.abdmId) && item?.status != DownloadStatus.Completed && item?.status != DownloadStatus.Error) TASK_RUNNING else mapStatus(jobStatus, item?.status)
            // 防止 ABDM 因 contentLength 未设(=0)误判完成（dl>=0 即 Completed）：
            // 只有真实下满 fileSize 才报 SUCCESS，否则一律继续下载
            val mapped = if (mapped0 == TASK_SUCCESS && e.fileSize > 0 && downloaded < e.fileSize) {
                Trace.log("suppress premature SUCCESS: dl=$downloaded/${e.fileSize} jobStatus=$jobStatus itemStatus=${item?.status}")
                TASK_RUNNING
            } else {
                mapped0
            }

            setField(info, "mTaskId", tid)
            setField(info, "mTaskStatus", mapped)
            setField(info, "mDownloadSize", downloaded)
            setField(info, "mFileSize", if (total > 0) total else -1L)
            setField(info, "mDownloadSpeed", speed)
            setField(info, "mOriginSpeed", speed)
            setField(info, "mP2SSpeed", speed)
            setField(info, "mErrorCode", if (mapped == TASK_FAILED) 1 else 0)
            setField(info, "mFileName", item?.name ?: e.name)

            // 诊断：限频上报给上层的字段值（每 800ms 一次）
            runCatching {
                val now = System.currentTimeMillis()
                val last = lastInfoLog[tid] ?: 0L
                if (now - last > 800L) {
                    lastInfoLog[tid] = now
                    Trace.log("getTaskInfo tid=$tid status=$mapped dl=$downloaded total=$total speed=$speed ret=9000")
                }
            }

            if (mapped == TASK_FAILED) {
                Trace.log("getTaskInfo tid=$tid FAILED status=$jobStatus", (jobStatus as? DownloadJobStatus.Canceled)?.e ?: RuntimeException("unknown"))
            }
            LXL_SUCCESS
        }.onFailure { Trace.log("getTaskInfo failed tid=$tid", it) }.getOrDefault(LXL_FAIL)
    }

    /** 下载头阶段：等 ABDM 探测/自己探测，回填 State */
    fun prepareState(tid: Long, state: Any) {
        val e = tasks[tid] ?: return
        var total = -1L
        var name = e.name
        var folder = e.folder

        for (i in 0 until 15) {
            if (e.abdmId >= 0) {
                val item = AbdmEngine.findItem(e.abdmId)
                if (item != null) {
                    name = item.name
                    folder = item.folder
                    if (item.contentLength > 0) {
                        total = item.contentLength
                        break
                    }
                    if (AbdmEngine.statusOf(e.abdmId) is DownloadJobStatus.Finished) break
                }
            }
            runCatching { Thread.sleep(200) }
        }

        // ABDM 探测失败/慢时自己探（带上已收集的 header，避免 CDN 408）
        if (total <= 0) {
            total = probeLength(e.url, e.headers.toMap())
            Trace.log("prepareState self-probe total=$total")
        }
        if (total > 0) e.fileSize = total
        setField(state, "mContentLength", if (total > 0) total else -1L)
        setField(state, "mMimeType", "application/octet-stream")
        setField(state, "mMimeTypeFromHead", true)
        val outputPath = File(folder, name).absolutePath
        setField(state, "mFilename", outputPath)
        setField(state, "mDownloadingFileName", null)
        Trace.log("prepareState tid=$tid path=$outputPath total=$total")
    }

    private fun mapStatus(jobStatus: DownloadJobStatus, itemStatus: DownloadStatus?): Int {
        return when (jobStatus) {
            is DownloadJobStatus.Finished -> TASK_SUCCESS
            is DownloadJobStatus.Downloading,
            is DownloadJobStatus.Resuming,
            is DownloadJobStatus.PreparingFile,
            is DownloadJobStatus.Retrying -> TASK_RUNNING
            is DownloadJobStatus.Canceled -> {
                if (itemStatus == DownloadStatus.Error) TASK_FAILED else TASK_STOPPED
            }
            DownloadJobStatus.IDLE -> when (itemStatus) {
                DownloadStatus.Completed -> TASK_SUCCESS
                DownloadStatus.Error -> TASK_FAILED
                DownloadStatus.Paused -> TASK_STOPPED
                DownloadStatus.Downloading -> TASK_RUNNING
                // 过渡态（Idle/Retrying 等）一律保持 RUNNING，
                // 否则上层看到 IDLE 会把任务当不存在直接停机
                else -> TASK_RUNNING
            }
        }
    }

    private fun sampleSpeed(tid: Long, downloaded: Long): Long {
        val now = System.currentTimeMillis()
        val prevBytes = lastBytes.put(tid, downloaded) ?: downloaded
        val prevTick = lastTick.put(tid, now) ?: now
        val dt = now - prevTick
        if (dt <= 0) return curSpeed[tid] ?: 0L
        val delta = (downloaded - prevBytes).coerceAtLeast(0)
        val instant = delta * 1000 / dt
        val smoothed = ((curSpeed[tid] ?: instant) * 2 + instant) / 3
        curSpeed[tid] = smoothed
        return smoothed
    }

    // ------------------------------------------------------------------ 工具

    private val probeClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun probeLength(url: String, headers: Map<String, String>): Long {
        fun req(isHead: Boolean, range: String?): Long {
            return runCatching {
                val b = okhttp3.Request.Builder().url(url)
                if (headers.isNotEmpty()) b.headers(okhttp3.Headers.headersOf(*headers.flatMap { listOf(it.key, it.value) }.toTypedArray()))
                if (!headers.keys.any { it.equals("User-Agent", true) }) b.header("User-Agent", PROBE_UA)
                if (range != null) b.header("Range", range)
                val rq = if (isHead) b.head().build() else b.get().build()
                probeClient.newCall(rq).execute().use { resp ->
                    val len = resp.header("Content-Length")?.toLongOrNull()
                    val cr = resp.header("Content-Range")
                    Trace.log("probe head=$isHead code=${resp.code} len=$len range=$cr hdr=${headers.keys}")
                    if (cr != null && cr.contains("/")) {
                        val t = cr.substringAfter("/").trim().toLongOrNull()
                        if (t != null && t > 0) return@use t
                    }
                    if (range == null && len != null && len > 0) return@use len
                    0L
                }
            }.getOrDefault(0L)
        }
        // 优先用 GET Range 的 Content-Range total：部分 CDN（如 bn.d.miui.com）
        // 对 HEAD 返回完整文件大小（实测 13241328143），但实际 GET 响应的 Content-Length
        // 更小（10249390666）。provider 按 GET 值记录 mFileSize，若我们返回 HEAD 值，
        // 迅雷 checkFileSize 会因两者不等直接判定失败、停掉任务。
        var v = req(false, "bytes=0-0")
        if (v <= 0) v = req(true, null)
        return v
    }

    private const val PROBE_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun defaultDownloadDir(): String {
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val base = (pub ?: File("/storage/emulated/0/Download")).absolutePath
        // 默认落在 Download/DLManager（真实可写路径）
        return "$base/DLManager"
    }

    private fun guessNameFromUrl(url: String): String {
        val path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty()
        val last = path.trimEnd('/').substringAfterLast('/')
        return last.ifBlank { "download_${System.currentTimeMillis()}" }
    }

    private fun fieldOf(obj: Any, name: String): Field? {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true } }
            c = c.superclass
        }
        return null
    }

    private fun str(obj: Any, name: String): String? =
        runCatching { fieldOf(obj, name)?.get(obj) as? String }.getOrNull()

    private fun setField(obj: Any, name: String, value: Any?) {
        runCatching {
            val f = fieldOf(obj, name) ?: return
            f.isAccessible = true
            when {
                value is Long && f.type == java.lang.Long.TYPE -> f.setLong(obj, value)
                value is Int && f.type == java.lang.Integer.TYPE -> f.setInt(obj, value)
                else -> f.set(obj, value)
            }
        }.onFailure { Trace.log("setField $name failed", it) }
    }
}