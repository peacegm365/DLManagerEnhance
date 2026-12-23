package com.dlmanager.enhance.xposed

import android.database.Cursor
import android.widget.ImageView
import com.dlmanager.enhance.engine.Names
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
        runCatching { hookApkFallbackIcon(api, cl) }
            .onFailure { Trace.log("APK fallback icon hook FAIL", it) }
        Trace.log("LocalNameHooks installed")
    }

    private fun hookApkFallbackIcon(api: XposedInterface, cl: ClassLoader) {
        val model = HostResolvers.taskModel(cl) ?: return
        val path = HostResolvers.modelField(model, "i", String::class.java) ?: return
        val title = HostResolvers.modelField(model, "c", String::class.java) ?: return
        val adapter = Class.forName("${ModuleRuntime.UI_PKG}.adapter.b", false, cl)
        val fallback = adapter.declaredMethods.singleOrNull {
            it.returnType == Void.TYPE && it.parameterTypes.contentEquals(
                arrayOf(android.content.Context::class.java, ImageView::class.java, model),
            )
        } ?: return
        api.hook(fallback).intercept { chain ->
            val task = chain.getArg(2)
            val image = chain.getArg(1) as? ImageView
            if (image != null && task != null &&
                (Names.isApkFile(path.get(task) as? String) || Names.isApkFile(title.get(task) as? String))) {
                val context = image.context
                val icon = context.resources.getIdentifier("file_icon_apk", "drawable", context.packageName)
                if (icon != 0) {
                    image.setImageResource(icon)
                    return@intercept null
                }
            }
            chain.proceed()
        }
    }

    private fun hookLocalFileNameRead(api: XposedInterface, cl: ClassLoader) {
        val targets = HostResolvers.cursorNameMethods(cl)
        if (targets.isEmpty()) {
            Trace.log("local name: no cursor name method resolved")
            return
        }
        for (m in targets) {
            api.hook(m).intercept { chain ->
                val cursor = (chain.getArg(0) as? Cursor)
                    ?: if (m.parameterCount > 1) chain.getArg(1) as? Cursor else null
                val orig = chain.proceed() as? String
                val id = cursor?.let { c -> c.getColumnIndex("_id").takeIf { it >= 0 }?.let(c::getLong) }
                if (!orig.isNullOrEmpty() && !isTaskIdName(orig, id)) return@intercept orig
                cursor?.let { hintFileName(it) } ?: orig
            }
            Trace.log("local name hook installed (${m.declaringClass.name}.${m.name})")
        }
    }

    private fun hookDisplayName(api: XposedInterface, cl: ClassLoader) {
        val cls = HostResolvers.taskModel(cl) ?: run {
            Trace.log("display name: task model not resolved")
            return
        }
        val idField = HostResolvers.modelField(cls, "b", java.lang.Long.TYPE) ?: return
        val path = HostResolvers.modelField(cls, "i", String::class.java) ?: return
        val title = HostResolvers.modelField(cls, "c", String::class.java) ?: return
        val url = HostResolvers.modelField(cls, "o", String::class.java) ?: return
        val method = HostResolvers.taskDisplayNameMethod(cls) ?: return
        api.hook(method).intercept { chain ->
            val obj = chain.getThisObject()
            val before = title.get(obj) as? String
            val local = path.get(obj) as? String
            val result = chain.proceed()

            // BT 任务：bt_detail 里记录的是用户勾选要下载的文件（种子可能含多个子文件，但只会写入所选的那条）。
            // 列表卡应显示该文件名，而不是种子标题。判据用「bt_detail 有对应 download_id 的行」，最准确。
            val taskId = runCatching { idField.getLong(obj) }.getOrNull()
            if (taskId != null) {
                val btName = btFileNames[taskId] ?: queryBtFileName(cl, taskId)?.also { btFileNames[taskId] = it }
                if (!btName.isNullOrBlank()) {
                    title.set(obj, btName)
                    return@intercept result
                }
            }

            val after = title.get(obj) as? String
            val source = url.get(obj) as? String
            val fallback = when {
                after.isNullOrBlank() || isTaskIdName(after, taskId) ->
                    before?.takeIf { Names.isValid(it) && !isTaskIdName(it, taskId) }
                        ?: local?.substringAfterLast('/')?.takeIf { Names.isValid(it) && !isTaskIdName(it, taskId) }
                        ?: source?.let(Names::fromUrl)
                Names.isGenerated(after) -> source?.let(Names::fromUrl)
                else -> null
            }
            if (fallback != null) title.set(obj, fallback)
            result
        }
        Trace.log("display name hook installed (${cls.name}.${method.name})")
    }

    /** download_id → 子文件名（bt_detail 只有用户勾选的文件行；按任务 id 缓存，任务重建后 id 变化自然失效） */
    private val btFileNames = java.util.concurrent.ConcurrentHashMap<Long, String>()

    private fun queryBtFileName(cl: ClassLoader, downloadId: Long): String? = runCatching {
        val ctx = HostResolvers.hostContext(cl) ?: return null
        ctx.contentResolver.query(
            android.net.Uri.parse("content://downloads/all_downloads_download_bt_detail"),
            arrayOf("torrent_file_name"), "download_id=?",
            arrayOf(downloadId.toString()), "_id ASC",
        )?.use { c ->
            // 必须按列名取值：provider 会自动把 _id 追加到投影最前面，getString(0) 拿到的是 _id。
            val idx = c.getColumnIndex("torrent_file_name")
            if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.takeIf { it.isNotBlank() } else null
        }
    }.onFailure { Trace.log("bt name query FAIL id=$downloadId", it) }.getOrNull()

    // Some host queries expose content://downloads/.../<id> as local_uri, not a file path.
    private fun isTaskIdName(value: String, id: Long?): Boolean =
        id != null && id >= 0 && value.substringAfterLast('/') == id.toString()

    /** 从 cursor 的 hint 列取文件名（含 "/" 取最后一段，否则原值） */
    private fun hintFileName(cursor: Cursor): String? = runCatching {
        val idx = cursor.getColumnIndex("hint")
        if (idx < 0) return null
        val hint = cursor.getString(idx) ?: return null
        if (hint.isBlank()) return null
        hint.substringAfterLast('/').ifBlank { null }
    }.getOrNull()
}