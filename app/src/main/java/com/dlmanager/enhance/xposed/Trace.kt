package com.dlmanager.enhance.xposed

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 模块追踪日志：已禁用（生产版本不写日志）。
 */
object Trace {
    fun log(msg: String) {
        // 日志已禁用，不写入任何文件
    }
}