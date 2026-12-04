package com.dlmanager.enhance.xposed

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.github.libxposed.api.XposedInterface

/**
 * 已下载的 .torrent 点击「打开」→ 直接进宿主「选择子文件下载」页，不弹系统「打开方式」选择器。
 *
 * 之前 hook ContextImpl/Activity.startActivity 从未触发：宿主走的是系统文件打开流程，
 * 最终由 AMS 弹 ResolverActivity。所有 Activity 启动都经过 Instrumentation.execStartActivity，
 * 这里能拿到原始 intent，是唯一可靠的汇聚点。
 */
object BtOpenHooks {
    private const val BT_EXT = "torrent"
    private const val BT_ACTIVITY = "com.android.providers.downloads.ui.activity.BtSubfileActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val instCls = runCatching {
            Class.forName("android.app.Instrumentation", false, cl)
        }.getOrNull() ?: run {
            Trace.log("bt open: Instrumentation not found")
            return
        }
        var installed = 0
        for (m in instCls.declaredMethods) {
            if (m.name != "execStartActivity") continue
            val pt = m.parameterTypes
            val intentIdx = pt.indexOfFirst { it == Intent::class.java }
            if (intentIdx < 0) continue
            runCatching {
                m.isAccessible = true
                api.hook(m).intercept { chain ->
                    val intent = chain.getArg(intentIdx) as? Intent
                    if (intent != null && isTorrentView(intent)) {
                        // who 通常是第 0 个 Context/Activity 参数
                        val ctx = chain.getArgs().firstOrNull { it is Context } as? Context
                        val path = torrentPath(intent)
                        if (ctx != null && !path.isNullOrBlank()) {
                            val launched = runCatching { openBtSubfile(ctx, path) }
                                .onFailure { Trace.log("bt open: redirect FAIL", it) }
                                .getOrDefault(false)
                            if (launched) {
                                Trace.log("bt open: REDIRECTED torrent path=$path")
                                return@intercept null
                            }
                        } else {
                            Trace.log("bt open: torrent detected but no ctx/path: ctx=$ctx path=$path data=${intent.data}")
                        }
                    }
                    chain.proceed()
                }
                installed++
            }.onFailure { Trace.log("bt open: hook execStartActivity FAIL", it) }
        }
        Trace.log("bt open: execStartActivity hook installed ($installed methods)")
    }

    private fun resolveContext(who: Any?): Context? = when (who) {
        is Context -> who
        is Activity -> who
        else -> null
    }

    /** 判断是不是打开 torrent 的 VIEW intent（兼容 file:// 和 content://） */
    private fun isTorrentView(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_VIEW) return false
        return torrentPath(intent) != null
    }

    private fun torrentPath(intent: Intent): String? {
        // 1) 直接 data 路径
        intent.data?.let { uri ->
            val p = uri.path
            if (p != null && p.endsWith(".$BT_EXT", ignoreCase = true)) return p
            val last = uri.lastPathSegment
            if (last != null && last.endsWith(".$BT_EXT", ignoreCase = true)) {
                // content:// 需要从文件名判断，路径通常不可直接用；交给 openBtSubfile 处理
                return p ?: last
            }
        }
        // 2) display_name / 文件名 extra
        for (key in arrayOf("display_name", "android.intent.extra.TITLE")) {
            val name = intent.getStringExtra(key)
            if (name != null && name.endsWith(".$BT_EXT", ignoreCase = true)) {
                return intent.data?.path
            }
        }
        return null
    }

    private fun openBtSubfile(ctx: Context, path: String): Boolean {
        // intent 里的路径可能是 /external_files/... (SAF/content 转换)，映射到真实存储路径
        val candidates = LinkedHashSet<String>()
        candidates.add(path)
        if (path.startsWith("/external_files/")) {
            candidates.add("/storage/emulated/0/" + path.removePrefix("/external_files/"))
        }
        if (path.startsWith("/storage/emulated/0/") == false && path.startsWith("/sdcard/") == false) {
            candidates.add("/storage/emulated/0/Download/DLManager/" + path.substringAfterLast('/'))
        }
        val real = candidates.firstOrNull { java.io.File(it).exists() }
        if (real == null) {
            Trace.log("bt open: torrent file missing, tried=$candidates")
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setClassName(ctx.packageName, BT_ACTIVITY)
            putExtra("filepath", real)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
        Trace.log("bt open: opening real=$real")
        return true
    }
}