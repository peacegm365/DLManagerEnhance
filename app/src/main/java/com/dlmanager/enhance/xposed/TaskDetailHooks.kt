package com.dlmanager.enhance.xposed

import com.dlmanager.enhance.engine.Names
import io.github.libxposed.api.XposedInterface

/**
 * 任务详情页增强（UI 进程）——注入多线程分段进度面板。
 *
 * 保留两处 hook，全部走 {@link HostResolvers} 解析，不写死混淆名：
 * - 详情页绑定任务模型的方法（126.07=`DownloadTaskDetailActivity.C(K0.b)` /
 *   126.03.24=`F(J0.a)`）：后置注入「分段进度」面板；
 * - 文件打开入口（126.07=`T0.r.u(Context,K0.b)` / 126.03.24=`S0.r.z(Context,J0.a)`）：
 *   APK 仅在已安装版本不低于下载版本时启动应用，否则继续原生文件打开流程。
 */
object TaskDetailHooks {
    private const val CLS_TASK_DETAIL =
        "com.android.providers.downloads.ui.activity.DownloadTaskDetailActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookTaskBind(api, cl) }
            .onFailure { Trace.log("task detail bind hook FAIL: $it") }
        runCatching { hookApkOpen(api, cl) }
            .onFailure { Trace.log("APK open hook FAIL: $it") }
        Trace.log("TaskDetailHooks installed (no UI injection)")
    }

    // ------------------------------------------------------------------
    // 详情页绑定任务模型：后置注入分段进度面板
    // ------------------------------------------------------------------
    /**
     * 详情页绑定任务模型时注入多线程进度面板。
     *
     * 宿主更新到 126.07 后 Fragment 类名漂移，唯一稳定的是 bind 方法签名（单参数=任务模型、void）。
     */
    private fun hookTaskBind(api: XposedInterface, cl: ClassLoader) {
        val actCls = Class.forName(CLS_TASK_DETAIL, false, cl)
        val modelCls = HostResolvers.taskModel(cl) ?: run {
            Trace.log("task detail: model not resolved")
            return
        }
        val idField = HostResolvers.modelField(modelCls, "b", Long::class.javaPrimitiveType)
        val binds = HostResolvers.detailBindMethods(actCls, modelCls)
        if (binds.isEmpty()) {
            Trace.log("task detail: bind method not resolved")
            return
        }
        for (m in binds) {
            api.hook(m).intercept { chain ->
                val r = chain.proceed()
                val task = chain.getArg(0)
                val taskId = idField?.let { runCatching { it.getLong(task) }.getOrNull() }
                runCatching {
                    val activity = chain.getThisObject() as? android.app.Activity ?: return@runCatching
                    val id = taskId ?: return@runCatching
                    // 资源 id 必须触发时再解析：install 阶段宿主 Context 未就绪，resId 会返回 0 → findViewById(0)=null → 面板永不注入。
                    val titleId = HostResolvers.resId(cl, "item_title_card", "id")
                    if (titleId == 0) { Trace.log("part panel: item_title_card not resolved"); return@runCatching }
                    val title = activity.findViewById<android.widget.RelativeLayout>(titleId) ?: run {
                        Trace.log("part panel: title view not found (id=$titleId)")
                        return@runCatching
                    }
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
                android.util.Log.i("DLM-Detail", "bind taskId=$taskId panel-injected")
                r
            }
            Trace.log("task detail bind hook installed (${actCls.simpleName}.${m.name})")
        }
    }

    internal fun canOpenInstalledApk(installed: Long, downloaded: Long): Boolean = installed >= downloaded

    @Suppress("DEPRECATION")
    private fun apkVersion(info: android.content.pm.PackageInfo): Long =
        if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    /** APK launch is allowed only after checking the archive and installed versions. */
    private fun hookApkOpen(api: XposedInterface, cl: ClassLoader) {
        val modelCls = HostResolvers.taskModel(cl) ?: return
        val method = HostResolvers.apkOpenMethod(cl, modelCls) ?: run {
            Trace.log("APK open: method not resolved")
            return
        }
        val pathField = HostResolvers.modelField(modelCls, "i", String::class.java) ?: return
        val titleField = HostResolvers.modelField(modelCls, "c", String::class.java) ?: return
        val mimeField = HostResolvers.modelField(modelCls, "g", String::class.java) ?: return
        api.hook(method).intercept { chain ->
            val task = chain.getArg(1) ?: return@intercept chain.proceed()
            val path = pathField.get(task) as? String
            val isApk = Names.isApkFile(path) || Names.isApkFile(titleField.get(task) as? String) ||
                (mimeField.get(task) as? String).equals(Names.APK_MIME, ignoreCase = true)
            if (!isApk) return@intercept chain.proceed()

            val context = chain.getArg(0) as? android.content.Context ?: return@intercept false
            if (path.isNullOrBlank()) return@intercept false
            runCatching {
                val pm = context.packageManager
                val archive = pm.getPackageArchiveInfo(path, 0) ?: return@runCatching false
                val installed = pm.getPackageInfo(archive.packageName, 0)
                if (!canOpenInstalledApk(apkVersion(installed), apkVersion(archive))) return@runCatching false
                val launch = pm.getLaunchIntentForPackage(archive.packageName) ?: return@runCatching false
                context.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
        Trace.log("APK version-aware open hook installed (${method.declaringClass.name}.${method.name})")
    }
}