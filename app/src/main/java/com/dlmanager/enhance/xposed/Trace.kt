package com.dlmanager.enhance.xposed

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 模块调试日志。
 *
 * 开关默认打开，日志写入「新建下载存储目录」下的 dlmanager_enhance.log。
 * 同时输出到 logcat，tag = DLM；关闭后不写调试日志。
 */
object Trace {
    private const val TAG = "DLM"
    private const val DEFAULT_DIR = "/storage/emulated/0/Download/DLManager"
    private const val LOG_NAME = "dlmanager_enhance.log"
    private const val MAX_SIZE = 2L * 1024 * 1024

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var enabled = true

    fun setEnabled(value: Boolean) {
        enabled = value
        Log.i(TAG, "trace enabled=$value")
        if (value) log("---- trace enabled ----")
    }

    fun isEnabled(): Boolean = enabled

    fun log(msg: String) {
        if (!enabled) return
        Log.i(TAG, msg)
        runCatching {
            val configured = com.dlmanager.enhance.abdm.AbdmSettings.load().downloadDir.trim()
            val f = File(configured.takeIf { it.startsWith("/") } ?: DEFAULT_DIR, LOG_NAME)
            f.parentFile?.mkdirs()
            if (f.exists() && f.length() > MAX_SIZE) f.delete()
            val pid = android.os.Process.myPid()
            f.appendText("${fmt.format(Date())} [$pid] $msg\n")
        }.onFailure { Log.w(TAG, "cannot write debug log to configured download directory", it) }
    }

    fun log(msg: String, t: Throwable) {
        log("$msg\n${Log.getStackTraceString(t)}")
    }
}