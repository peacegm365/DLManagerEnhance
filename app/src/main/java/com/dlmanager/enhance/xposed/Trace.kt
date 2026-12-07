package com.dlmanager.enhance.xposed

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 模块调试日志。
 *
 * 开关由「模块设置 → 通用 → 调试日志」控制（存于 provider 私有配置 `debug_log`），默认关闭。
 * 开启时写「新建下载存储目录」下的 dlmanager_enhance.log，同时输出 logcat（tag = DLM）。
 *
 * 注意：hook 安装阶段宿主 Application 往往还没就绪，`AbdmSettings.load()` 会抛
 * 「Host application not ready」。因此这里不在 install 时一次性取值（那时必然失败、
 * 只能退回默认值，开关就成了摆设），而是**惰性读取**：第一次真正要写日志时读配置，
 * 读到之后缓存；设置页切换开关时用 [setEnabled] 立即覆盖缓存。
 */
object Trace {
    private const val TAG = "DLM"
    private const val DEFAULT_DIR = "/storage/emulated/0/Download/DLManager"
    private const val LOG_NAME = "dlmanager_enhance.log"
    private const val MAX_SIZE = 2L * 1024 * 1024

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** null = 尚未读到配置（下次写日志时再读） */
    @Volatile
    private var enabled: Boolean? = null
    /** 配置读取时间：带 TTL，便于另一进程改开关后本进程跟上 */
    @Volatile
    private var readAt = 0L
    private const val TTL_MS = 3000L
    /** 读不到配置时的重试间隔（宿主 Application 未就绪阶段） */
    private const val UNAVAILABLE_RETRY_MS = 300L

    fun setEnabled(value: Boolean) {
        enabled = value
        readAt = System.currentTimeMillis()
        Log.i(TAG, "trace enabled=$value")
        if (value) log("---- trace enabled ----")
    }

    fun isEnabled(): Boolean = resolveEnabled()

    private fun resolveEnabled(): Boolean {
        val now = System.currentTimeMillis()
        enabled?.let { if (now - readAt < TTL_MS) return it }
        // 宿主 Application 未就绪时读取私有配置会抛异常；此时保持关闭并稍后重试，
        // 绝不把「读不到」当成「已开启」。失败时缩短重试间隔，避免长时间卡在旧值。
        val value = runCatching { com.dlmanager.enhance.engine.Settings.load().debugLog }
        if (value.isFailure) {
            if (readAt == 0L) {
                Log.i(TAG, "trace: settings unavailable (${value.exceptionOrNull()?.javaClass?.simpleName}), retry later")
            }
            readAt = now - TTL_MS + UNAVAILABLE_RETRY_MS
            return enabled ?: false
        }
        val v = value.getOrNull() ?: false
        enabled = v
        readAt = now
        return v
    }

    fun log(msg: String) {
        if (!resolveEnabled()) return
        Log.i(TAG, msg)
        runCatching {
            val f = File(logDir(), LOG_NAME)
            f.parentFile?.mkdirs()
            if (f.exists() && f.length() > MAX_SIZE) f.delete()
            val pid = android.os.Process.myPid()
            f.appendText("${fmt.format(Date())} [$pid] $msg\n")
        }.onFailure { Log.d(TAG, "cannot write debug log (${it.javaClass.simpleName})") }
    }

    /** 存储目录只在宿主就绪后读取；未就绪时先用默认下载目录，不刷堆栈 */
    @Volatile
    private var cachedDir: String? = null
    @Volatile
    private var cachedDirAt = 0L
    private const val DIR_TTL_MS = 30_000L

    private fun logDir(): String {
        val now = System.currentTimeMillis()
        cachedDir?.let { if (now - cachedDirAt < DIR_TTL_MS) return it }
        val dir = runCatching {
            val configured = com.dlmanager.enhance.engine.Settings.load().downloadDir.trim()
            if (configured.startsWith("/")) configured else DEFAULT_DIR
        }.getOrDefault(cachedDir ?: DEFAULT_DIR)
        cachedDir = dir
        cachedDirAt = now
        return dir
    }

    fun log(msg: String, t: Throwable) {
        log("$msg\n${Log.getStackTraceString(t)}")
    }
}