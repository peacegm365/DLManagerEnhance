package com.dlmanager.enhance.xposed

import android.database.Cursor
import io.github.libxposed.api.XposedInterface

/**
 * 下载中列表文件名兜底（UI 进程）——hook `F0/p.d(Cursor)`（localFileName 读取）。
 *
 * 反编译依据（`下载管理-com.android.providers.downloads.ui-126.07.02.806006_src`）：
 * - `F0/p.d(Cursor)` 读 localFileName：优先 `local_uri`（D=true 时 parse().getPath()），
 *   否则 `local_filename`（= `_data AS local_filename`）。
 * - 下载中 `_data` 为空 → `d()` 返回 `""` → 列表 `T0/s.j(title, localFileName, url)` 决策：
 *   title 空 + localFileName 空 → 显示 URL（这就是「下载中显示不出来」的根因）。
 * - 下载完成后 `_data` 写回 → 显示正常。
 *
 * 兜底：`d()` 返回空时，从 cursor 的 `hint` 列取文件名（`hint` 含 "/" 取最后一段，否则原值）。
 * `hint` 是 `setDestinationInExternalPublicDir(DIRECTORY_DOWNLOADS, name)` 入队时写入的
 * 目标文件名（不含 "/" 时 chooseFilename 直接当文件名），下载中就已存在。
 */
object LocalNameHooks {
    private const val CLS_CURSOR_ADAPTER = "F0.p"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookLocalFileNameRead(api, cl) }
            .onFailure { Trace.log("local name hook FAIL: $it") }
        Trace.log("LocalNameHooks installed (F0/p.d fallback)")
    }

    private fun hookLocalFileNameRead(api: XposedInterface, cl: ClassLoader) {
        val cls = Class.forName(CLS_CURSOR_ADAPTER, false, cl)
        val m = cls.getDeclaredMethod("d", Cursor::class.java).apply { isAccessible = true }
        api.hook(m).intercept { chain ->
            val cursor = chain.getArg(0) as? Cursor
            val orig = runCatching { chain.proceed() }.getOrNull() as? String
            if (!orig.isNullOrEmpty()) return@intercept orig
            // 原返回空 → 从 hint 列兜底
            val fallback = cursor?.let { hintFileName(it) }
            Trace.log("local name fallback hint=$fallback")
            fallback ?: orig
        }
        Trace.log("local name hook installed (F0/p.d)")
    }

    /** 从 cursor 的 hint 列取文件名（含 "/" 取最后一段，否则原值） */
    private fun hintFileName(cursor: Cursor): String? = runCatching {
        val idx = cursor.getColumnIndex("hint")
        if (idx < 0) return null
        val hint = cursor.getString(idx) ?: return null
        if (hint.isBlank()) return null
        hint.substringAfterLast('/').ifBlank { null }
    }.getOrNull()
}
