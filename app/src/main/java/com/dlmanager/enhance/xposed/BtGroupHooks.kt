package com.dlmanager.enhance.xposed

import android.content.Context
import android.database.Cursor
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 把 BT 种子的子文件在「下载中」列表里以「BT 名」作分组副标题平铺显示，样式沿用宿主原生分组头 + 任务卡。
 *
 * 落点：hook 列表 adapter 的 `B()`（126.07=r0.1/b.B / i0.1/c.B）——
 * 它直接返回填充好的最终显示列表 h，且被 getItemCount/getItemViewType 频繁调用。
 * 在它返回后对 h 做「就地展开」：BT 任务卡 → 「BT 名分组头卡 + 各子文件任务卡」。
 * 展开后原 BT 卡已从列表移除，下一次 B() 不再见到它，天然幂等。
 * 卡片全部克隆自宿主原卡（K0.b / J0.a），视觉与原生一致。
 */
object BtGroupHooks {
    private const val BT_URI = "content://downloads/all_downloads_download_bt_detail"
    private const val TYPE_HEADER = 0x0d   // 「下载中/已下载」分组副标题卡（viewholder.r，读模型 c 作标题）
    private const val TYPE_TASK = 0        // 普通任务卡

    fun install(api: XposedInterface, cl: ClassLoader) {
        val model = HostResolvers.taskModel(cl)
        if (model == null) { Trace.log("bt group: task model not resolved"); return }
        val f = fields(model)
        if (f.type == null || f.id == null || f.title == null) {
            Trace.log("bt group: model fields not resolved"); return
        }
        val adapter = listAdapter(cl, model)
        if (adapter == null) { Trace.log("bt group: list adapter not resolved"); return }
        val b = runCatching { adapter.getDeclaredMethod("B") }.getOrNull()
        if (b == null || b.returnType != List::class.java) {
            Trace.log("bt group: adapter.B() not found on ${adapter.name}"); return
        }
        // 已展开过的 BT 任务 id，避免宿主反复提交时重复展开导致列表膨胀。
        // 用 id 而非对象身份：宿主每次 h0 提交会新建 K0.b 卡对象，但同一任务的 id 不变。
        val expanded = java.util.Collections.synchronizedSet(HashSet<Long>())
        api.hook(b).intercept { chain ->
            val result = chain.proceed() as? MutableList<Any?>
            if (result == null) return@intercept result
            val ctx = HostResolvers.hostContext(cl) ?: return@intercept result
            runCatching {
                var changed = false
                val snapshot = ArrayList(result)
                // 模板：宿主真实的分组标题卡（标题就是「下载中」/「已下载」的那张）。
                // 克隆它可 100% 保证 type/字段与原生一致，不再靠猜 a 的取值。
                val sectionTitles = listOfNotNull(
                    hostText(cl, "download_in_process"),
                    hostText(cl, "download_complete"),
                )
                val headerTemplate = snapshot.firstOrNull { it != null && model.isInstance(it) &&
                    sectionTitles.isNotEmpty() &&
                    sectionTitles.contains(runCatching { f.title.get(it) as? String }.getOrNull())
                }
                for (i in snapshot.indices) {
                    val item = snapshot[i]
                    if (item == null || !model.isInstance(item)) continue
                    val type = runCatching { f.type.getInt(item) }.getOrNull() ?: continue
                    // 不限定 type：BT 卡的 type 随状态变化（实测下载中为 3、已完成为 4），
                    // 只要 isBt 命中就展开。
                    if (!isBt(item, f)) continue
                    val id = runCatching { f.id.getLong(item) }.getOrNull() ?: continue
                    // 幂等：同一 BT 任务 id 只展开一次
                    if (!expanded.add(id)) continue
                    val btName = runCatching { f.title.get(item) as? String }.getOrNull() ?: continue
                    val subs = querySubFiles(ctx.contentResolver, id)
                    if (subs.isEmpty()) continue
                    val pos = result.indexOf(item)
                    if (pos < 0) continue
                    val block = ArrayList<Any?>(subs.size + 1)
                    // 优先克隆宿主真实分组标题卡；拿不到模板时退回用 type 常量
                    val header = headerTemplate?.let { cloneFields(it, model) } ?: cloneFields(item, model)
                    runCatching {
                        if (headerTemplate == null) f.type.setInt(header, TYPE_HEADER)
                        f.title.set(header, btName)
                        HostResolvers.modelField(model, "u", Boolean::class.javaPrimitiveType)
                            ?.setBoolean(header, true)
                        HostResolvers.modelField(model, "t", Boolean::class.javaPrimitiveType)
                            ?.setBoolean(header, false)
                    }
                    block.add(header)
                    for (sub in subs) {
                        // 克隆原 BT 任务卡并保留其 type —— 它就是宿主真实的任务卡类型，
                        // 不改 type 才能渲染成正常任务卡（改成 0 会变成"无下载内容"空态卡）。
                        val card = cloneFields(item, model)
                        runCatching {
                            f.id.setLong(card, sub.id)
                            f.title.set(card, sub.name)
                            f.mime?.set(card, mimeOf(sub.name))
                            sub.total?.let { f.total?.setLong(card, it) }
                            sub.current?.let { f.current?.setLong(card, it) }
                        }
                        block.add(card)
                    }
                    result.removeAt(pos)
                    result.addAll(pos, block)
                    changed = true
                    Trace.log("bt group: expanded id=$id name=$btName subs=${subs.size}")
                }
            }.onFailure { Trace.log("bt group: expand FAIL", it) }
            result
        }
        Trace.log("bt group hook installed (${adapter.name}.B)")
    }

    private class Fields(
        val type: Field?, val id: Field?, val title: Field?, val mime: Field?,
        val path: Field?, val total: Field?, val current: Field?,
    )

    private fun fields(model: Class<*>): Fields = Fields(
        HostResolvers.modelField(model, "a", Int::class.javaPrimitiveType),
        HostResolvers.modelField(model, "b", java.lang.Long.TYPE),
        HostResolvers.modelField(model, "c", String::class.java),
        HostResolvers.modelField(model, "g", String::class.java),
        HostResolvers.modelField(model, "i", String::class.java),
        HostResolvers.modelField(model, "f", java.lang.Long.TYPE),
        HostResolvers.modelField(model, "j", java.lang.Long.TYPE),
    )

    /** 列表 adapter：声明 B():List 且含 7 参 h0/g0 提交方法的类（r0.1/b 与 i0.1/c） */
    private fun listAdapter(cl: ClassLoader, model: Class<*>): Class<*>? {
        val names = listOf("r0.1.b", "r0.b", "i0.1.c", "i0.c")
        return names.firstNotNullOfOrNull { n ->
            runCatching {
                val c = Class.forName(n, false, cl)
                val hasB = c.declaredMethods.any {
                    it.name == "B" && it.parameterTypes.isEmpty() && it.returnType == List::class.java
                }
                val hasSubmit = c.declaredMethods.any { it.parameterTypes.size == 7 && it.returnType == Void.TYPE }
                if (hasB && hasSubmit) c else null
            }.getOrNull()
        }
    }

    /** 宿主自己的字符串资源（按名字取，取不到返回 null） */
    private fun hostText(cl: ClassLoader, name: String): String? {
        val ctx = HostResolvers.hostContext(cl) ?: return null
        val id = HostResolvers.resId(cl, name, "string")
        if (id == 0) return null
        return runCatching { ctx.getString(id) }.getOrNull()
    }

    private fun isBt(item: Any, f: Fields): Boolean {
        val mime = runCatching { f.mime?.get(item) as? String }.getOrNull()
        val path = runCatching { f.path?.get(item) as? String }.getOrNull()
        return mime.equals("application/x-bittorrent", ignoreCase = true) ||
            path?.endsWith(".torrent", ignoreCase = true) == true
    }

    private fun cloneFields(src: Any, model: Class<*>): Any {
        val dst = model.getDeclaredConstructor().newInstance()
        for (field in model.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            runCatching { field.isAccessible = true; field.set(dst, field.get(src)) }
        }
        return dst
    }

    private data class SubFile(val id: Long, val name: String, val total: Long?, val current: Long?)

    private fun querySubFiles(cr: android.content.ContentResolver, downloadId: Long): List<SubFile> {
        val out = ArrayList<SubFile>()
        var c: Cursor? = null
        try {
            c = cr.query(android.net.Uri.parse(BT_URI), null, "download_id=?",
                arrayOf(downloadId.toString()), "_id ASC") ?: return out
            val iId = c.getColumnIndex("_id")
            val iName = c.getColumnIndex("torrent_file_name")
            val iTotal = c.getColumnIndex("torrent_file_size")
            val iCur = c.getColumnIndex("current_size")
            while (c.moveToNext()) {
                val id = if (iId >= 0) c.getLong(iId) else -1L
                val name = if (iName >= 0) c.getString(iName) ?: continue else continue
                val total = if (iTotal >= 0) c.getLong(iTotal) else null
                val cur = if (iCur >= 0) c.getLong(iCur) else null
                out.add(SubFile(id, name, total, cur))
            }
        } catch (t: Throwable) {
            Trace.log("bt group: query bt_detail FAIL", t)
        } finally { runCatching { c?.close() } }
        return out
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "apk" -> "application/vnd.android.package-archive"
        "mp4", "mkv", "avi", "mov" -> "video/*"
        "mp3", "flac", "wav", "m4a" -> "audio/*"
        "zip", "rar", "7z" -> "application/zip"
        "jpg", "jpeg", "png", "gif" -> "image/*"
        else -> "application/octet-stream"
    }
}