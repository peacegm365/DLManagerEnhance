package com.dlmanager.enhance.xposed

import android.database.Cursor
import io.github.libxposed.api.XposedInterface

/**
 * 下载列表文件名兜底（UI 进程）。
 *
 * 反编译依据（126.07.02 与 126.03.24 两版实测）：
 * - 126.07：`F0/p.d(Cursor)` 私有 + `T0.1/l.k(Context,Cursor)` 静态；
 *   126.03.24：`F0.p` 整类不存在，只有 `S0/l.l(Context,Cursor)`。
 *   → 不再写死类名，用 {@link HostResolvers.cursorNameMethods} 按锚点解析（`local_uri` / `local_filename`）。
 * - 下载中 `_data` 为空 → 读取函数返回 `""` → 列表决策 `title 空 + localFileName 空 → 显示 URL`
 *   （这就是「下载中显示不出来」的根因）；下载完成后 `_data` 写回才正常。
 * - 兜底：返回空时从 cursor 的 `hint` 列取文件名（`hint` 含 "/" 取最后一段，否则原值）。
 *   `hint` 是 `setDestinationInExternalPublicDir(DIRECTORY_DOWNLOADS, name)` 入队时写入的目标文件名，
 *   下载中就已存在。
 * - 展示名计算 `K0.b.g()` / `J0.a.g()`：类内唯一 protected 无参 void。
 */
object LocalNameHooks {

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookLocalFileNameRead(api, cl) }
            .onFailure { Trace.log("local name hook FAIL: $it") }
        runCatching { hookDisplayName(api, cl) }
            .onFailure { Trace.log("display name hook FAIL: $it") }
        Trace.log("LocalNameHooks installed")
    }

    private fun hookLocalFileNameRead(api: XposedInterface, cl: ClassLoader) {
        val targets = HostResolvers.cursorNameMethods(cl)
        if (targets.isEmpty()) {
            Trace.log("local name: no cursor name method resolved")
            return
        }
        for (m in targets) {
            api.hook(m).intercept { chain ->
                val cursor = chain.getArg(0) as? Cursor ?: chain.getArg(1) as? Cursor
                val orig = runCatching { chain.proceed() }.getOrNull() as? String
                if (!orig.isNullOrEmpty()) return@intercept orig
                val fallback = cursor?.let { hintFileName(it) }
                Trace.log("local name fallback hint=$fallback (${m.declaringClass.simpleName}.${m.name})")
                fallback ?: orig
            }
            Trace.log("local name hook installed (${m.declaringClass.name}.${m.name})")
        }
    }

    private fun hookDisplayName(api: XposedInterface, cl: ClassLoader) {
        val cls = HostResolvers.taskModel(cl) ?: run {
            Trace.log("display name: task model not resolved")
            return
        }
        val path = HostResolvers.modelField(cls, "i", String::class.java) ?: return
        val title = HostResolvers.modelField(cls, "c", String::class.java) ?: return
        val url = HostResolvers.modelField(cls, "o", String::class.java) ?: return
        val method = HostResolvers.taskDisplayNameMethod(cls) ?: return
        api.hook(method).intercept { chain ->
            val obj = chain.getThisObject()
            val before = title.get(obj) as? String
            val local = path.get(obj) as? String
            val result = chain.proceed()
            val after = title.get(obj) as? String
            val source = url.get(obj) as? String
            if (!after.isNullOrBlank() && com.dlmanager.enhance.abdm.DownloadName.isGenerated(after) && source != null) {
                com.dlmanager.enhance.abdm.DownloadName.fromUrl(source)?.let { title.set(obj, it) }
            }
            if (after.isNullOrBlank()) {
                val fallback = local?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                    ?: before?.takeIf { it.isNotBlank() }
                if (fallback != null) title.set(obj, fallback)
            }
            result
        }
        Trace.log("display name hook installed (${cls.name}.${method.name})")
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