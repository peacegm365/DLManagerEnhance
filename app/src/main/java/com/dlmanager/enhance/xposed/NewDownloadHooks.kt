package com.dlmanager.enhance.xposed
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap

/**
 * 新建下载弹窗增强（UI 进程）——第三方拉起改为 **miuix 小确认框**（参照 AB 下载器），
 * 不再展示整页 `NewDownloadTaskActivity`；弹窗内可调保存路径、下载线程数，
 *   确认后走原生 `o(url)` 入队链路（`LA0/i`/`LA0/f` 等 → `MiuiDownloadManager.enqueue`），语义与原生一致。
 *
 * 反编译依据（`下载管理-com.android.providers.downloads.ui-126.07.02.806006_src`）：
 * - `NewDownloadTaskActivity.onCreate` 只读 `FromPkgName` extra，不做 URL 预填；
 *   第三方 URL 实际来自 `DownloadList.startNewTaskActivity()`（内部 `resultLauncher`
 *   启动本 Activity，putExtra `FromPkgName`+`from_browser`）或直接 ACTION_VIEW
 *   `BrowserDownloadActivity`（另一入口，不在本 hook 范围）。
 *   因此本 hook 判断"是否第三方拉起"= `intent.hasExtra("from_browser")` 或
 *   `intent.data != null`（带 URL 数据），这两种情况都不该展示整页输入框。
 * - `NewDownloadTaskActivity.o(String)`：把已校验 URL 投入 `CustomThreadPool.asyncWork`
 *   （`NewDownloadTaskActivity$c.run()` → `LT0/r.P()` 查重 → `LA0/i`/`LA0/f` 等 → enqueue）。
 *   这是唯一需要的入口，**不读 EditText**，最干净——我们只需把 URL 传进去即可。
 * - `T0/D.n()` 读 SharedPreferences key `download_path`（默认 `J0/j.u0`），
 *   `T0/D.g0(String)` 写的是 `last_path`（**不生效**，是历史遗留），
 *   真正写目录的正确做法是直接写 prefs（`SettingsHooks.saveDownloadPath` 已修正）。
 * - 线程数：`ModuleSettings.setTaskThreadCount(url, threads)`（key=`tt:<url>`），
 *   `MultiThreadHooks.planTakeOver` 读 `taskThreadCount(uri) ?: threadCount` 生效。
 */
object NewDownloadHooks {
    private const val ACTIVITY = "com.android.providers.downloads.ui.activity.NewDownloadTaskActivity"
    private const val BROWSER_ACTIVITY = "com.android.providers.downloads.ui.activity.BrowserDownloadActivity"
    private const val UI_PKG = ModuleRuntime.UI_PKG

    /** 每个弹窗实例的状态（URL 是弹窗生命周期内唯一，WeakHashMap 防泄漏） */
    private val shown = java.util.Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())

    /**
     * 第三方拉起新建下载 → **miuix 小确认框**（不展示整页 NewDownloadTaskActivity），
     * 确认后走原生 `o(url)` 后台入队，Activity 自动 finish。
     * 自己从下载管理 UI 打开时（无 URL data）保留原生整页 UI。
     */
    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookNewDownloadActivity(api, cl) }
            .onFailure { Trace.log("new download activity hook FAIL: $it") }
        runCatching { hookBrowserDownloadActivity(api, cl) }
            .onFailure { Trace.log("browser download activity hook FAIL: $it") }
        Trace.log("NewDownloadHooks installed (3rd-party → confirm dialog)")
    }

    private fun hookNewDownloadActivity(api: XposedInterface, cl: ClassLoader) {
        val cls = Class.forName(ACTIVITY, false, cl)
        val onCreate = cls.getDeclaredMethod("onCreate", Bundle::class.java).apply { isAccessible = true }
        api.hook(onCreate).intercept { chain ->
            val act = chain.getThisObject() as Activity
            val intent = act.intent
            val url = extractUrl(intent)
            val isThirdParty = url != null &&
                (intent.hasExtra("from_browser") || intent.data != null)
            if (!isThirdParty) {
                // 自己从下载管理 UI 打开，走原生整页
                chain.proceed()
                return@intercept null
            }
            // 第三方拉起：跳过原生 onCreate（不展示整页），直接弹小确认框后 finish
            Trace.log("3rd-party new download intercepted url=$url")
            act.runOnUiThread {
                runCatching {
                    showConfirmDialog(act, cl, url!!)
                    act.finish()
                }.onFailure {
                    Trace.log("3rd-party dialog FAIL: $it")
                    // 兜底：弹窗失败则走原生
                    runCatching { chain.proceed() }
                }
            }
            null
        }
        val submit = cls.getDeclaredMethod("l")
        api.hook(submit).intercept { chain ->
            val act = chain.getThisObject() as Activity
            val input = act.resources.getIdentifier("new_task_edit", "id", act.packageName)
            val url = act.findViewById<EditText>(input)?.text?.toString()?.trim().orEmpty()
            if (!url.startsWith("sftp://", true) || !com.dlmanager.enhance.engine.Settings.load().enabled) {
                return@intercept chain.proceed()
            }
            onConfirm(act, cl, url, fileNameFromUrl(url))
            null
        }
        Trace.log("new download activity hook installed (NewDownloadTaskActivity.onCreate)")
    }
    /**
     * 第三方应用拉起下载（ACTION_VIEW + URL）→ **只弹一个窗，不跳转到应用整页**。
     *
     * RE：`BrowserDownloadActivity` 是第三方拉起的真正入口（`onCreate` → `onNewIntent` 处理
     * `ACTION_VIEW` + `dataString`）。AB 下载器原理 = 独立透明窗，不显示应用界面。
     *
     * 方案：hook `onCreate` + `chain.proceed()`（让原生正常初始化，避免递归/卡死），
     * 然后**清空 contentView + 窗口全透明 + 去动画**（视觉上不"跳转"），再弹独立确认框。
     * `onNewIntent` 拦截 URL 不调原生 `n(url)`/`o(url)`（跳过原生弹窗），改走我们的弹窗。
     */
    private fun hookBrowserDownloadActivity(api: XposedInterface, cl: ClassLoader) {
        val cls = Class.forName(BROWSER_ACTIVITY, false, cl)
        // ① onCreate：原生正常初始化后，清空 contentView + 透明 + 去动画
        val onCreate = cls.getDeclaredMethod("onCreate", Bundle::class.java).apply { isAccessible = true }
        api.hook(onCreate).intercept { chain ->
            chain.proceed() // 让原生正常初始化（避免递归/卡死）
            val act = chain.getThisObject() as Activity
            runCatching {
                act.window?.setBackgroundDrawableResource(0x106000d) // 透明背景
                act.overridePendingTransition(0, 0) // 去启动动画
                // 清空原生 contentView（不显示 activity_download_hint 弹窗式 UI）
                act.findViewById<android.view.View>(android.R.id.content)?.let { content ->
                    (content as? android.view.ViewGroup)?.removeAllViews()
                }
                Trace.log("browser onCreate transparentized")
            }.onFailure { Trace.log("browser onCreate transparentize FAIL: $it") }
            null
        }
        // ② onNewIntent：拦截第三方 URL，弹独立确认框
        val onNewIntent = cls.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
        api.hook(onNewIntent).intercept { chain ->
            val act = chain.getThisObject() as Activity
            val intent = chain.getArgs()[0] as? Intent
            val action = intent?.action
            val url = intent?.dataString
            val isThirdPartyView = action == Intent.ACTION_VIEW && !url.isNullOrBlank()
            if (!isThirdPartyView) {
                chain.proceed()
                return@intercept null
            }
            synchronized(shown) {
                if (shown.containsKey(act)) {
                    Trace.log("browser onNewIntent re-entrant, skip url=$url")
                    return@intercept null
                }
                shown[act] = true
            }
            Trace.log("3rd-party browser download intercepted url=$url")
            // 不调原生 onNewIntent（跳过原生 n(url)/o(url)），改为弹独立确认框
            act.runOnUiThread {
                runCatching {
                    showConfirmDialog(act, cl, url!!)
                }.onFailure {
                    Trace.log("browser 3rd-party dialog FAIL: $it")
                    runCatching { chain.proceed() }
                }
            }
            null
        }
        Trace.log("browser download activity hook installed (BrowserDownloadActivity.onCreate + onNewIntent)")
    }

    /** 从第三方 intent 提取下载 URL（`intent.data` 优先，兜底读 `Intent.EXTRA_TEXT`） */
    private fun extractUrl(intent: Intent?): String? {
        if (intent == null) return null
        val data = intent.dataString
        if (!data.isNullOrBlank()) return data
        val text = runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull()
        return text?.takeIf { it.isNotBlank() }
    }

    // ------------------------------------------------------------------
    // miuix 小确认框：URL（只读展示）+ 保存路径行 + 线程数行 + 确认/取消
    // ------------------------------------------------------------------
private fun showConfirmDialog(act: Activity, cl: ClassLoader, url: String) {
        val builderCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
        val builder = builderCls.getConstructor(Context::class.java).newInstance(act)
        val content = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 24), dp(act, 8), dp(act, 24), dp(act, 16))
        }
        // URL 输入框（单行，点击可查看/修改）——miuix 原生 EditText + 下载管理卡片框背景
        val urlEdit = makeMiuixEditText(act, cl, url, "下载链接", singleLine = true)
        content.addView(urlEdit as android.view.View, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(act, 4) })
        // 文件名输入框（单行，点击可修改）——从 URL 推断默认文件名
        val defaultName = fileNameFromUrl(url)
        val nameEdit = makeMiuixEditText(act, cl, defaultName, "文件名", singleLine = true)
        content.addView(nameEdit as android.view.View, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(act, 12) })
        // 文件大小行（异步获取 URL 大小，显示如 "1.2 GB"）
        val sizeView = TextView(act).apply {
            text = "大小: 获取中..."
            textSize = 14f
            setTextColor(android.graphics.Color.parseColor("#8A000000"))
            setPadding(0, dp(act, 8), 0, 0)
        }
        content.addView(sizeView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        // 异步获取文件大小（HEAD 请求 Content-Length）
        fetchFileSize(url) { size, serverName ->
            act.runOnUiThread {
                runCatching {
                    sizeView.text = if (size > 0) "大小: ${formatFileSize(size)}" else "大小: 未知"
                    val editor = nameEdit as EditText
                    if (serverName != null && editor.text.toString() == defaultName) editor.setText(serverName)
                }
            }
        }
        val listenerCls = Class.forName("android.content.DialogInterface\$OnClickListener", false, cl)
        val ok = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { _, method, args ->
            if (method.name == "onClick") {
                runCatching { (args?.get(0) as? DialogInterface)?.dismiss() }
                val etCls = Class.forName("miuix.androidbasewidget.widget.EditText", false, cl)
                val finalUrl = runCatching {
                    val text = etCls.getMethod("getText").invoke(urlEdit)
                    text?.toString()?.trim()?.ifBlank { url } ?: url
                }.getOrDefault(url)
                // 读文件名输入框（用于 setAppointName，让下载中列表显示真实文件名而非「未知文件」/序号）
                val finalName = runCatching {
                    val text = etCls.getMethod("getText").invoke(nameEdit)
                    text?.toString()?.trim()?.ifBlank { fileNameFromUrl(finalUrl) }
                        ?: fileNameFromUrl(finalUrl)
                }.getOrDefault(fileNameFromUrl(finalUrl))
                runCatching { onConfirm(act, cl, finalUrl, finalName) }
            }
            null
        }
        val cancel = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { _, method, args ->
            if (method.name == "onClick") {
                runCatching { (args?.get(0) as? DialogInterface)?.dismiss() }
                runCatching { act.finish() }
            }
            null
        }
        builderCls.getMethod("setTitle", CharSequence::class.java).invoke(builder, "新建下载")
        builderCls.getMethod("setView", Class.forName("android.view.View", false, cl))
            .invoke(builder, content)
        builderCls.getMethod("setPositiveButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "新建下载", ok)
        builderCls.getMethod("setNegativeButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "取消", cancel)
        val dialog = builderCls.getMethod("show").invoke(builder)
        runCatching {
            val dialogObj = dialog as android.app.Dialog
            dialogObj.setOnDismissListener { synchronized(shown) { shown.remove(act) } }
        }
        Trace.log("confirm dialog shown url=$url")
    }
    /** miuix 原生 EditText（带框，单行）——对齐下载管理对话框输入框样式 */
    private fun makeMiuixEditText(act: Activity, cl: ClassLoader, text: String, hint: String, singleLine: Boolean): Any {
        val etCls = Class.forName("miuix.androidbasewidget.widget.EditText", false, cl)
        // 构造函数是 (Context, AttributeSet) 或 (Context, AttributeSet, int)，无 (Context) 单参
        val et = etCls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
            .newInstance(act, null)
        // 文本 + hint
        etCls.getMethod("setText", CharSequence::class.java).invoke(et, text)
        etCls.getMethod("setHint", CharSequence::class.java).invoke(et, hint)
        // 单行：maxLines=1 + ellipsize=START + inputType + 水平滚动（URL 太长单行截断可滚动查看）
        if (singleLine) {
            etCls.getMethod("setSingleLine", Boolean::class.javaPrimitiveType).invoke(et, true)
            etCls.getMethod("setMaxLines", Int::class.javaPrimitiveType).invoke(et, 1)
            runCatching {
                val truncateAtCls = Class.forName("android.text.TextUtils\$TruncateAt", false, cl)
                val start = truncateAtCls.getField("START").get(null)
                etCls.getMethod("setEllipsize", truncateAtCls).invoke(et, start)
            }
            runCatching {
                val inputTypeCls = Class.forName("android.text.InputType", false, cl)
                val typeTextUri = inputTypeCls.getField("TYPE_TEXT_VARIATION_URI").getInt(null)
                val typeClassText = inputTypeCls.getField("TYPE_CLASS_TEXT").getInt(null)
                etCls.getMethod("setInputType", Int::class.javaPrimitiveType).invoke(et, typeClassText or typeTextUri)
            }
            (et as android.view.View).isHorizontalScrollBarEnabled = true
        }
        // 样式：textSize 17sp、textColor on_surface、hint on_surface_octonary（对齐 dialog_browser_rename_layout）
        etCls.getMethod("setTextSize", Float::class.javaPrimitiveType).invoke(et, 17f)
        runCatching {
            val colorCls = Class.forName("android.graphics.Color", false, cl)
            val onSurface = colorCls.getMethod("parseColor", String::class.java).invoke(null, "#DE000000") as Int
            val onSurfaceOctonary = colorCls.getMethod("parseColor", String::class.java).invoke(null, "#4D000000") as Int
            etCls.getMethod("setTextColor", Int::class.javaPrimitiveType).invoke(et, onSurface)
            etCls.getMethod("setHintTextColor", Int::class.javaPrimitiveType).invoke(et, onSurfaceOctonary)
        }
        // 背景：GradientDrawable 自绘 16dp 圆角 + 1px 描边（对齐下载管理卡片框 card_drawable_bg）。
        // 不加载宿主 card_drawable_bg（其依赖 com.miui.support.drawable.CardDrawable，
        // ResourcesCompat 反射加载常失败导致背景为 null「框直接没了」）。
        runCatching {
            val drawableCls = Class.forName("android.graphics.drawable.Drawable", false, cl)
            val nightMode = (act.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            val bgColor = if (nightMode) 0x24FFFFFF else 0x0F000000 // 对齐 surface_container_list（暗 #24ffffff / 亮 #0f000000）
            val strokeColor = if (nightMode) 0x33FFFFFF else 0x1A000000
            val gd = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(act, 16).toFloat()
                setColor(bgColor)
                setStroke(dp(act, 1), strokeColor)
            }
            etCls.getMethod("setBackground", drawableCls).invoke(et, gd)
        }.onFailure { Trace.log("edittext bg FAIL: $it") }
        // padding（对齐 new_download_layout 的 16dp 内边距）
        etCls.getMethod("setPadding", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(et, dp(act, 16), dp(act, 12), dp(act, 16), dp(act, 12))
        // 可点击可编辑（点击可修改/查看）
        (et as android.view.View).isClickable = true
        (et as android.view.View).isFocusable = true
        (et as android.view.View).isFocusableInTouchMode = true
        return et
    }
    /** 从 URL 推断文件名（取 path 最后一段，去 query） */
    private fun fileNameFromUrl(url: String): String = runCatching {
        val fromHeader = com.dlmanager.enhance.engine.Names.fromUrl(url)
        val path = android.net.Uri.parse(url).path ?: url
        val name = path.substringAfterLast('/').substringBefore('?')
        fromHeader ?: name.ifBlank { "下载文件" }
    }.getOrDefault("下载文件")
    /** 异步获取文件大小（HTTP HEAD 请求 Content-Length），失败返回 -1 */
    private fun fetchFileSize(url: String, onResult: (Long, String?) -> Unit) {
        Thread {
            var size = -1L
            var serverName: String? = null
            runCatching {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.instanceFollowRedirects = true
                conn.connect()
                size = conn.contentLengthLong
                val header = conn.getHeaderField("Content-Disposition")
                val candidate = header?.let { com.dlmanager.enhance.engine.Names.fromContentDisposition(it) }
                serverName = candidate?.takeIf {
                    it == java.io.File(it).name && com.dlmanager.enhance.engine.Names.isValid(it)
                }
                conn.disconnect()
            }.onFailure { Trace.log("fetchFileSize FAIL: $it") }
            onResult(size, serverName)
        }.start()
    }
    /** 格式化文件大小（B/KB/MB/GB） */
    private fun formatFileSize(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> String.format("%.2f GB", bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> String.format("%.2f MB", bytes / 1_048_576.0)
        bytes >= 1024L -> String.format("%.2f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
    /**
     * 确认：**直接走 Provider 入队**（`MiuiDownloadManager.enqueue`）。
     *
     * 不调 `BrowserDownloadActivity.n(url)` —— RE 证实 n() 把 URL 投给
     * `BrowserDownloadActivity$b.run()`（后台线程），其中 `T0/r.P(ctx, url)` 只查
     * `content://…/downloads` 表 `uri=?`（**查的是重定向后的最终 URL**，与用户传入的
     * 原始 URL 不匹配）→ `NewTaskEvent.resultCode=0` → `onEventMainThread` 走
     * `cond_3`（toast「已存在」）+ `finish()`，**从不调 `m(url)` 入队**。
     * 这正是「点新建下载无下载任务」的根因。
     *
     * 直接照搬 `A0/a$a.run()` 的原生入队序列（唯一确定性入队路径）：
     * `MiuiDownloadManager$Request(Uri)` → `allowScanningByMediaScanner()` →
     * `setNotificationVisibility(1)` → `setExtra("download_from=1")` →
     * `setDestinationInExternalPublicDir(DIRECTORY_DOWNLOADS, "/")` → `enqueue()`。
     *
     * **不再兜底调 n(url)**：n() 的查重链会误判「已存在」弹原生窗口又消失，属于已知坏路径。
     */
    private fun onConfirm(act: Activity, cl: ClassLoader, url: String, name: String) {
        runCatching {
            directEnqueue(act, cl, url, name)
            Trace.log("direct enqueue ok url=$url name=$name")
            act.finish()
        }.onFailure {
            // 打印完整异常链（InvocationTargetException 的 cause 才是真因）
            val sb = StringBuilder()
            var t: Throwable? = it
            var depth = 0
            while (t != null && depth < 5) {
                sb.append(t.javaClass.name).append(": ").append(t.message).append(" | ")
                t = t.cause
                depth++
            }
            Trace.log("onConfirm FAIL: $sb")
        }
    }
    /** 直接入队（照搬 A0/a$a.run() 原生序列，纯反射调用 Provider SDK） */
    private fun directEnqueue(ctx: Context, cl: ClassLoader, url: String, name: String) {
        val uriCls = Class.forName("android.net.Uri", false, cl)
        val uri = uriCls.getMethod("parse", String::class.java).invoke(null, url)
        val reqCls = Class.forName("com.xiaomi.android.app.downloadmanager.MiuiDownloadManager\$Request", false, cl)
        val req = if (url.startsWith("sftp://", true)) {
            // Xiaomi's URI constructor rejects SFTP; its string constructor preserves it.
            reqCls.getDeclaredConstructor(String::class.java).apply { isAccessible = true }.newInstance(url)
        } else reqCls.getConstructor(uriCls).newInstance(uri)
        reqCls.getMethod("allowScanningByMediaScanner").invoke(req)
        reqCls.getMethod("setNotificationVisibility", Int::class.javaPrimitiveType).invoke(req, 1)
        // setExtra("download_from=1") —— 对齐 A0/h.b(1, callingPkg) 的 download_from=1 段
        reqCls.getMethod("setExtra", String::class.java).invoke(req, "download_from=1")
        // setAppointName(name) → ContentValues "appointname" 列：**Provider 校验拒绝**（trace 证实
        // SecurityException: Invalid columns in request: appointname），故不用。
        // setTitle(name) → "title" 列：通知栏标题用（DownloadNotifier.getDownloadTitle 读 mTitle），
        // 但下载中列表读的是 _data AS local_filename（落盘路径），title 不影响列表显示。
        runCatching { reqCls.getMethod("setTitle", CharSequence::class.java).invoke(req, name) }
            .onFailure { Trace.log("setTitle FAIL: $it") }
        // setDestinationInExternalPublicDir(DIRECTORY_DOWNLOADS, name) —— 文件名入队时就定死。
        // toContentValues 走 destination=4 + hint=name（**不含 "/"**），chooseFilename 直接把
        // hint 当文件名（hint 优先级最高且不含 "/" 时取原值），_data 从一开始就带正确文件名，
        // 列表下载中/下载后都显示真实文件名；通知栏读 title（已 setTitle）。
        // 之前不设 destination → destination=2 + hint 为空 → chooseFilename 从 URL 取（query 巨长）
        // → 下载中显示 URL；下载完成后 _data 写回才正常。
        runCatching {
            val envCls = Class.forName("android.os.Environment", false, cl)
            val dirDl = envCls.getField("DIRECTORY_DOWNLOADS").get(null) as String
            reqCls.getMethod(
                "setDestinationInExternalPublicDir",
                String::class.java, String::class.java
            ).invoke(req, dirDl, name)
        }.onFailure { Trace.log("setDestination FAIL: $it") }
        // MiuiDownloadManager 构造(Context)（q0/a.a(Context) 是单例包装，等价直接 new）
        val dmCls = Class.forName("com.xiaomi.android.app.downloadmanager.MiuiDownloadManager", false, cl)
        val dm = dmCls.getConstructor(Context::class.java).newInstance(ctx.applicationContext)
        dmCls.getMethod("enqueue", reqCls).invoke(dm, req)
    }

    // ------------------------------------------------------------------
    // miuix 原生对话框工具（路径编辑 / 单选）
    // ------------------------------------------------------------------
    private fun showPathDialog(
        act: Activity,
        cl: ClassLoader,
        title: String,
        current: String,
        onConfirm: (String) -> Unit,
    ) {
        val input = EditText(act).apply {
            setText(current)
            setSelection(current.length)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val builderCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
        val builder = builderCls.getConstructor(Context::class.java).newInstance(act)
        val listenerCls = Class.forName("android.content.DialogInterface\$OnClickListener", false, cl)
        val ok = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { _, method, args ->
            if (method.name == "onClick") {
                val v = input.text?.toString()?.trim() ?: ""
                if (v.startsWith("/")) runCatching { onConfirm(v) }
                runCatching { (args?.get(0) as? DialogInterface)?.dismiss() }
            }
            null
        }
        builderCls.getMethod("setTitle", CharSequence::class.java).invoke(builder, title)
        builderCls.getMethod("setView", Class.forName("android.view.View", false, cl)).invoke(builder, input)
        builderCls.getMethod("setPositiveButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "确定", ok)
        builderCls.getMethod("setNegativeButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "取消", null)
        builderCls.getMethod("show").invoke(builder)
    }

    private fun showChoiceDialog(
        act: Activity,
        cl: ClassLoader,
        title: String,
        options: Array<String>,
        checked: Int,
        onPick: (Int) -> Unit,
    ) {
        val builderCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
        val builder = builderCls.getConstructor(Context::class.java).newInstance(act)
        val listenerCls = Class.forName("android.content.DialogInterface\$OnClickListener", false, cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { _, method, args ->
            if (method.name == "onClick" && args != null) {
                val which = args[1] as Int
                runCatching { onPick(which) }
                runCatching { (args[0] as? DialogInterface)?.dismiss() }
            }
            null
        }
        builderCls.getMethod("setTitle", CharSequence::class.java).invoke(builder, title)
        builderCls.getMethod(
            "setSingleChoiceItems",
            Array<CharSequence>::class.java,
            Int::class.javaPrimitiveType,
            listenerCls,
        ).invoke(builder, options, checked, listener)
        builderCls.getMethod("setNegativeButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "取消", null)
        builderCls.getMethod("show").invoke(builder)
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------
    /** 原生「新建下载存储目录」（`T0/D.p().n()`，读 prefs `download_path`） */
    private fun currentDir(cl: ClassLoader): String {
        val native = runCatching {
            val dCls = Class.forName("T0.D", false, cl)
            val d = dCls.getMethod("p").invoke(null)
            if (d == null) null else dCls.getMethod("n").invoke(d) as? String
        }.getOrNull()
        return native?.trim()?.takeIf { it.isNotEmpty() } ?: "/storage/sdcard0/Download/DLManager"
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
}