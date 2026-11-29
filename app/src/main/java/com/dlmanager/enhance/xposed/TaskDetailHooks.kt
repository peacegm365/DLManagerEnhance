package com.dlmanager.enhance.xposed

import io.github.libxposed.api.XposedInterface

/**
 * 任务详情页增强（UI 进程）——已移除多线程进度条（用户要求）。
 *
 * 当前仅保留 hook 注册占位，不做任何 UI 注入。
 * 保留 hookTaskBind 便于后续扩展（如 URL 显示等）。
 */
object TaskDetailHooks {
    private const val CLS_TASK_DETAIL =
        "com.android.providers.downloads.ui.activity.DownloadTaskDetailActivity"
    private const val CLS_TASK_MODEL = "K0.b"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookTaskBind(api, cl) }
            .onFailure { Trace.log("task detail bind hook FAIL: $it") }
        runCatching { hookApkOpen(api, cl) }
            .onFailure { Trace.log("APK open hook FAIL: $it") }
        Trace.log("TaskDetailHooks installed (no UI injection)")
    }

    // ------------------------------------------------------------------
    // DownloadTaskDetailActivity.C(K0/b) 后置：仅记录，不注入 UI
    // ------------------------------------------------------------------
    private fun hookTaskBind(api: XposedInterface, cl: ClassLoader) {
        val actCls = Class.forName(CLS_TASK_DETAIL, false, cl)
        val modelCls = Class.forName(CLS_TASK_MODEL, false, cl)
        val m = actCls.getDeclaredMethod("C", modelCls).apply { isAccessible = true }
        api.hook(m).intercept { chain ->
            val r = chain.proceed()
            val task = chain.getArg(0)
            val taskId = runCatching {
                fieldInHierarchy(task.javaClass, "b")?.getLong(task)
            }.getOrNull()
            runCatching {
                val activity = chain.getThisObject() as? android.app.Activity ?: return@runCatching
                val id = taskId ?: return@runCatching
                val titleId = activity.resources.getIdentifier("item_title_card", "id", activity.packageName)
                val title = activity.findViewById<android.widget.RelativeLayout>(titleId) ?: return@runCatching
                val tag = "dlm_ab_part_panel"
                val panel = title.findViewWithTag<AbPartPanel>(tag) ?: run {
                    val original = android.widget.RelativeLayout(activity).apply { this.id = android.view.View.generateViewId() }
                    while (title.childCount > 0) {
                        val child = title.getChildAt(0)
                        val params = child.layoutParams
                        title.removeViewAt(0)
                        original.addView(child, params)
                    }
                    val content = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.VERTICAL }
                    content.addView(original, android.widget.LinearLayout.LayoutParams(-1, -2))
                    val inserted = AbPartPanel(activity).apply { this.tag = tag }
                    content.addView(inserted, android.widget.LinearLayout.LayoutParams(-1, -2))
                    title.addView(content, android.widget.RelativeLayout.LayoutParams(-1, -2))
                    inserted
                }
                panel.bind(id)
            }.onFailure { Trace.log("part panel injection failed", it) }
            Trace.log("task detail bind taskId=$taskId cls=${task?.javaClass?.name}")
            r
        }
        Trace.log("task detail bind hook installed (DownloadTaskDetailActivity.C)")
    }

    /** 仅跳过宿主对 APK 的“打开已安装应用”分支，让调用方继续原生文件打开流程。 */
    private fun hookApkOpen(api: XposedInterface, cl: ClassLoader) {
        val modelCls = Class.forName(CLS_TASK_MODEL, false, cl)
        val method = Class.forName("T0.r", false, cl)
            .getDeclaredMethod("u", android.content.Context::class.java, modelCls)
            .apply { isAccessible = true }
        val pathField = modelCls.getDeclaredField("i").apply { isAccessible = true }
        val mimeField = modelCls.getDeclaredField("g").apply { isAccessible = true }
        api.hook(method).intercept { chain ->
            val task = chain.getArg(1)
            val isApk = runCatching {
                val path = pathField.get(task) as? String
                val mime = mimeField.get(task) as? String
                path?.endsWith(".apk", ignoreCase = true) == true ||
                    mime.equals("application/vnd.android.package-archive", ignoreCase = true)
            }.getOrDefault(false)
            if (isApk) false else chain.proceed()
        }
        Trace.log("APK file open hook installed (T0/r.u)")
    }

    private fun fieldInHierarchy(cls: Class<*>, name: String): java.lang.reflect.Field? {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true } }
            c = c.superclass
        }
        return null
    }
}