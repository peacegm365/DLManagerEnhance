package com.dlmanager.enhance.engine

import android.content.Context
import android.os.Environment
import android.os.Bundle
import com.dlmanager.enhance.xposed.Trace
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 迅雷 SDK → 下载引擎的桥。
 *
 * 时序（RE 自 XLDownloadThread.startTask）：
 *  1. createP2spTask(param, outTaskId)   只是建句柄
 *  2. setHttpHeaderProperty(tid,k,v) × N 逐个补 HTTP 头（UA/Referer/Cookie…）
 *  3. setFileName / setTaskUidWithPid    各种属性
 *  4. startTask(tid)                     真正开始
 *  5. getTaskInfo(tid, …) × N            轮询进度
 *  6. stopTask / releaseTask
 *
 * 任务必须等到 startTask 才真正入队，否则拿不到 header（CDN 会返回 403/408）。
 */
object Bridge {
    const val LXL_SUCCESS = 9000
    private const val LXL_FAIL = 1

    private const val TASK_IDLE = 0
    private const val TASK_RUNNING = 1
    private const val TASK_SUCCESS = 2
    private const val TASK_FAILED = 3
    private const val TASK_STOPPED = 4

    class TaskEntry(
        val url: String,
        var name: String,
        var folder: String,
        val hostId: Long,
    ) {
        internal var kind = NativeTasks.Kind.URI
        internal var mediaMode: String? = null
        internal var automaticName = false
        @Volatile internal var resolvedPath: String? = null
        @Volatile internal var nativeGid: String? = null
        @Volatile internal var metadataLength = -1L
        @Volatile internal var nativeFiles = org.json.JSONArray()
        @Volatile internal var archiveIntegrityRetryAttempted = false
        internal val excluded = sortedSetOf<Int>()
        internal var fileCount = 0
        internal fun selectedFiles() = (0 until fileCount).filterNot(excluded::contains)
            .joinToString(",") { (it + 1).toString() }
        @Volatile var engineId: Long = -1L
        @Volatile var fileSize: Long = 0L
        @Volatile var removeFileOnRelease: Boolean = false
        @Volatile var deletedOnRelease: Boolean = false
        @Volatile var pendingSpeedLimit: Long = 0L
        val headers = ConcurrentHashMap<String, String>()
    }

    private val tasks = ConcurrentHashMap<Long, TaskEntry>()
    private val tidGen = AtomicLong(1000)
    private val nativeByHost = ConcurrentHashMap<Long, TaskEntry>()
    private val lastBytes = ConcurrentHashMap<Long, Long>()
    private val lastTick = ConcurrentHashMap<Long, Long>()
    private val curSpeed = ConcurrentHashMap<Long, Long>()
    private val lastInfoLog = ConcurrentHashMap<Long, Long>()

    @Volatile private var appCtx: Context? = null
    private var reloading = false

    @Synchronized
    fun stopForReload(): Boolean {
        if (tasks.isNotEmpty() || !Engine.stopIfIdle()) return false
        reloading = true
        return true
    }

    fun attach(context: Context) {
        appCtx = context.applicationContext
        runCatching { Engine.ensureInit(context) }
            .onFailure { Trace.log("engine init failed", it) }
    }

    @Synchronized
    fun saveNativeMappings(): Array<Bundle> = nativeByHost.values.map { entry ->
        Bundle().apply {
            putString("url", entry.url); putString("name", entry.name); putString("folder", entry.folder)
            putLong("hostId", entry.hostId); putString("kind", entry.kind.name)
            putString("mediaMode", entry.mediaMode); putBoolean("automaticName", entry.automaticName)
            putString("resolvedPath", entry.resolvedPath); putString("nativeGid", entry.nativeGid)
            putBoolean("archiveIntegrityRetryAttempted", entry.archiveIntegrityRetryAttempted)
            putLong("metadataLength", entry.metadataLength); putString("nativeFiles", entry.nativeFiles.toString())
            putIntArray("excluded", entry.excluded.toIntArray()); putInt("fileCount", entry.fileCount)
            putLong("fileSize", entry.fileSize); putLong("pendingSpeedLimit", entry.pendingSpeedLimit)
            putBoolean("removeFileOnRelease", entry.removeFileOnRelease)
            putBoolean("deletedOnRelease", entry.deletedOnRelease)
            putBundle("headers", Bundle().apply { entry.headers.forEach { (key, value) -> putString(key, value) } })
        }
    }.toTypedArray()

    @Synchronized
    fun restoreNativeMappings(saved: Array<*>) {
        for (item in saved) {
            val data = item as Bundle
            val entry = TaskEntry(requireNotNull(data.getString("url")), requireNotNull(data.getString("name")),
                requireNotNull(data.getString("folder")), data.getLong("hostId"))
            entry.kind = NativeTasks.Kind.valueOf(requireNotNull(data.getString("kind")))
            entry.mediaMode = data.getString("mediaMode"); entry.automaticName = data.getBoolean("automaticName")
            entry.resolvedPath = data.getString("resolvedPath"); entry.nativeGid = data.getString("nativeGid")
            entry.archiveIntegrityRetryAttempted = data.getBoolean("archiveIntegrityRetryAttempted")
            entry.metadataLength = data.getLong("metadataLength"); entry.nativeFiles = org.json.JSONArray(data.getString("nativeFiles"))
            data.getIntArray("excluded")?.forEach(entry.excluded::add); entry.fileCount = data.getInt("fileCount")
            entry.fileSize = data.getLong("fileSize"); entry.pendingSpeedLimit = data.getLong("pendingSpeedLimit")
            entry.removeFileOnRelease = data.getBoolean("removeFileOnRelease")
            entry.deletedOnRelease = data.getBoolean("deletedOnRelease")
            data.getBundle("headers")?.let { headers ->
                for (key in headers.keySet()) headers.getString(key)?.let { entry.headers[key] = it }
            }
            nativeByHost[entry.hostId] = entry
        }
    }

    fun hasTask(tid: Long): Boolean = tasks.containsKey(tid)

    internal fun isNativeFailure(tid: Long, info: Any?): Boolean =
        tasks[tid]?.nativeGid != null && info != null &&
            fieldOf(info, "mTaskStatus")?.getInt(info) == TASK_FAILED

    // ------------------------------------------------------------------ 建句柄

    @Synchronized
    fun createP2spTask(
        context: Context?,
        param: Any,
        getTaskId: Any?,
        hostId: Long,
        requestedName: String?,
        mediaMode: String?,
        freshDownload: Boolean,
    ): Int = runCatching {
        if (reloading) return LXL_FAIL
        attach(context ?: appCtx ?: return LXL_FAIL)

        val url = str(param, "mUrl")?.takeIf { it.isNotBlank() } ?: return LXL_FAIL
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
        val configured = Settings.load().downloadDir
        if (configured.startsWith("/")) folder = configured
        else if (folder.isNullOrBlank()) folder = defaultDownloadDir()
        folder = normalizeDir(folder)
        runCatching { File(folder!!).mkdirs() }

        if (name.isNullOrBlank()) name = Names.fromUrl(url) ?: "download_${System.currentTimeMillis()}"
        if (Names.isGenerated(name)) name = Names.fromUrl(url) ?: name
        // 宿主对话框里用户显式给的文件名优先，绝不按 URL 覆盖
        val customName = requestedName?.takeIf(Names::isValid)
        if (customName != null) name = customName
        name = Names.sanitize(name, "download_${System.currentTimeMillis()}")

        val tid = tidGen.incrementAndGet()
        val entry = TaskEntry(url, name, folder!!, hostId).apply {
            this.mediaMode = mediaMode
            automaticName = freshDownload && customName == null && mediaMode == null &&
                (url.startsWith("http://", true) || url.startsWith("https://", true))
        }
        str(param, "mCookie")?.takeIf { it.isNotBlank() }?.let { entry.headers["Cookie"] = it }
        str(param, "mRefUrl")?.takeIf { it.isNotBlank() }?.let { entry.headers["Referer"] = it }
        val user = str(param, "mUser")
        val pass = str(param, "mPass")
        if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
            val token = android.util.Base64.encodeToString(
                "$user:$pass".toByteArray(), android.util.Base64.NO_WRAP
            )
            entry.headers["Authorization"] = "Basic $token"
        }
        tasks[tid] = entry
        if (getTaskId != null) setField(getTaskId, "mTaskId", tid)
        Trace.log("createP2spTask tid=$tid name=$name folder=$folder (deferred to startTask)")
        LXL_SUCCESS
    }.onFailure { Trace.log("createP2spTask failed", it) }.getOrDefault(LXL_FAIL)

    @Synchronized
    fun createProtocolTask(context: Context?, param: Any, output: Any, hostId: Long, protocol: String): Int? {
        if (reloading) return null
        val ctx = context ?: appCtx ?: return null
        if (!Aria2Native.ensureReady(ctx)) return null
        attach(ctx)
        val kind = when (protocol) {
            "bt" -> NativeTasks.Kind.TORRENT
            "magnet" -> NativeTasks.Kind.MAGNET
            else -> NativeTasks.Kind.URI
        }
        val source = str(param, if (kind == NativeTasks.Kind.TORRENT) "mTorrentPath" else "mUrl")
            ?.takeIf(String::isNotBlank) ?: return LXL_FAIL
        val folder = normalizeDir(str(param, "mFilePath")) ?: return LXL_FAIL
        val name = Names.sanitize(str(param, "mFileName") ?: File(source).name, "download")
        val entry = TaskEntry(source, name, folder, hostId).apply { this.kind = kind }
        if (kind == NativeTasks.Kind.TORRENT) {
            val torrent = File(source)
            if (!torrent.isFile || torrent.length() !in 1L..(16L * 1024 * 1024)) return LXL_FAIL
            val data = android.util.Base64.encodeToString(torrent.readBytes(), android.util.Base64.NO_WRAP)
            val meta = Aria2Native.call("aria2.inspectTorrent", NativeTasks.args(data)) as JSONObject
            entry.fileCount = meta.getJSONArray("files").length()
        }
        val tid = tidGen.incrementAndGet()
        tasks[tid] = entry
        setField(output, "mTaskId", tid)
        return LXL_SUCCESS
    }

    @Synchronized
    fun setBtSelection(tid: Long, set: Any, selected: Boolean): Int = runCatching {
        val entry = tasks[tid] ?: return LXL_FAIL
        val indexes = fieldOf(set, "mIndexSet")?.get(set) as? IntArray ?: return LXL_FAIL
        val before = entry.excluded.toSet()
        for (index in indexes.filter { it in 0 until entry.fileCount }) {
            if (selected) entry.excluded.remove(index) else entry.excluded.add(index)
        }
        val selection = entry.selectedFiles()
        if (selection.isEmpty()) {
            entry.excluded.clear(); entry.excluded.addAll(before)
            return LXL_FAIL
        }
        entry.nativeGid?.let { NativeTasks.change(it, "select-file", selection) }
        LXL_SUCCESS
    }.onFailure { Trace.log("BT selection failed", it) }.getOrDefault(LXL_FAIL)

    private fun btFile(entry: TaskEntry, index: Int): JSONObject? = entry.nativeFiles.optJSONObject(index)

    private fun btFileStatus(file: JSONObject?): Int = when {
        file == null || file.optString("selected") != "true" -> TASK_IDLE
        file.optLong("completedLength") >= file.optLong("length") -> TASK_SUCCESS
        else -> TASK_RUNNING
    }

    fun getBtFileStates(tid: Long, output: Any, first: Int, count: Int): Int {
        val entry = tasks[tid] ?: return LXL_FAIL
        val states = fieldOf(output, "mStatus")?.get(output) as? IntArray ?: return LXL_FAIL
        for (i in 0 until minOf(states.size, count)) states[i] = btFileStatus(btFile(entry, first + i))
        return LXL_SUCCESS
    }

    fun getBtFileInfo(tid: Long, index: Int, output: Any): Int {
        val entry = tasks[tid] ?: return LXL_FAIL
        val file = btFile(entry, index) ?: return LXL_FAIL
        val info = fieldOf(output, "mTaskInfo")?.get(output) ?: return LXL_FAIL
        setField(output, "mFileIndex", index)
        setField(output, "mIsSelect", file.optString("selected") == "true")
        setField(info, "mTaskId", tid)
        setField(info, "mTaskStatus", btFileStatus(file))
        setField(info, "mDownloadSize", file.optLong("completedLength"))
        setField(info, "mFileSize", file.optLong("length"))
        setField(info, "mFileName", File(file.optString("path")).name)
        return LXL_SUCCESS
    }

    // ------------------------------------------------------------------ 头

    fun setHeader(tid: Long, key: String?, value: String?) {
        val entry = tasks[tid] ?: return
        if (key.isNullOrBlank()) return
        if (key.equals("Host", true)) return
        if (value.isNullOrBlank()) entry.headers.remove(key) else entry.headers[key] = value
        val shown = if (key.equals("Cookie", true) || key.equals("Authorization", true)) "<${value?.length}>" else value
        Trace.log("header tid=$tid $key=$shown")
    }

    // ------------------------------------------------------------------ 启动

    @Synchronized
    fun startTask(tid: Long): Int {
        val entry = tasks[tid] ?: return LXL_FAIL
        return runCatching {
            entry.nativeGid?.let { NativeTasks.resume(it, entry); return@runCatching LXL_SUCCESS }
            if (entry.engineId < 0) {
                File(entry.folder).mkdirs()
                val ctx = appCtx
                val legacy = entry.hostId >= 0 && Engine.mappedTask(entry.hostId)?.let(Engine::task) != null
                if (ctx != null && (entry.kind != NativeTasks.Kind.URI || !legacy) && Aria2Native.ensureReady(ctx)) {
                    val previous = nativeByHost[entry.hostId]?.takeIf { it.url == entry.url && it.kind == entry.kind }
                    val prevGid = previous?.nativeGid
                    entry.nativeGid = if (prevGid != null && previous.metadataLength < 0 &&
                        runCatching { NativeTasks.status(prevGid) }.isSuccess) {
                        if (entry.kind == NativeTasks.Kind.TORRENT) {
                            NativeTasks.change(prevGid, "select-file", entry.selectedFiles())
                        }
                        NativeTasks.resume(prevGid, entry)
                        prevGid
                    } else NativeTasks.start(entry)
                    entry.archiveIntegrityRetryAttempted = previous?.archiveIntegrityRetryAttempted ?: false
                    if (entry.hostId >= 0) nativeByHost[entry.hostId] = entry
                    Trace.log("startTask tid=$tid upstream aria2-next kind=${entry.kind}")
                    return@runCatching LXL_SUCCESS
                }
                if (entry.kind != NativeTasks.Kind.URI) return@runCatching LXL_FAIL
                val headers = if (entry.headers.isEmpty()) null else HashMap(entry.headers)
                val id = Engine.addTask(entry.url, entry.folder, entry.name, headers, null, entry.pendingSpeedLimit, entry.hostId,
                    automaticName = entry.automaticName)
                if (id < 0) {
                    Trace.log("startTask: engine rejected tid=$tid")
                    return@runCatching LXL_FAIL
                }
                Engine.task(id)?.let { entry.name = it.name; entry.folder = it.folder }
                entry.engineId = id
                Trace.log("startTask tid=$tid engine=$id in-process")
            } else {
                Engine.resume(entry.engineId)
            }
            LXL_SUCCESS
        }.onFailure { Trace.log("startTask failed tid=$tid", it) }.getOrDefault(LXL_FAIL)
    }

    // ------------------------------------------------------------------ 控制

    fun markTaskDeleted(tid: Long) {
        tasks[tid]?.deletedOnRelease = true
    }

    fun stopTask(tid: Long): Int {
        val entry = tasks[tid] ?: return LXL_FAIL
        if (!entry.deletedOnRelease && entry.metadataLength < 0) entry.nativeGid?.let { gid ->
            runCatching { NativeTasks.pause(gid) }.onFailure { Trace.log("native pause failed", it) }
        }
        if (entry.engineId >= 0 && !entry.deletedOnRelease) {
            Engine.pause(entry.engineId)
        }
        Trace.log("stopTask tid=$tid")
        return LXL_SUCCESS
    }

    @Synchronized
    fun releaseTask(tid: Long): Int {
        val entry = tasks.remove(tid) ?: return LXL_SUCCESS
        lastBytes.remove(tid); lastTick.remove(tid); curSpeed.remove(tid); lastInfoLog.remove(tid)
        entry.nativeGid?.let { gid ->
            if (entry.deletedOnRelease || entry.removeFileOnRelease) deleteHostTask(entry.hostId, appCtx)
            else if (entry.metadataLength < 0) runCatching { NativeTasks.pause(gid) }
                .onFailure { Trace.log("native release failed", it) }
            return LXL_SUCCESS
        }
        if (entry.deletedOnRelease || entry.removeFileOnRelease) {
            appCtx?.let { ctx ->
                Engine.deleteHostTask(entry.hostId, ctx, entry.removeFileOnRelease)
            }
        } else if (entry.engineId >= 0) {
            if (Engine.stateOf(entry.engineId) != Engine.State.COMPLETED) Engine.pause(entry.engineId)
        }
        Trace.log("releaseTask tid=$tid engine=${entry.engineId}")
        return LXL_SUCCESS
    }

    fun deleteHostTask(hostId: Long, context: Context?) {
        val entry = nativeByHost.remove(hostId)
        if (entry == null) {
            Engine.deleteHostTask(hostId, context)
            return
        }
        if (entry.metadataLength < 0) entry.nativeGid?.let { gid ->
            runCatching { NativeTasks.remove(gid) }.onFailure { Trace.log("native remove failed", it) }
        }
    }

    internal fun nativePerServerLimit(hostId: Long): Int? {
        val entry = nativeByHost[hostId]?.takeIf {
            it.kind == NativeTasks.Kind.URI && (it.url.startsWith("http://", true) || it.url.startsWith("https://", true) || it.url.startsWith("sftp://", true))
        } ?: return null
        val gid = entry.nativeGid ?: return null
        return runCatching { NativeTasks.perServerLimit(gid) }.getOrNull()
    }

    internal fun nativeStatus(hostId: Long, pieces: Boolean = false): JSONObject? {
        val entry = nativeByHost[hostId] ?: return null
        val native = entry.nativeGid ?: return null
        return runCatching { NativeTasks.groupStatus(NativeTasks.status(native, pieces)) }.getOrNull()
    }

    fun deleteTask(tid: Long, removeFile: Boolean): Int {
        tasks[tid]?.let {
            it.removeFileOnRelease = removeFile
            it.deletedOnRelease = true
        }
        return releaseTask(tid)
    }

    fun setSpeedLimit(tid: Long, limit: Long): Int {
        val entry = tasks[tid] ?: return LXL_FAIL
        entry.pendingSpeedLimit = limit.coerceAtLeast(0L)
        entry.nativeGid?.let { gid -> runCatching { NativeTasks.change(gid, "max-download-limit", entry.pendingSpeedLimit.toString()) } }
        entry.engineId.takeIf { it >= 0 }?.let { id ->
            Engine.setTaskSpeedLimit(id, entry.pendingSpeedLimit)
        }
        return LXL_SUCCESS
    }

    // ------------------------------------------------------------------ 进度

    fun getTaskInfo(tid: Long, info: Any): Int = runCatching {
        val entry = tasks[tid]
        if (entry == null) {
            setField(info, "mTaskId", tid)
            setField(info, "mTaskStatus", TASK_FAILED)
            setField(info, "mErrorCode", 1)
            return LXL_SUCCESS
        }
        entry.nativeGid?.let { gid -> return@runCatching getNativeInfo(tid, entry, gid, info) }
        if (entry.engineId < 0) {
            setField(info, "mTaskId", tid)
            setField(info, "mTaskStatus", TASK_IDLE)
            setField(info, "mDownloadSize", 0L)
            setField(info, "mFileSize", 0L)
            setField(info, "mDownloadSpeed", 0L)
            setField(info, "mErrorCode", 0)
            setField(info, "mFileName", entry.name)
            return LXL_SUCCESS
        }

        val task = Engine.task(entry.engineId)
        val engineState = Engine.stateOf(entry.engineId)
        val downloaded = task?.downloadedSize() ?: 0L
        val totalFromTask = task?.total ?: -1L
        if (totalFromTask > 0) entry.fileSize = totalFromTask
        val total = entry.fileSize.takeIf { it > 0 } ?: -1L
        val speed = if (engineState == Engine.State.COMPLETED) 0L else (task?.speed
            ?: sampleSpeed(tid, downloaded))
        var mapped = when (engineState) {
            Engine.State.COMPLETED -> TASK_SUCCESS
            Engine.State.ERROR -> TASK_FAILED
            Engine.State.PAUSED -> TASK_STOPPED
            Engine.State.IDLE -> TASK_IDLE
            else -> TASK_RUNNING
        }
        // 引擎长未知时 total<0，宿主按 mFileSize 判定完成；此时只有引擎明确 COMPLETED 才算成功
        if (mapped == TASK_SUCCESS && total > 0 && downloaded < total) mapped = TASK_RUNNING

        setField(info, "mTaskId", tid)
        setField(info, "mTaskStatus", mapped)
        setField(info, "mDownloadSize", downloaded)
        setField(info, "mFileSize", if (total > 0) total else -1L)
        setField(info, "mDownloadSpeed", speed)
        setField(info, "mOriginSpeed", speed)
        setField(info, "mP2SSpeed", speed)
        setField(info, "mErrorCode", if (mapped == TASK_FAILED) 1 else 0)
        setField(info, "mFileName", task?.name ?: entry.name)

        val now = System.currentTimeMillis()
        val last = lastInfoLog[tid] ?: 0L
        if (now - last > 800L) {
            lastInfoLog[tid] = now
            Trace.log("getTaskInfo tid=$tid state=$engineState status=$mapped dl=$downloaded total=$total speed=$speed")
        }
        if (mapped == TASK_FAILED) Trace.log("task failed tid=$tid err=${task?.errorMessage}")
        LXL_SUCCESS
    }.onFailure { Trace.log("getTaskInfo failed tid=$tid", it) }.getOrDefault(LXL_FAIL)

    private fun restartCorruptZip(entry: TaskEntry, gid: String, file: File?): Boolean = synchronized(entry) {
        if (entry.archiveIntegrityRetryAttempted) return@synchronized entry.nativeGid != gid
        entry.archiveIntegrityRetryAttempted = true
        var backup: File? = null
        try {
            if (file?.isFile == true) {
                var candidate = File(file.parentFile, "${file.name}.incomplete")
                var index = 1
                while (candidate.exists()) candidate = File(file.parentFile, "${file.name}.incomplete.${index++}")
                check(file.renameTo(candidate)) { "cannot preserve incomplete ZIP" }
                backup = candidate
                if (entry.automaticName) entry.name = file.name
                entry.folder = file.parent ?: entry.folder
            }
            NativeTasks.remove(gid)
            entry.nativeGid = NativeTasks.start(entry, restartCorruptZip = true)
            nativeByHost[entry.hostId] = entry
            Trace.log("native task tid=${entry.hostId}: invalid ZIP preserved and restarted")
            true
        } catch (t: Throwable) {
            if (backup != null && file != null && !file.exists()) backup.renameTo(file)
            Trace.log("native ZIP integrity retry failed tid=${entry.hostId}", t)
            false
        }
    }

    private fun getNativeInfo(tid: Long, entry: TaskEntry, gid: String, info: Any): Int {
        var length = entry.metadataLength
        val status = if (length < 0) NativeTasks.groupStatus(NativeTasks.status(gid)) else JSONObject()
        if (length < 0 && entry.kind == NativeTasks.Kind.MAGNET && status.optString("status") == "paused") {
            length = NativeTasks.exportMagnet(entry, gid) ?: -1
        }
        val nativeFile = status.optJSONArray("files")?.optJSONObject(0)
            ?.optString("path")?.takeIf(String::isNotBlank)?.let(::File)
        status.optJSONArray("files")?.let { entry.nativeFiles = it }
        var mapped = if (length >= 0) TASK_SUCCESS else when (status.optString("status")) {
            "complete" -> TASK_SUCCESS
            "error", "removed" -> TASK_FAILED
            "paused" -> TASK_STOPPED
            else -> TASK_RUNNING
        }
        val zipDownload = entry.kind == NativeTasks.Kind.URI &&
            DownloadIntegrity.isZipDownload(nativeFile?.name ?: entry.name, entry.url)
        if (mapped == TASK_SUCCESS && zipDownload &&
            (nativeFile == null || !DownloadIntegrity.isCompleteZip(nativeFile))) {
            if (restartCorruptZip(entry, gid, nativeFile)) {
                setField(info, "mTaskId", tid)
                setField(info, "mTaskStatus", TASK_RUNNING)
                setField(info, "mErrorCode", 0)
                setField(info, "mDownloadSize", 0L)
                setField(info, "mFileSize", status.optLong("totalLength", -1L))
                setField(info, "mDownloadSpeed", 0L)
                setField(info, "mFileName", entry.name)
                return LXL_SUCCESS
            }
        }
        if (mapped == TASK_FAILED && lastInfoLog.putIfAbsent(tid, System.currentTimeMillis()) == null) {
            Trace.log("native task failed tid=$tid: ${status.optString("errorMessage").substringBefore('\n')}")
        }
        setField(info, "mTaskId", tid)
        setField(info, "mTaskStatus", mapped)
        setField(info, "mErrorCode", if (mapped == TASK_FAILED) 1 else 0)
        setField(info, "mDownloadSize", if (length >= 0) length else status.optLong("completedLength"))
        setField(info, "mFileSize", if (length >= 0) length else status.optLong("totalLength", -1))
        setField(info, "mDownloadSpeed", status.optLong("downloadSpeed"))
        if (entry.automaticName && nativeFile != null) entry.resolvedPath = nativeFile.absolutePath
        setField(info, "mFileName", nativeFile?.name ?: entry.name)
        return LXL_SUCCESS
    }

    internal fun resolvedAutomaticPath(tid: Long): String? {
        val entry = tasks[tid]?.takeIf { it.automaticName } ?: return null
        return entry.resolvedPath ?: Engine.task(entry.engineId)?.takeIf { it.nameResolved }?.path?.absolutePath
    }

    /** 下载头阶段：回填长度，避免宿主自己 HEAD 拿到与 Range 不一致的大小 */
    fun prepareState(tid: Long, state: Any) {
        val entry = tasks[tid] ?: return
        var total = -1L
        var name = entry.name
        var folder = entry.folder
        for (i in 0 until 15) {
            entry.nativeGid?.let { gid ->
                val status = NativeTasks.status(gid)
                status.optJSONArray("files")?.optJSONObject(0)?.optString("path")?.takeIf(String::isNotBlank)?.let {
                    val file = File(it)
                    name = file.name
                    folder = file.parent ?: folder
                }
                total = status.optLong("totalLength", -1)
            }
            if (total > 0) break
            if (entry.engineId >= 0) {
                val task = Engine.task(entry.engineId)
                if (task != null) {
                    name = task.name
                    folder = task.folder
                    if (task.total > 0) {
                        total = task.total
                        break
                    }
                    if (task.state == Engine.State.COMPLETED || task.state == Engine.State.ERROR) break
                }
            }
            runCatching { Thread.sleep(200) }
        }
        if (total > 0) entry.fileSize = total
        setField(state, "mContentLength", if (total > 0) total else -1L)
        setField(state, "mMimeType", "application/octet-stream")
        setField(state, "mMimeTypeFromHead", true)
        val outputPath = File(folder, name).absolutePath
        setField(state, "mFilename", outputPath)
        setField(state, "mDownloadingFileName", null)
        Trace.log("prepareState tid=$tid path=$outputPath total=$total")
    }

    private fun sampleSpeed(tid: Long, downloaded: Long): Long {
        val now = System.currentTimeMillis()
        val previousBytes = lastBytes.put(tid, downloaded) ?: downloaded
        val previousTick = lastTick.put(tid, now) ?: now
        val delta = now - previousTick
        if (delta <= 0) return curSpeed[tid] ?: 0L
        val instant = (downloaded - previousBytes).coerceAtLeast(0) * 1000 / delta
        val smoothed = ((curSpeed[tid] ?: instant) * 2 + instant) / 3
        curSpeed[tid] = smoothed
        return smoothed
    }

    // ------------------------------------------------------------------ 工具

    private fun normalizeDir(path: String?): String? {
        if (path.isNullOrBlank()) return path
        val external = "/storage/emulated/0"
        for (prefix in listOf("/storage/sdcard0", "/sdcard", "/mnt/sdcard", "/storage/self/primary")) {
            if (path == prefix) return external
            if (path.startsWith("$prefix/")) return external + path.substring(prefix.length)
        }
        return path
    }

    private fun defaultDownloadDir(): String {
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val base = (pub ?: File("/storage/emulated/0/Download")).absolutePath
        return "$base/DLManager"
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