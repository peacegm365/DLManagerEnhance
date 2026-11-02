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
            Trace.log("task detail bind taskId=$taskId cls=${task?.javaClass?.name}")
            r
        }
        Trace.log("task detail bind hook installed (DownloadTaskDetailActivity.C)")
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