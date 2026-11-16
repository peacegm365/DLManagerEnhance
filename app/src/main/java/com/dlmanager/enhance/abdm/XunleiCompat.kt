package com.dlmanager.enhance.abdm

import android.content.Context
import android.os.Environment
import android.util.Log
import ir.amirab.downloader.downloaditem.DownloadJobStatus
import ir.amirab.downloader.downloaditem.DownloadStatus
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 迅雷 SDK → ABDM 的桥。
 *
 * 迅雷 SDK 的所有接口都是同步返回 int（9000 = LXL_SUCCESS），因此这里把 ABDM 的
 * 协程引擎包装成同步语义。所有迅雷对象（P2spTaskParam / XLTaskInfo / GetTaskId）
 * 都用反射读写，编译期不依赖宿主类。
 */
object XunleiCompat {
    private const val TAG = "DLM-XL"

    /** 迅雷 SDK 成功码 */
    const val LXL_SUCCESS = 9000
    private const val LXL_FAIL = 1

    // 迅雷任务状态（XLConstant$XLTaskStatus）
    private const val TASK_IDLE = 0
    private const val TASK_RUNNING = 1
    private const val TASK_SUCCESS = 2
    private const val TASK_FAILED = 3
    private const val TASK_STOPPED = 4

    class TaskEntry(
        val abdmId: Long,
        val url: String,
        val name: String,
        val folder: String,
        val speedLimit: Long,
    )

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
            .onFailure { Log.e(TAG, "engine init failed: $it") }
    }

    val taskCount: Int get() = tasks.size

    /** 该 taskId 是否由 ABDM 引擎持有（否则是原生迅雷任务，必须放行） */
    fun hasTask(tid: Long): Boolean = tasks.containsKey(tid)

    // ------------------------------------------------------------------ 建任务

    /**
     * 对应 XLDownloadManager.createP2spTask(P2spTaskParam param, GetTaskId outTaskId)
     */
    fun createP2spTask(context: Context?, param: Any, getTaskId: Any?): Int {
        return runCatching {
            attach(context ?: appCtx ?: return LXL_FAIL)

            val url = str(param, "mUrl") ?: return LXL_FAIL
            if (url.isBlank()) return LXL_FAIL

            val rawFileName = str(param, "mFileName")
            val rawFilePath = str(param, "mFilePath")
            val cookie = str(param, "mCookie")
            val refUrl = str(param, "mRefUrl")
            val user = str(param, "mUser")
            val pass = str(param, "mPass")

            // 目录：迅雷给的是完整路径（含文件名），拆开
            var folder = rawFilePath?.takeIf { it.isNotBlank() }
            var name = rawFileName?.takeIf { it.isNotBlank() }
            if (name == null && folder != null) {
                val f = File(folder)
                // mFilePath 可能就是目标文件全路径
                if (f.extension.isNotEmpty()) {
                    name = f.name
                    folder = f.parent
                }
            }
            if (folder.isNullOrBlank()) {
                folder = defaultDownloadDir()
            }
            if (name.isNullOrBlank()) {
                name = guessNameFromUrl(url)
            }
            File(folder).mkdirs()

            val headers = buildMap {
                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
                if (!refUrl.isNullOrBlank()) put("Referer", refUrl)
            }.takeIf { it.isNotEmpty() }

            val abdmId = AbdmEngine.addTask(
                url = url,
                folder = folder!!,
                name = name!!,
                headers = headers,
                connections = null,
                speedLimit = 0L,
            )
            if (abdmId < 0) {
                Log.e(TAG, "createP2spTask: engine refused url=$url")
                return LXL_FAIL
            }

            val tid = tidGen.incrementAndGet()
            tasks[tid] = TaskEntry(abdmId, url, name, folder!!, 0L)
            // 回填 taskId 给调用方
            if (getTaskId != null) setField(getTaskId, "mTaskId", tid)
            Log.i(TAG, "createP2spTask ok tid=$tid abdm=$abdmId name=$name")
            LXL_SUCCESS
        }.onFailure { Log.e(TAG, "createP2spTask failed", it) }.getOrDefault(LXL_FAIL)
    }

    // ------------------------------------------------------------------ 控制

    fun startTask(tid: Long): Int {
        val e = tasks[tid] ?: return LXL_FAIL
        return runCatching {
            // addDownload 时已自动启动；这里仅在暂停态时恢复
            AbdmEngine.resume(e.abdmId)
            LXL_SUCCESS
        }.getOrDefault(LXL_FAIL)
    }

    fun stopTask(tid: Long): Int {
        val e = tasks[tid] ?: return LXL_FAIL
        AbdmEngine.pause(e.abdmId)
        return LXL_SUCCESS
    }

    fun releaseTask(tid: Long): Int {
        val e = tasks.remove(tid) ?: return LXL_SUCCESS
        lastBytes.remove(tid); lastTick.remove(tid); curSpeed.remove(tid)
        // 迅雷 releaseTask 只清任务句柄，不删文件；这里对未完成任务保持中断即可
        val item = AbdmEngine.findItem(e.abdmId)
        if (item == null || item.status != DownloadStatus.Completed) {
            AbdmEngine.pause(e.abdmId)
        }
        return LXL_SUCCESS
    }

    /** 对应 deleteTask：真正删除并清文件 */
    fun deleteTask(tid: Long, removeFile: Boolean): Int {
        val e = tasks.remove(tid) ?: return LXL_SUCCESS
        AbdmEngine.remove(e.abdmId, removeFile)
        return LXL_SUCCESS
    }

    fun setSpeedLimit(tid: Long, limit: Long): Int {
        val e = tasks[tid] ?: return LXL_FAIL
        // 单任务限速：改 item.speedLimit 需要重建；这里退化为全局限速
        AbdmEngine.setGlobalSpeedLimit(limit)
        return LXL_SUCCESS
    }

    // ------------------------------------------------------------------ 进度

    /**
     * 对应 XLDownloadManager.getTaskInfo(long taskId, int flag, XLTaskInfo info)
     * 把 ABDM 的实时状态写回迅雷的 XLTaskInfo（字段名均为明文，见 CXM 反编译）。
     */
    fun getTaskInfo(tid: Long, info: Any): Int {
        return runCatching {
            val e = tasks[tid]
            if (e == null) {
                setField(info, "mTaskId", tid)
                setField(info, "mTaskStatus", TASK_FAILED)
                setField(info, "mErrorCode", 1)
                return LXL_SUCCESS
            }
            val jobStatus = AbdmEngine.statusOf(e.abdmId)
            val item = AbdmEngine.findItem(e.abdmId)
            val downloaded = AbdmEngine.downloadedSize(e.abdmId)
            val total = item?.contentLength ?: 0L
            val speed = sampleSpeed(tid, downloaded)

            setField(info, "mTaskId", tid)
            setField(info, "mTaskStatus", mapStatus(jobStatus, item?.status))
            setField(info, "mDownloadSize", downloaded)
            setField(info, "mFileSize", if (total > 0) total else 0L)
            setField(info, "mDownloadSpeed", speed)
            setField(info, "mOriginSpeed", speed)
            setField(info, "mP2SSpeed", speed)
            setField(info, "mErrorCode", 0)
            setField(info, "mFileName", item?.name ?: e.name)
            LXL_SUCCESS
        }.onFailure { Log.w(TAG, "getTaskInfo failed tid=$tid", it) }.getOrDefault(LXL_FAIL)
    }

    /**
     * 迅雷下载线程的 header 阶段：原生实现会轮询 native 的 getDownloadHeader，
     * 拿不到就抛 StopRequestException。这里直接用 ABDM 探测到的真实大小回填 State。
     *
     * @param state com.android.providers.downloads.model.State
     */
    fun prepareState(tid: Long, state: Any) {
        val e = tasks[tid] ?: return
        var total = -1L
        var name = e.name
        // 等 ABDM 探测出 Content-Length（最多 3 秒，避免上层拿到未知长度）
        for (i in 0 until 15) {
            val item = AbdmEngine.findItem(e.abdmId)
            if (item != null) {
                name = item.name
                if (item.contentLength > 0) {
                    total = item.contentLength
                    break
                }
                if (AbdmEngine.statusOf(e.abdmId) is DownloadJobStatus.Finished) break
            }
            runCatching { Thread.sleep(200) }
        }
        setField(state, "mContentLength", if (total > 0) total else -1L)
        setField(state, "mMimeType", "application/octet-stream")
        setField(state, "mMimeTypeFromHead", true)
        setField(state, "mFilename", name)
        Log.i(TAG, "prepareState tid=$tid name=$name total=$total")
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
            DownloadJobStatus.IDLE -> {
                when (itemStatus) {
                    DownloadStatus.Completed -> TASK_SUCCESS
                    DownloadStatus.Error -> TASK_FAILED
                    DownloadStatus.Paused -> TASK_STOPPED
                    DownloadStatus.Downloading -> TASK_RUNNING
                    else -> TASK_IDLE
                }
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
        // 指数平滑
        val instant = delta * 1000 / dt
        val smoothed = ((curSpeed[tid] ?: instant) * 2 + instant) / 3
        curSpeed[tid] = smoothed
        return smoothed
    }

    // ------------------------------------------------------------------ 工具

    private fun defaultDownloadDir(): String {
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return (pub ?: File("/storage/emulated/0/Download")).absolutePath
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
        }.onFailure { Log.w(TAG, "setField $name failed", it) }
    }
}