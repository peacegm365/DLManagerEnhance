package com.dlmanager.enhance.engine

import android.app.Application
import com.dlmanager.enhance.xposed.ModuleRuntime
import com.dlmanager.enhance.xposed.Trace
import io.github.libxposed.api.XposedInterface
import java.io.File

/**
 * 把宿主「下载管理程序」的迅雷下载引擎换成模块内置引擎。
 *
 * 拦截点在迅雷 SDK 的公开 API 层（com.xunlei.downloadlib.XLDownloadManager）：
 * 上层业务（通知 / 数据库 / 状态机 / 详情页）原样保留，只把真正干活的底层换掉。
 *
 * 接管范围：普通 HTTP/HTTPS（P2SP）；JNI 就绪时接管 BT、磁力与 eD2k。
 */
object XunleiHooks {
    private const val MGR = "com.xunlei.downloadlib.XLDownloadManager"
    private const val PARAM_P2SP = "com.xunlei.downloadlib.parameter.P2spTaskParam"
    private const val PARAM_GET_TASK_ID = "com.xunlei.downloadlib.parameter.GetTaskId"
    private const val PARAM_TASK_INFO = "com.xunlei.downloadlib.parameter.XLTaskInfo"
    private const val THREAD_CLS = "com.android.providers.downloads.xunlei.XLDownloadThread"
    private const val STATE_CLS = "com.android.providers.downloads.model.State"
    private const val DOWNLOAD_THREAD_CLS = "com.android.providers.downloads.DownloadThread"
    private const val INFO_CLS = "com.android.providers.downloads.service.DownloadInfo"

    private val longT = Long::class.javaPrimitiveType!!
    private val intT = Int::class.javaPrimitiveType!!

    private val xlCurrentTid = ThreadLocal<Long>()
    private val currentHostId = ThreadLocal<Long>()
    private val currentRequestedName = ThreadLocal<String>()
    private val currentFreshDownload = ThreadLocal<Boolean>()
    private val currentMediaMode = ThreadLocal<String>()
    private val nativeThreadInfo = ThreadLocal<Any>()
    private val currentThirdPartyCaller = ThreadLocal<Boolean>()
    private val currentCallerPkg = ThreadLocal<String>()

    private fun isEngineCurrentTask(): Boolean =
        (xlCurrentTid.get() ?: -1L).let { Bridge.hasTask(it) }

    /**
     * 发起方是否允许走模块引擎。
     *
     * - 下载管理界面自身发起（用户手动新建）→ 接管
     * - 第三方应用 → 接管
     * - 系统应用（系统更新 / 应用商店 / MIUI 组件）→ 保留原生迅雷，
     *   这些功能依赖小米自家下载实现，替换会导致下载失败。
     */
    private fun isThirdPartyCaller(pkg: String?, ctx: android.content.Context?, downloadFrom: Int): Boolean {
        if (pkg == ModuleRuntime.UI_PKG || downloadFrom == 1) return true
        if (pkg.isNullOrBlank() || ctx == null) return false
        return runCatching {
            val flags = ctx.packageManager.getApplicationInfo(pkg, 0).flags
            val systemMask = android.content.pm.ApplicationInfo.FLAG_SYSTEM or 0x200
            (flags and systemMask) == 0
        }.onFailure { Trace.log("isThirdPartyCaller($pkg) FAIL: $it") }.getOrDefault(false)
    }

    private fun readMTaskId(self: Any): Long = runCatching {
        Class.forName(THREAD_CLS, false, self.javaClass.classLoader)
            .getDeclaredField("mTaskId").apply { isAccessible = true }.getLong(self)
    }.getOrDefault(-1L)

    fun install(api: XposedInterface, cl: ClassLoader) {
        val app = currentApplication()
        app?.let {
            runCatching { Bridge.attach(app) }.onFailure { Trace.log("attach engine failed", it) }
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

        // 宿主删除下载任务（含暂停删除）→ 同步删除引擎任务
        runCatching {
            val service = Class.forName("com.android.providers.downloads.service.DownloadService", false, cl)
            val delete = service.getDeclaredMethod("deleteDownloadLocked", longT).apply { isAccessible = true }
            api.hook(delete).intercept { chain ->
                val hostId = (chain.getArg(0) as? Long) ?: -1L
                val context = chain.getThisObject() as? android.content.Context
                if (hostId >= 0 && context != null) Bridge.deleteHostTask(hostId, context)
                chain.proceed()
            }
            Trace.log("hooked host deleteDownloadLocked")
        }.onFailure { Trace.log("hook host deleteDownloadLocked failed", it) }

        // 1) createP2spTask
        runCatching {
            val m = mgrCls.getDeclaredMethod("createP2spTask", p2spCls, taskIdCls).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                if (!runCatching { Settings.load().enabled }.getOrDefault(true)) return@intercept chain.proceed()
                if (isM3u8Caller()) return@intercept chain.proceed()
                if (currentThirdPartyCaller.get() != true) {
                    Trace.log("createP2spTask: 发起方 ${currentCallerPkg.get()} 非第三方 → 原生引擎")
                    return@intercept chain.proceed()
                }
                runCatching {
                    val args = chain.getArgs()
                    val ctx = resolveContext(chain.getThisObject()) ?: app
                    Bridge.createP2spTask(
                        ctx,
                        args[0] ?: return@runCatching 1,
                        args[1],
                        currentHostId.get() ?: -1L,
                        currentRequestedName.get(),
                        currentMediaMode.get(),
                        currentFreshDownload.get() == true,
                    )
                }.onFailure { Trace.log("createP2spTask body failed", it) }.getOrDefault(1)
            }
            Trace.log("hooked createP2spTask")
        }.onFailure { Trace.log("hook createP2spTask failed", it) }

        // 2) startTask
        runCatching {
            val m = mgrCls.getDeclaredMethod("startTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) {
                    val ret = chain.proceed()
                    Trace.log("startTask native tid=$tid ret=$ret")
                    return@intercept ret
                }
                Bridge.startTask(tid)
            }
            Trace.log("hooked startTask")
        }.onFailure { Trace.log("hook startTask failed", it) }

        // These threads bypass XLDownloadThread.startTask(State), so use their own caller context.
        for ((thread, method, param, protocol) in listOf(
            listOf("BTDownloadThread", "createBtTask", "BtTaskParam", "bt"),
            listOf("MagnetDownloadThread", "createBtMagnetTask", "MagnetTaskParam", "magnet"),
            listOf("EmuleDownloadThread", "createEmuleTask", "EmuleTaskParam", "ed2k"),
        )) runCatching {
            val klass = Class.forName("com.android.providers.downloads.xunlei.$thread", false, cl)
            val execute = klass.getDeclaredMethod("executeDownload", stateCls)
            api.hook(execute).intercept { chain ->
                val state = chain.getArg(0) ?: return@intercept chain.proceed()
                val caller = runCatching { state.javaClass.getField("mPackage").get(state) as? String }.getOrNull()
                val from = runCatching { state.javaClass.getField("mDownloadFrom").getInt(state) }.getOrDefault(-1)
                val host = runCatching { state.javaClass.getField("mId").getLong(state) }.getOrDefault(-1)
                currentHostId.set(host)
                currentThirdPartyCaller.set(isThirdPartyCaller(caller, currentApplication(), from))
                try { chain.proceed() } finally {
                    currentHostId.remove(); currentThirdPartyCaller.remove(); xlCurrentTid.remove()
                }
            }
            val paramClass = Class.forName("com.xunlei.downloadlib.parameter.$param", false, cl)
            val create = mgrCls.getDeclaredMethod(method, paramClass, taskIdCls)
            api.hook(create).intercept { chain ->
                if (currentThirdPartyCaller.get() != true || !Settings.load().enabled) return@intercept chain.proceed()
                val input = chain.getArg(0) ?: return@intercept chain.proceed()
                val output = chain.getArg(1) ?: return@intercept chain.proceed()
                runCatching { Bridge.createProtocolTask(currentApplication(), input, output, currentHostId.get() ?: -1, protocol) }
                    .onFailure { Trace.log("$method bridge failed", it) }.getOrElse { 1 } ?: chain.proceed()
            }
        }.onFailure { Trace.log("hook $method failed", it) }

        runCatching {
            val index = Class.forName("com.xunlei.downloadlib.parameter.BtIndexSet", false, cl)
            for (selected in listOf(true, false)) {
                val method = mgrCls.getDeclaredMethod(if (selected) "selectBtSubTask" else "deselectBtSubTask", longT, index)
                api.hook(method).intercept { chain ->
                    val tid = chain.getArg(0) as Long
                    if (!Bridge.hasTask(tid)) chain.proceed()
                    else Bridge.setBtSelection(tid, chain.getArg(1) ?: return@intercept 1, selected)
                }
            }
            val status = Class.forName("com.xunlei.downloadlib.parameter.BtTaskStatus", false, cl)
            api.hook(mgrCls.getDeclaredMethod("getBtSubTaskStatus", longT, status, intT, intT)).intercept { chain ->
                val tid = chain.getArg(0) as Long
                if (!Bridge.hasTask(tid)) chain.proceed()
                else Bridge.getBtFileStates(tid, chain.getArg(1) ?: return@intercept 1, chain.getArg(2) as Int, chain.getArg(3) as Int)
            }
            val detail = Class.forName("com.xunlei.downloadlib.parameter.BtSubTaskDetail", false, cl)
            api.hook(mgrCls.getDeclaredMethod("getBtSubTaskInfo", longT, intT, detail)).intercept { chain ->
                val tid = chain.getArg(0) as Long
                if (!Bridge.hasTask(tid)) chain.proceed()
                else Bridge.getBtFileInfo(tid, chain.getArg(1) as Int, chain.getArg(2) ?: return@intercept 1)
            }
        }.onFailure { Trace.log("BT file hooks failed", it) }

        // 3) stopTask / stopTaskWithReason / releaseTask
        runCatching {
            val m = mgrCls.getDeclaredMethod("stopTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) return@intercept chain.proceed()
                Bridge.stopTask(tid)
            }
            Trace.log("hooked stopTask")
        }.onFailure { Trace.log("hook stopTask failed", it) }

        runCatching {
            val m = mgrCls.getDeclaredMethod("stopTaskWithReason", longT, intT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) return@intercept chain.proceed()
                // 宿主取消/删除用 STATUS_CANCELED(490)；普通暂停不能按删除处理，否则丢续传数据
                if ((chain.getArg(1) as? Int) == 490) Bridge.markTaskDeleted(tid)
                Bridge.stopTask(tid)
            }
            Trace.log("hooked stopTaskWithReason")
        }.onFailure { Trace.log("hook stopTaskWithReason failed", it) }

        runCatching {
            val m = mgrCls.getDeclaredMethod("releaseTask", longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) return@intercept chain.proceed()
                Bridge.releaseTask(tid)
            }
            Trace.log("hooked releaseTask")
        }.onFailure { Trace.log("hook releaseTask failed", it) }

        // 4) getTaskInfo
        runCatching {
            val m = mgrCls.getDeclaredMethod("getTaskInfo", longT, intT, taskInfoCls).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                runCatching {
                    val args = chain.getArgs()
                    val tid = (args[0] as? Long) ?: 0L
                    if (!Bridge.hasTask(tid)) return@runCatching chain.proceed()
                    val info = args[2] ?: return@runCatching 1
                    Bridge.getTaskInfo(tid, info)
                }.onFailure { Trace.log("getTaskInfo body failed", it) }.getOrDefault(1)
            }
            Trace.log("hooked getTaskInfo")
        }.onFailure { Trace.log("hook getTaskInfo failed", it) }

        // 5) setSpeedLimit
        runCatching {
            val m = mgrCls.getDeclaredMethod("setSpeedLimit", longT, longT).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) return@intercept chain.proceed()
                Bridge.setSpeedLimit(tid, (chain.getArg(1) as? Long) ?: 0L)
            }
            Trace.log("hooked setSpeedLimit")
        }.onFailure { Trace.log("hook setSpeedLimit failed", it) }

        // 6) 线程选择 + 发起方记录
        runCatching {
            val infoCls = Class.forName(INFO_CLS, false, cl)
            val getThread = infoCls.getDeclaredMethod("getDownloadThread").apply { isAccessible = true }
            val markField = infoCls.getDeclaredField("mXlTaskOpenMark").apply { isAccessible = true }
            val contextField = infoCls.getDeclaredField("mContext").apply { isAccessible = true }
            val urlField = infoCls.getField("mUri")
            val mimeField = infoCls.getField("mMimeType")
            val packageField = infoCls.getField("mPackage")
            val fromField = infoCls.getField("mDownloadFrom")
            val getType = infoCls.getDeclaredMethod("getDownloadType", String::class.java)
            val httpType = getType.returnType.enumConstants.first { (it as Enum<*>).name == "HTTP" }
            api.hook(getType).intercept { chain ->
                if (nativeThreadInfo.get() === chain.getThisObject()) httpType else chain.proceed()
            }
            api.hook(getThread).intercept { chain ->
                val self = chain.getThisObject()
                if (!runCatching { Settings.load().enabled }.getOrDefault(true)) return@intercept chain.proceed()
                runCatching { markField.setInt(self, 1) }
                    .onFailure { Trace.log("force xl mark failed", it) }
                val uri = urlField.get(self) as? String ?: return@intercept chain.proceed()
                val ctx = contextField.get(self) as? android.content.Context
                val nativeOnly = uri.startsWith("sftp://", true) || mediaMode(uri, mimeField.get(self) as? String) != null
                if (!nativeOnly || ctx == null ||
                    !isThirdPartyCaller(packageField.get(self) as? String, ctx, fromField.getInt(self)) ||
                    !Aria2Native.ensureReady(ctx)) return@intercept chain.proceed()
                // Reuse the normal XL task lifecycle, not the host's HLS segment downloader
                // or its AOSP fallback for unrecognized schemes. The source URI is unchanged.
                nativeThreadInfo.set(self)
                try { chain.proceed() } finally { nativeThreadInfo.remove() }
            }
            Trace.log("hooked getDownloadThread")
            // runInternal separately rejects unknown schemes before the XL thread can start.
            val helper = Class.forName("com.android.providers.downloads.util.XLDownloadHelper", false, cl)
            val classify = helper.getDeclaredMethod("getDownloadType", String::class.java)
            val hostHttp = classify.returnType.enumConstants.first { (it as Enum<*>).name == "HTTP" }
            val http = Class.forName(THREAD_CLS, false, cl)
            val run = Class.forName(DOWNLOAD_THREAD_CLS, false, cl).getDeclaredMethod("runInternal")
            val infoField = run.declaringClass.getDeclaredField("mInfo").apply { isAccessible = true }
            val sftpThread = ThreadLocal<String>()
            api.hook(classify).intercept { chain ->
                val url = sftpThread.get()
                if (url != null && chain.getArg(0) == url) hostHttp else chain.proceed()
            }
            api.hook(run).intercept { chain ->
                val thread = chain.getThisObject()
                if (!http.isInstance(thread)) return@intercept chain.proceed()
                val info = infoField.get(thread)
                val url = urlField.get(info) as? String
                val ctx = contextField.get(info) as? android.content.Context
                if (url?.startsWith("sftp://", true) != true || ctx == null || !Settings.load().enabled ||
                    !isThirdPartyCaller(packageField.get(info) as? String, ctx, fromField.getInt(info)) ||
                    !Aria2Native.ensureReady(ctx)) return@intercept chain.proceed()
                sftpThread.set(url)
                try { chain.proceed() } finally { sftpThread.remove() }
            }
            Trace.log("hooked SFTP scheme validation")
        }.onFailure { Trace.log("hook getDownloadThread failed", it) }

        // 7) 下载头阶段：用引擎探测的长度回填 State
        runCatching {
            val threadCls = Class.forName(THREAD_CLS, false, cl)
            val m = threadCls.getDeclaredMethod("getDownloadHeader", longT, stateCls).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) {
                    chain.proceed()
                } else {
                    val state = chain.getArg(1)!!
                    runCatching {
                        Bridge.prepareState(tid, state)
                        val update = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
                            .getDeclaredMethod("updateDatabaseFromHeaders", stateCls).apply { isAccessible = true }
                        update.invoke(chain.getThisObject(), state)
                    }.onFailure { Trace.log("prepareState/update database failed", it) }
                    null
                }
            }
            Trace.log("hooked getDownloadHeader")
        }.onFailure { Trace.log("hook getDownloadHeader failed", it) }

        // Keep the provider title and output path in sync once an automatic name is resolved.
        runCatching {
            val thread = Class.forName(THREAD_CLS, false, cl)
            val report = thread.getDeclaredMethod("reportTaskAndProgress", stateCls, taskInfoCls)
            val destination = thread.getDeclaredField("mDownloadDestFile").apply { isAccessible = true }
            val base = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
            val context = base.getDeclaredField("mContext").apply { isAccessible = true }
            val info = base.getDeclaredField("mInfo").apply { isAccessible = true }
            val rowUri = info.type.getMethod("getAllDownloadsUri")
            val infoTitle = info.type.getField("mTitle")
            val stateTitle = stateCls.getField("mTitle")
            val path = stateCls.getField("mFilename")
            api.hook(report).intercept { chain ->
                val self = chain.getThisObject()
                val state = chain.getArg(0)
                val resolved = Bridge.resolvedAutomaticPath(xlCurrentTid.get() ?: -1L)
                if (state != null && resolved != null) runCatching {
                    val file = File(resolved)
                    if (path.get(state) != resolved || stateTitle.get(state) != file.name) {
                        val hostInfo = info.get(self)
                        val ctx = context.get(self) as android.content.Context
                        val uri = rowUri.invoke(hostInfo) as android.net.Uri
                        val values = android.content.ContentValues().apply {
                            put("_data", resolved)
                            put("title", file.name)
                            if (Names.isApkFile(file.name)) put("mimetype", Names.APK_MIME)
                        }
                        if (ctx.contentResolver.update(uri, values, null, null) > 0) {
                            path.set(state, resolved)
                            stateTitle.set(state, file.name)
                            infoTitle.set(hostInfo, file.name)
                            destination.set(self, file)
                        }
                    }
                }.onFailure { Trace.log("update resolved download name failed", it) }
                chain.proceed()
            }
        }.onFailure { Trace.log("resolved download name hook failed", it) }

        // 8) startTask(State)：记录宿主任务 id 与发起方
        runCatching {
            val threadCls = Class.forName(THREAD_CLS, false, cl)
            val m = threadCls.getDeclaredMethod("startTask", stateCls).apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val state = chain.getArg(0)
                val hostId = runCatching { state?.javaClass?.getField("mId")?.getLong(state) ?: -1L }.getOrDefault(-1L)
                val callerPkg = runCatching { state?.javaClass?.getField("mPackage")?.get(state) as? String }.getOrNull()
                val downloadFrom = runCatching { state?.javaClass?.getField("mDownloadFrom")?.getInt(state) ?: -1 }.getOrDefault(-1)
                val thirdParty = isThirdPartyCaller(callerPkg, currentApplication(), downloadFrom)
                currentHostId.set(hostId)
                currentCallerPkg.set(callerPkg)
                currentThirdPartyCaller.set(thirdParty)
                Trace.log("startTask(State) hostId=$hostId pkg=$callerPkg from=$downloadFrom engine=" + (if (thirdParty) "module" else "native"))
                val continuing = runCatching { state?.javaClass?.getField("mContinuingDownload")?.getBoolean(state) }
                    .getOrNull()
                currentFreshDownload.set(continuing == false)
                val requestedName = runCatching {
                    val info = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
                        .getDeclaredField("mInfo").apply { isAccessible = true }.get(chain.getThisObject())
                    val hint = info?.javaClass?.getField("mHint")?.get(info) as? String
                    val uri = hint?.let { android.net.Uri.parse(it) }
                    if (continuing == false && uri?.scheme == "file") uri.lastPathSegment else null
                }.getOrNull()
                if (!requestedName.isNullOrBlank()) currentRequestedName.set(requestedName) else currentRequestedName.remove()
                if (thirdParty && state != null) {
                    val url = state.javaClass.getField("mRequestUri").get(state) as? String
                    val mime = state.javaClass.getField("mMimeType").get(state) as? String
                    mediaMode(url.orEmpty(), mime)?.let(currentMediaMode::set)
                }
                try {
                    chain.proceed()
                } finally {
                    currentHostId.remove(); currentRequestedName.remove(); currentMediaMode.remove(); currentFreshDownload.remove()
                    currentThirdPartyCaller.remove(); currentCallerPkg.remove()
                }
            }
            Trace.log("hooked startTask(State)")
        }.onFailure { Trace.log("hook startTask(State) failed", it) }

        // 9) 原生引擎专属 setter：模块任务直接返回成功，避免 XL_TASK_NOT_EXIST 抛错
        val setters = listOf(
            "setFileName" to arrayOf(longT, String::class.java),
            "setTaskUidWithPid" to arrayOf(longT, intT, intT),
            "setDownloadTaskOrigin" to arrayOf(longT, String::class.java),
            "changeOriginRes" to arrayOf(longT, String::class.java),
            "setOriginUserAgent" to arrayOf(longT, String::class.java),
            "setTaskSocketMark" to arrayOf(longT, intT),
        )
        for ((name, sig) in setters) {
            runCatching {
                val m = mgrCls.getDeclaredMethod(name, *sig).apply { isAccessible = true }
                api.hook(m).intercept { chain ->
                    val tid = (chain.getArg(0) as? Long) ?: 0L
                    if (Bridge.hasTask(tid)) Bridge.LXL_SUCCESS else chain.proceed()
                }
                Trace.log("hooked $name")
            }.onFailure { Trace.log("hook $name failed", it) }
        }

        // 10) setHttpHeaderProperty → 引擎 header
        runCatching {
            val m = mgrCls.getDeclaredMethod("setHttpHeaderProperty", longT, String::class.java, String::class.java)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                val tid = (chain.getArg(0) as? Long) ?: 0L
                if (!Bridge.hasTask(tid)) return@intercept chain.proceed()
                Bridge.setHeader(tid, chain.getArg(1) as? String, chain.getArg(2) as? String)
                Bridge.LXL_SUCCESS
            }
            Trace.log("hooked setHttpHeaderProperty")
        }.onFailure { Trace.log("hook setHttpHeaderProperty failed", it) }

        // 11) 当前线程 tid 追踪（loopProgress 每轮都调，早于各检查点）
        runCatching {
            val threadCls = Class.forName(THREAD_CLS, false, cl)
            val m = threadCls.getDeclaredMethod("getTaskId").apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                xlCurrentTid.set(readMTaskId(chain.getThisObject()))
                chain.proceed()
            }
            Trace.log("hooked getTaskId")
        }.onFailure { Trace.log("hook getTaskId failed", it) }

        // 12) 原生停机检查：模块任务的语义与之不兼容，直接跳过
        fun hookCheck(name: String, params: Array<Class<*>>) {
            runCatching {
                val threadCls = Class.forName(THREAD_CLS, false, cl)
                val m = threadCls.getDeclaredMethod(name, *params).apply { isAccessible = true }
                api.hook(m).intercept { chain ->
                    if (isEngineCurrentTask() && (name != "checkTaskStatus" ||
                            !Bridge.isNativeFailure(xlCurrentTid.get() ?: -1L, chain.getArg(0)))) {
                        Trace.log("skip $name for engine task")
                        return@intercept null
                    }
                    chain.proceed()
                }
                Trace.log("hooked $name")
            }.onFailure { Trace.log("hook $name failed: $it") }
        }
        hookCheck("checkFileSize", arrayOf(longT))
        hookCheck("checkTaskStatus", arrayOf(taskInfoCls))
        hookCheck("checkSpace", arrayOf(stateCls, taskInfoCls))

        runCatching {
            val threadCls = Class.forName(DOWNLOAD_THREAD_CLS, false, cl)
            val m = threadCls.getDeclaredMethod("checkFileExists", File::class.java, stateCls)
                .apply { isAccessible = true }
            api.hook(m).intercept { chain ->
                if (isEngineCurrentTask()) {
                    Trace.log("skip checkFileExists for engine task")
                    return@intercept null
                }
                chain.proceed()
            }
            Trace.log("hooked checkFileExists")
        }.onFailure { Trace.log("hook checkFileExists failed", it) }

        Trace.log("xunlei -> module engine hooks installed")
    }

    // ------------------------------------------------------------------ 工具

    private fun resolveContext(managerInstance: Any?): Application? {
        if (managerInstance == null) return currentApplication()
        for (field in managerInstance.javaClass.declaredFields) {
            if (android.content.Context::class.java.isAssignableFrom(field.type)) {
                runCatching {
                    field.isAccessible = true
                    val value = field.get(managerInstance)
                    if (value is android.content.Context) return value.applicationContext as? Application
                }
            }
        }
        return currentApplication()
    }

    private fun currentApplication(): Application? = runCatching {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Application
    }.getOrNull()

    private fun mediaMode(url: String, mime: String?): String? {
        val path = android.net.Uri.parse(url).path.orEmpty().lowercase()
        val type = mime?.substringBefore(';')?.trim()?.lowercase()
        return when {
            path.endsWith(".mpd") || type == "application/dash+xml" -> "dash"
            path.endsWith(".m3u8") || type in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl",
                "audio/mpegurl", "audio/x-mpegurl") -> "hls"
            else -> null
        }
    }

    private fun isM3u8Caller(): Boolean = runCatching {
        Thread.currentThread().stackTrace.any { it.className.contains("m3u8") }
    }.getOrDefault(false)
}