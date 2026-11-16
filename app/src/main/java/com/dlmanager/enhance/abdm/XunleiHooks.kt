package com.dlmanager.enhance.abdm

import android.app.Application
import android.util.Log
import io.github.libxposed.api.XposedInterface

/**
 * 把「下载管理程序」里的迅雷下载引擎整体换成 AB Download Manager。
 *
 * 拦截点是迅雷 SDK 的公开 API 层（com.xunlei.downloadlib.XLDownloadManager），
 * 上层业务（XLDownloadThread 的通知 / 数据库 / 状态机）原样保留，只把真正
 * 干活的下层换成 ABDM。
 *
 * 只接管 P2SP（普通 HTTP/HTTPS）任务；BT / 磁力 / emule 仍走原生迅雷，
 * 因为 ABDM 没有这些协议引擎。
 */
object XunleiHooks {
    private const val TAG = "DLM-XLHook"
    private const val MGR = "com.xunlei.downloadlib.XLDownloadManager"
    private const val PARAM_P2SP = "com.xunlei.downloadlib.parameter.P2spTaskParam"
    private const val PARAM_GET_TASK_ID = "com.xunlei.downloadlib.parameter.GetTaskId"
    private const val PARAM_TASK_INFO = "com.xunlei.downloadlib.parameter.XLTaskInfo"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val app = currentApplication()
        if (app != null) {
            runCatching { XunleiCompat.attach(app) }
                .onFailure { Log.e(TAG, "attach engine failed", it) }
        }

        val mgrCls = runCatching { Class.forName(MGR, false, cl) }.getOrNull()
        if (mgrCls == null) {
            Log.w(TAG, "$MGR not found, skip")
            return
        }
        val p2spCls = Class.forName(PARAM_P2SP, false, cl)
        val taskIdCls = Class.forName(PARAM_GET_TASK_ID, false, cl)
        val taskInfoCls = Class.forName(PARAM_TASK_INFO, false, cl)
        val longT = Long::class.javaPrimitiveType!!
        val intT = Int::class.javaPrimitiveType!!

        // 1) createP2spTask(P2spTaskParam, GetTaskId) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("createP2spTask", p2spCls, taskIdCls)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                // 引擎总开关关闭 → 回退原生迅雷
                if (!AbdmSettings.load().enabled) return@intercept chain.proceed()
                // m3u8 走的是分片清单合并，ABDM 的 HttpDownloader 不适用 → 放行原生
                if (isM3u8Caller()) return@intercept chain.proceed()
                runCatching {
                    val args = chain.getArgs()
                    val ctx = resolveContext(chain.getThisObject()) ?: app
                    XunleiCompat.createP2spTask(ctx, args[0] ?: return@runCatching 1, args[1])
                }.onFailure { Log.w(TAG, "createP2spTask body failed", it) }.getOrDefault(1)
            }
            Log.i(TAG, "hooked createP2spTask")
        }.onFailure { Log.e(TAG, "hook createP2spTask failed", it) }

        // 2) startTask(long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("startTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                XunleiCompat.startTask(tid)
            }
            Log.i(TAG, "hooked startTask")
        }.onFailure { Log.e(TAG, "hook startTask failed", it) }

        // 3) stopTask(long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("stopTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                XunleiCompat.stopTask(tid)
            }
            Log.i(TAG, "hooked stopTask")
        }.onFailure { Log.e(TAG, "hook stopTask failed", it) }

        // 3b) stopTaskWithReason(long, int) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("stopTaskWithReason", longT, intT)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                XunleiCompat.stopTask(tid)
            }
            Log.i(TAG, "hooked stopTaskWithReason")
        }.onFailure { Log.e(TAG, "hook stopTaskWithReason failed", it) }

        // 4) releaseTask(long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("releaseTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                XunleiCompat.releaseTask(tid)
            }
            Log.i(TAG, "hooked releaseTask")
        }.onFailure { Log.e(TAG, "hook releaseTask failed", it) }

        // 5) getTaskInfo(long, int, XLTaskInfo) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("getTaskInfo", longT, intT, taskInfoCls)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                runCatching {
                    val args = chain.getArgs()
                    val tid = (args[0] as? Long) ?: 0L
                    if (!XunleiCompat.hasTask(tid)) return@runCatching chain.proceed()
                    val info = args[2] ?: return@runCatching 1
                    XunleiCompat.getTaskInfo(tid, info)
                }.onFailure { Log.w(TAG, "getTaskInfo body failed", it) }.getOrDefault(1)
            }
            Log.i(TAG, "hooked getTaskInfo")
        }.onFailure { Log.e(TAG, "hook getTaskInfo failed", it) }

        // 6) setSpeedLimit(long, long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("setSpeedLimit", longT, longT)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                val limit = (chain.getArg(1) as? Long) ?: 0L
                XunleiCompat.setSpeedLimit(tid, limit)
            }
            Log.i(TAG, "hooked setSpeedLimit")
        }.onFailure { Log.e(TAG, "hook setSpeedLimit failed", it) }

        // 7) 强制 HTTP/HTTPS 任务走迅雷线程（= 我们的 ABDM）
        //    BT / 磁力 / emule / m3u8 的类型判定在 mark 之前就分支了，不受影响
        runCatching {
            val infoCls = Class.forName(
                "com.android.providers.downloads.service.DownloadInfo", false, cl
            )
            val getThread = infoCls.getDeclaredMethod("getDownloadThread")
                .apply { isAccessible = true }
            val markField = infoCls.getDeclaredField("mXlTaskOpenMark")
                .apply { isAccessible = true }
            api.hook(getThread).intercept { chain ->
                // 引擎开启时才强制走迅雷线程（= ABDM）；关闭则保持原厂行为
                if (AbdmSettings.load().enabled) {
                    runCatching { markField.setInt(chain.getThisObject(), 1) }
                        .onFailure { Log.w(TAG, "force xl mark failed", it) }
                }
                chain.proceed()
            }
            Log.i(TAG, "hooked getDownloadThread (force ABDM for HTTP/HTTPS)")
        }.onFailure { Log.e(TAG, "hook getDownloadThread failed", it) }

        // 8) 下载头阶段：跳过迅雷 native 的 header 轮询，直接回填 ABDM 探测到的长度
        runCatching {
            val threadCls = Class.forName(
                "com.android.providers.downloads.xunlei.XLDownloadThread", false, cl
            )
            val stateCls = Class.forName(
                "com.android.providers.downloads.model.State", false, cl
            )
            val m = threadCls.getDeclaredMethod("getDownloadHeader", longT, stateCls)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) {
                    chain.proceed()
                } else {
                    runCatching { XunleiCompat.prepareState(tid, chain.getArg(1)!!) }
                        .onFailure { Log.w(TAG, "prepareState failed", it) }
                    null
                }
            }
            Log.i(TAG, "hooked getDownloadHeader (ABDM supplies length)")
        }.onFailure { Log.e(TAG, "hook getDownloadHeader failed", it) }

        Log.i(TAG, "xunlei -> ABDM hooks installed")
    }

    // ------------------------------------------------------------------ 工具

    private fun resolveContext(managerInstance: Any?): Application? {
        if (managerInstance == null) return currentApplication()
        for (field in managerInstance.javaClass.declaredFields) {
            if (android.content.Context::class.java.isAssignableFrom(field.type)) {
                runCatching {
                    field.isAccessible = true
                    val v = field.get(managerInstance)
                    if (v is android.content.Context) return v.applicationContext as? Application
                }
            }
        }
        return currentApplication()
    }

    private fun currentApplication(): Application? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getMethod("currentApplication").invoke(null) as? Application
    }.getOrNull()

    /** 调用方是否来自 m3u8 下载线程（这类任务必须保留原生实现） */
    private fun isM3u8Caller(): Boolean = runCatching {
        Thread.currentThread().stackTrace.any { it.className.contains("m3u8") }
    }.getOrDefault(false)
}