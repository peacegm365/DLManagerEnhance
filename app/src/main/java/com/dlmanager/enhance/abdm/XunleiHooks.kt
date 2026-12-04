package com.dlmanager.enhance.abdm

import android.app.Application
import com.dlmanager.enhance.xposed.Trace
import io.github.libxposed.api.XposedInterface
import java.io.File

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
    private const val MGR = "com.xunlei.downloadlib.XLDownloadManager"
    private const val PARAM_P2SP = "com.xunlei.downloadlib.parameter.P2spTaskParam"
    private const val PARAM_GET_TASK_ID = "com.xunlei.downloadlib.parameter.GetTaskId"
    private const val PARAM_TASK_INFO = "com.xunlei.downloadlib.parameter.XLTaskInfo"
    private const val THREAD_CLS = "com.android.providers.downloads.xunlei.XLDownloadThread"
    private const val STATE_CLS = "com.android.providers.downloads.model.State"
    private const val DOWNLOAD_THREAD_CLS = "com.android.providers.downloads.DownloadThread"

    /** 原始类型引用，供所有 hook 共用（避免在 install 局部定义后外部无法复用） */
    private val longT = Long::class.javaPrimitiveType!!
    private val intT = Int::class.javaPrimitiveType!!

    /**
     * 当前线程所属的迅雷 tid。
     *
     * 实现思路：hook `getTaskId()`（protected，loopProgress 每轮必调，且早于本轮的
     * checkFileSize/checkTaskStatus/checkSpace），反射读 `mTaskId`。
     * 这样不需要 hook private 方法，也能在检查点知道当前是不是 ABDM 任务。
     */
    private val xlCurrentTid = ThreadLocal<Long>()
    private val currentHostId = ThreadLocal<Long>()
    private val currentRequestedName = ThreadLocal<String>()
    /** 当前任务是否允许走 ABDM（第三方 / 下载管理界面发起 = true；系统发起 = false） */
    private val currentThirdPartyCaller = ThreadLocal<Boolean>()
    private val currentCallerPkg = ThreadLocal<String>()

    private fun isAbdmCurrentTask(): Boolean =
        (xlCurrentTid.get() ?: -1L).let { XunleiCompat.hasTask(it) }

    /**
     * 该任务的发起方是否允许走 ABDM。
     *
     * - 第三方应用（包名不带 FLAG_SYSTEM / FLAG_SYSTEM_EXT）→ ABDM
     * - 下载管理界面自身发起（用户在「新建下载」里手动提交）→ ABDM
     * - 其余（系统更新、应用商店、MIUI 组件等系统应用，或包名取不到）→ 强制原生迅雷，
     *   因为小米部分系统功能依赖小米自家下载实现，换成 ABDM 会下载失败。
     */
    private fun isThirdPartyCaller(pkg: String?, ctx: android.content.Context?, downloadFrom: Int): Boolean {
        // 用户在「下载管理」里手动新建的任务（UI 进程发起 / download_from=1）按可接管处理。
        // 必须排在 null 检查之前：provider 进程里 currentApplication() 可能取不到（宿主 Application 尚未就绪），
        // 若先判 ctx 就会把宿主自己发起的任务误判成系统调用。
        if (pkg == com.dlmanager.enhance.xposed.ModuleRuntime.UI_PKG || downloadFrom == 1) return true
        if (pkg.isNullOrBlank() || ctx == null) return false
        return runCatching {
            val flags = ctx.packageManager.getApplicationInfo(pkg, 0).flags
            // FLAG_SYSTEM(1<<1) | FLAG_SYSTEM_EXT(1<<9)：SDK 里 FLAG_SYSTEM_EXT 在当前 compileSdk 不可直接引用，用常量值
            val systemMask = android.content.pm.ApplicationInfo.FLAG_SYSTEM or 0x200
            (flags and systemMask) == 0
        }.onFailure { Trace.log("isThirdPartyCaller($pkg) FAIL: $it") }.getOrDefault(false)
    }

    private fun readMTaskId(self: Any): Long =
        runCatching {
            Class.forName(THREAD_CLS, false, self.javaClass.classLoader)
                .getDeclaredField("mTaskId").apply { isAccessible = true }.getLong(self)
        }.getOrDefault(-1L)

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching {
            com.dlmanager.enhance.xposed.Trace.setEnabled(AbdmSettings.load().debugLog)
        }
        com.dlmanager.enhance.xposed.Trace.log("MODULE BUILD=20261202-caller-split XunleiHooks.install begin")
        val app = currentApplication()
        if (app != null) {
            runCatching { XunleiCompat.attach(app) }
                .onFailure { Trace.log("attach engine failed", it) }
        }

        val mgrCls = runCatching { Class.forName(MGR, false, cl) }.getOrNull()
        if (mgrCls == null) {
            Trace.log("$MGR not found, skip")
            return
        }
        val p2spCls = Class.forName(PARAM_P2SP, false, cl)
        val taskIdCls = Class.forName(PARAM_GET_TASK_ID, false, cl)
        val taskInfoCls = Class.forName(PARAM_TASK_INFO, false, cl)
        val stateCls = Class.forName(STATE_CLS, false, cl)

        // 宿主数据库删除后（包括暂停任务），按宿主 ID 定位对应 AB 任务。
        runCatching {
            val service = Class.forName("com.android.providers.downloads.service.DownloadService", false, cl)
            val delete = service.getDeclaredMethod("deleteDownloadLocked", longT).apply { isAccessible = true }
            api.hook(delete).intercept { chain ->
                val hostId = (chain.getArg(0) as? Long) ?: -1L
                val context = chain.getThisObject() as? android.content.Context
                if (hostId >= 0 && context != null) AbdmEngine.deleteHostTask(hostId, context)
                chain.proceed()
            }
            Trace.log("hooked host deleteDownloadLocked")
        }.onFailure { Trace.log("hook host deleteDownloadLocked failed", it) }

        // 1) createP2spTask(P2spTaskParam, GetTaskId) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("createP2spTask", p2spCls, taskIdCls)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                // 引擎总开关关闭 → 回退原生迅雷
                if (!AbdmSettings.load().enabled) return@intercept chain.proceed()
                // m3u8 走的是分片清单合并，ABDM 的 HttpDownloader 不适用 → 放行原生
                if (isM3u8Caller()) return@intercept chain.proceed()
                // 只有第三方应用发起的任务才走 ABDM；系统应用发起的一律保留原生迅雷
                // （小米系统功能依赖小米下载实现，换成 ABDM 会下载失败）
                if (currentThirdPartyCaller.get() != true) {
                    Trace.log("createP2spTask: 发起方 ${currentCallerPkg.get()} 非第三方 → 原生迅雷")
                    return@intercept chain.proceed()
                }
                runCatching {
                    val args = chain.getArgs()
                    val ctx = resolveContext(chain.getThisObject()) ?: app
                    XunleiCompat.createP2spTask(ctx, args[0] ?: return@runCatching 1, args[1], currentHostId.get() ?: -1L, currentRequestedName.get())
                }.onFailure { Trace.log("createP2spTask body failed", it) }.getOrDefault(1)
            }
            Trace.log("hooked createP2spTask")
        }.onFailure { Trace.log("hook createP2spTask failed", it) }

        // 2) startTask(long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("startTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) {
                    // 非 ABDM 任务（BT/磁力等走原生迅雷）——诊断返回值，定位 114011 来源
                    val ret = chain.proceed()
                    Trace.log("startTask native tid=$tid ret=$ret")
                    return@intercept ret
                }
                XunleiCompat.startTask(tid)
            }
            Trace.log("hooked startTask")
        }.onFailure { Trace.log("hook startTask failed", it) }

        // 2b) createBtTask —— 诊断 BT 任务创建结果（ABDM 不支持 BT，只能走原生）
        runCatching {
            val btParam = runCatching { Class.forName("com.xunlei.downloadlib.parameter.BtTaskParam", false, cl) }.getOrNull()
            val getId = runCatching { Class.forName("com.xunlei.downloadlib.parameter.GetTaskId", false, cl) }.getOrNull()
            if (btParam != null && getId != null) {
                val m = mgrCls.getDeclaredMethod("createBtTask", btParam, getId).apply { isAccessible = true }
                api.hook(m).intercept { chain ->
                    val ret = runCatching { chain.proceed() }.getOrNull()
                    val tid = runCatching {
                        chain.getArg(1)?.javaClass?.getMethod("getTaskId")?.invoke(chain.getArg(1)) as? Long
                    }.getOrNull()
                    Trace.log("createBtTask tid=$tid ret=$ret")
                    ret
                }
                Trace.log("hooked createBtTask (diag)")
            }
        }.onFailure { Trace.log("hook createBtTask failed", it) }

        // 3) stopTask(long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("stopTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                XunleiCompat.stopTask(tid)
            }
            Trace.log("hooked stopTask")
        }.onFailure { Trace.log("hook stopTask failed", it) }

        // 3b) stopTaskWithReason(long, int) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("stopTaskWithReason", longT, intT)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                val reason = (chain.getArg(1) as? Int) ?: 0
                // 宿主在任务被取消/删除时使用 STATUS_CANCELED (490)。
                // 普通暂停及网络错误不能按删除处理，否则会丢失续传数据。
                if (reason == 490) XunleiCompat.markTaskDeleted(tid)
                XunleiCompat.stopTask(tid)
            }
            Trace.log("hooked stopTaskWithReason")
        }.onFailure { Trace.log("hook stopTaskWithReason failed", it) }

        // 4) releaseTask(long) -> int
        runCatching {
            val m = mgrCls.getDeclaredMethod("releaseTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                XunleiCompat.releaseTask(tid)
            }
            Trace.log("hooked releaseTask")
        }.onFailure { Trace.log("hook releaseTask failed", it) }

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
                }.onFailure { Trace.log("getTaskInfo body failed", it) }.getOrDefault(1)
            }
            Trace.log("hooked getTaskInfo")
        }.onFailure { Trace.log("hook getTaskInfo failed", it) }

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
            Trace.log("hooked setSpeedLimit")
        }.onFailure { Trace.log("hook setSpeedLimit failed", it) }

        // 7) HTTP/HTTPS 任务的线程选择：引擎开启时统一走迅雷线程（XLDownloadThread）。
        //    真正用哪个引擎由 startTask(State) 记录的发起方决定：
        //    第三方 → ABDM；系统 → 原生迅雷（见 createP2spTask 分流）。
        //    BT / 磁力 / emule / m3u8 的类型判定在 mark 之前就分支了，不受影响
        runCatching {
            val infoCls = Class.forName(
                "com.android.providers.downloads.service.DownloadInfo", false, cl
            )
            val getThread = infoCls.getDeclaredMethod("getDownloadThread")
                .apply { isAccessible = true }
            val markField = infoCls.getDeclaredField("mXlTaskOpenMark")
                .apply { isAccessible = true }
            val pkgField = infoCls.getDeclaredField("mPackage").apply { isAccessible = true }
            api.hook(getThread).intercept { chain ->
                val self = chain.getThisObject()
                val before = runCatching { markField.getInt(self) }.getOrDefault(-1)
                val callerPkg = runCatching { pkgField.get(self) as? String }.getOrNull()
                // 引擎开启时才强制走迅雷线程；关闭则保持原厂行为
                if (AbdmSettings.load().enabled) {
                    runCatching { markField.setInt(self, 1) }
                        .onFailure { Trace.log("force xl mark failed", it) }
                }
                Trace.log("getDownloadThread pkg=$callerPkg mark=$before→${if (AbdmSettings.load().enabled) 1 else before}")
                val r = chain.proceed()
                Trace.log("getDownloadThread -> ${r?.javaClass?.simpleName ?: "null"}")
                r
            }
            Trace.log("hooked getDownloadThread (发起方记录 + 线程选择)")
        }.onFailure { Trace.log("hook getDownloadThread failed", it) }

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
                    val state = chain.getArg(1)!!
                    runCatching {
                        XunleiCompat.prepareState(tid, state)
                        val update = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
                            .getDeclaredMethod("updateDatabaseFromHeaders", stateCls).apply { isAccessible = true }
                        update.invoke(chain.getThisObject(), state)
                    }.onFailure { Trace.log("prepareState/update database failed", it) }
                    null
                }
            }
            Trace.log("hooked getDownloadHeader (ABDM supplies length)")
        }.onFailure { Trace.log("hook getDownloadHeader failed", it) }

        // 9) 下载线程真正入口，用于定位断点
        runCatching {
            val threadCls2 = Class.forName(
                "com.android.providers.downloads.xunlei.XLDownloadThread", false, cl
            )
            val stateCls2 = Class.forName(
                "com.android.providers.downloads.model.State", false, cl
            )
            val m2 = threadCls2.getDeclaredMethod("executeDownload", stateCls2)
                .apply { isAccessible = true }
            api.hook(m2).intercept { chain ->
                runCatching {
                    val st = chain.getArg(0)
                    val f = st?.javaClass?.getDeclaredField("mRequestUri")
                        ?.apply { isAccessible = true }
                    Trace.log("executeDownload uri=${f?.get(st)}")
                }.onFailure { Trace.log("executeDownload log failed", it) }
                chain.proceed()
            }
            Trace.log("hooked executeDownload")
        }.onFailure { Trace.log("hook executeDownload failed", it) }

        // 10) startTask(State) 埋点：header 之后是否继续
        runCatching {
            val threadCls3 = Class.forName(
                "com.android.providers.downloads.xunlei.XLDownloadThread", false, cl
            )
            val stateCls3 = Class.forName(
                "com.android.providers.downloads.model.State", false, cl
            )
            val m3 = threadCls3.getDeclaredMethod("startTask", stateCls3)
                .apply { isAccessible = true }
            api.hook(m3).intercept { chain ->
                val state = chain.getArg(0)
                val hostId = runCatching { state?.javaClass?.getField("mId")?.getLong(state) ?: -1L }.getOrDefault(-1L)
                val callerPkg = runCatching { state?.javaClass?.getField("mPackage")?.get(state) as? String }.getOrNull()
                val downloadFrom = runCatching { state?.javaClass?.getField("mDownloadFrom")?.getInt(state) ?: -1 }.getOrDefault(-1)
                val thirdParty = isThirdPartyCaller(callerPkg, app, downloadFrom)
                currentHostId.set(hostId)
                currentCallerPkg.set(callerPkg)
                currentThirdPartyCaller.set(thirdParty)
                Trace.log("startTask(State) hostId=$hostId pkg=$callerPkg downloadFrom=$downloadFrom engine=" + (if (thirdParty) "ABDM(第三方)" else "迅雷(系统调用)"))
                val requestedName = runCatching {
                    val info = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
                        .getDeclaredField("mInfo").apply { isAccessible = true }.get(chain.getThisObject())
                    val hint = info?.javaClass?.getField("mHint")?.get(info) as? String
                    val uri = hint?.let { android.net.Uri.parse(it) }
                    val continuing = state?.javaClass?.getField("mContinuingDownload")?.getBoolean(state) ?: false
                    if (!continuing && uri?.scheme == "file") uri.lastPathSegment else null
                }.getOrNull()
                if (!requestedName.isNullOrBlank()) currentRequestedName.set(requestedName) else currentRequestedName.remove()
                try { chain.proceed() } finally {
                    currentHostId.remove(); currentRequestedName.remove()
                    currentThirdPartyCaller.remove(); currentCallerPkg.remove()
                }
            }
            Trace.log("hooked startTask(State) (caller 分流：第三方→ABDM / 系统→迅雷)")
        }.onFailure { Trace.log("hook startTask(State) failed", it) }

        // 11) 一堆 native“设置属性”方法：我们的任务不在 native 引擎里，
        //圠直接返回失败（如 setFileName -> XL_TASK_NOT_EXIST）会让上层抛异常。
        // 对这些方法：本引擎任务直接回 9000 成功，其他任务原样放行。
        val setterSigs: List<Pair<String, Array<Class<*>>>> = listOf(
            "setFileName" to arrayOf(longT, String::class.java),
            "setTaskUidWithPid" to arrayOf(longT, intT, intT),
            "setDownloadTaskOrigin" to arrayOf(longT, String::class.java),
            "changeOriginRes" to arrayOf(longT, String::class.java),
            "setOriginUserAgent" to arrayOf(longT, String::class.java),
            "setTaskSocketMark" to arrayOf(longT, intT),
        )
        for (pair in setterSigs) {
            val name = pair.first
            val sig = pair.second
            runCatching {
                val m = mgrCls.getDeclaredMethod(name, *sig).apply { isAccessible = true }
                api.hook(m).intercept { chain ->
                    val tid = (chain.getArg(0) as? Long) ?: 0L
                    if (XunleiCompat.hasTask(tid)) XunleiCompat.LXL_SUCCESS else chain.proceed()
                }
                Trace.log("hooked $name (passthrough success)")
            }.onFailure { Trace.log("hook $name failed", it) }
        }

        // 12) setHttpHeaderProperty(tid,key,value)：迅雷逐个补 HTTP 头，
        //     必须收集给 ABDM（否则 CDN 会返回 408/403）
        runCatching {
            val m = mgrCls.getDeclaredMethod(
                "setHttpHeaderProperty", longT, String::class.java, String::class.java
            ).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!XunleiCompat.hasTask(tid)) return@intercept chain.proceed()
                val k = chain.getArg(1) as? String
                val v = chain.getArg(2) as? String
                XunleiCompat.setHeader(tid, k, v)
                XunleiCompat.LXL_SUCCESS
            }
            Trace.log("hooked setHttpHeaderProperty -> ABDM headers")
        }.onFailure { Trace.log("hook setHttpHeaderProperty failed", it) }

        // throwException(String,int)：上层判定异常中断下载时调用 → 精确记录停机原因
            runCatching {
                val tcls = Class.forName("com.android.providers.downloads.xunlei.XLDownloadThread", false, cl)
                val mt = tcls.getDeclaredMethod("throwException", String::class.java, Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                api.hook(mt).intercept { chain ->
                    Trace.log("throwException: msg=${chain.getArg(0)} code=${chain.getArg(1)}")
                    Throwable("throwException stack").stackTrace.take(18).forEach { Trace.log("  at $it") }
                    chain.proceed()
                }
                Trace.log("hooked throwException")
            }.onFailure { Trace.log("hook throwException FAIL: $it") }

            // 13) 当前线程 tid 追踪：hook `getTaskId()`（protected，loopProgress 每轮必调，
        //     且本轮调用早于 checkFileSize/checkTaskStatus/checkSpace），反射读 mTaskId。
        //     这样检查点无需 hook private 方法就能知道当前是不是 ABDM 任务。
        runCatching {
            val threadCls = Class.forName(THREAD_CLS, false, cl)
            val m = threadCls.getDeclaredMethod("getTaskId").apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                xlCurrentTid.set(readMTaskId(chain.getThisObject()))
                chain.proceed()
            }
            Trace.log("hooked getTaskId (ABDM task tracking)")
        }.onFailure { Trace.log("hook getTaskId tracking failed", it) }

        // 14) 迅雷原生停机检查：ABDM 任务不兼容这些 native 语义，直接放行。
        //     根因：部分 CDN 对 HEAD/GET 返回不同 Content-Length（实测 myron OTA 包
        //     HEAD=13241328143、GET=10249390666），checkFileSize 必然 mismatch 并抛
        //     StopRequestException；ABDM 的过渡态也会被 checkTaskStatus 误判为 FAILED/STOPPED。
        fun hookCheck(name: String, params: Array<Class<*>>, shouldSkip: () -> Boolean) {
            runCatching {
                val threadCls = Class.forName(THREAD_CLS, false, cl)
                val m = threadCls.getDeclaredMethod(name, *params).apply { isAccessible = true }
                api.hook(m).intercept { chain ->
                    if (shouldSkip()) {
                        Trace.log("skip $name for ABDM task")
                        return@intercept null
                    }
                    chain.proceed()
                }
                Trace.log("hooked $name (ABDM passthrough)")
            }.onFailure { Trace.log("hook $name failed: $it") }
        }

        hookCheck("checkFileSize", arrayOf(longT)) { isAbdmCurrentTask() }
        hookCheck("checkTaskStatus", arrayOf(taskInfoCls)) { isAbdmCurrentTask() }
        hookCheck("checkSpace", arrayOf(stateCls, taskInfoCls)) { isAbdmCurrentTask() }

        // checkFileExists(File, State) 定义在 DownloadThread（XLDownloadThread 继承）
        runCatching {
            val threadCls = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
            val m = threadCls.getDeclaredMethod("checkFileExists", File::class.java, stateCls)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                if (isAbdmCurrentTask()) {
                    Trace.log("skip checkFileExists for ABDM task")
                    return@intercept null
                }
                chain.proceed()
            }
            Trace.log("hooked checkFileExists (ABDM passthrough)")
        }.onFailure { Trace.log("hook checkFileExists failed: $it") }

            Trace.log("xunlei -> ABDM hooks installed")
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