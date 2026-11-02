package com.dlmanager.enhance.xposed

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 模块追踪日志：logcat + 多目录冗余落盘。
 *
 * MIUI 下载管理会清理 /sdcard/Download 下的 .log 文件，因此同一条日志写入
 * 多个目录且**不在第一个成功后 return**，保证至少一处留痕可供取证。
 * 文件超过 [MAX_BYTES] 自动删除重写，防止无界增长。
 */
object Trace {
    private const val FILE_NAME = "dlmanager_enhance_trace.log"
    private const val MAX_BYTES = 512L * 1024

    private val dirs = listOf(
        "/storage/emulated/0/Download/DLManager",
    )

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun log(msg: String) {
        runCatching { Log.i(ModuleRuntime.TAG, msg) }
        val line = synchronized(fmt) { fmt.format(Date()) } + " " + msg + "\n"
        val bytes = line.toByteArray()
        for (dir in dirs) {
            runCatching {
                val f = File(dir, FILE_NAME)
                if (f.exists() && f.length() > MAX_BYTES) f.delete()
                FileOutputStream(f, true).use { it.write(bytes) }
            }
        }
    }
}