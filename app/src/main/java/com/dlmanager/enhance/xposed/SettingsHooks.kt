package com.dlmanager.enhance.xposed

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.widget.EditText
import android.widget.Toast
import com.dlmanager.enhance.engine.Ed2kBootstrap
import com.dlmanager.enhance.engine.Options
import com.dlmanager.enhance.engine.RemoteLists
import com.dlmanager.enhance.engine.Settings
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页改造 + 信息流全关（UI 进程）——全部复用原生 UI，零自绘。
 *
 * 1. 「信息流设置」入口（key `pref_info_flow`）原位改名「模块设置」，跳转不变；
 * 2. 「信息流设置」二级页（InfoFlowSettingActivity → 设置片段，126.07=`J0.m` / 126.03.24=`I0.m`）
 *    的原生条目**原位改造**为模块配置（UI 结构零改动，100% 原生样式）；
 * 3. 「新建下载存储目录」（key `download_path`）点击 → 弹原生风格输入框，
 *    确认后写原生偏好 `download_path`（126.07 `T0/D.n()`、126.03.24 `S0/D.o()` 读取的 key）；
 * 4. 强制关闭信息流设置的所有功能（配置单例开关读 false/写丢弃），
 *    底栏与双页结构只在模块分页开启时启用。
 *
 * 混淆类/方法名全部经 {@link HostResolvers} 解析（两版锚点实测唯一命中），
 * 解析不到的 hook 直接跳过，不再因为某个版本类名不同而整个模块失效。
 */
object SettingsHooks {
    private const val KEY_INFO_FLOW = "pref_info_flow"
    private const val KEY_DOWNLOAD_PATH = "download_path"
    /** 「使用迅雷下载引擎」开关的 key（原厂文案 xunlei_switch）；它就是引擎开关 */
    private const val KEY_ENGINE_ITEM = "xunlei_usage_permission"
    /** 旧版残留的「下载引擎智能切换」（存在就隐藏，避免重复） */
    private const val KEY_DOUBLE_ENGINE = "double_engine_toggle"
    /** 原生「恢复默认存储目录」条目，「重新寻找混淆目标」挂在它下面 */
    private const val KEY_REVERT_DEFAULT = "revert_default"
    /** 模块追加的「重新寻找混淆目标」 */
    private const val KEY_RESOLVE = "pref_dlm_resolve_targets"
    /** 模块追加的「双页分离」开关（与引擎无关，常驻显示） */
    private const val KEY_SPLIT_PAGES = "pref_dlm_split_pages"

    private const val VALUE_ENGINE = "engine"
    private const val VALUE_THUNDER = "thunder"
    private const val ENGINE_TITLE = "Aria2 Next"
    private val ENGINE_ENTRIES = arrayOf("迅雷下载引擎", ENGINE_TITLE)
    private const val ARG_SETTINGS_PAGE = "dlm_settings_page"
    private val ENGINE_VALUES = arrayOf(VALUE_THUNDER, VALUE_ENGINE)


    private const val INFOFLOW_ACTIVITY =
        "com.android.providers.downloads.ui.activity.InfoFlowSettingActivity"
    private const val DOWNLOAD_SETTINGS_ACTIVITY =
        "com.android.providers.downloads.ui.activity.DownloadSettingActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        // 日志开关由 Trace 惰性读取（install 阶段宿主 Application 往往未就绪）
        Trace.log("MODULE BUILD=20261201-resolver SettingsHooks.install begin")
        runCatching { ChoiceRow.install(api, cl) }
            .onFailure { Trace.log("choice row hook FAIL", it) }
        runCatching { hookModuleTextRows(api, cl) }
            .onFailure { Trace.log("text row hook FAIL", it) }
        runCatching { hookModuleSwitchRows(api, cl) }
            .onFailure { Trace.log("switch row hook FAIL", it) }
        runCatching { hookSettingsScreen(api, cl) }
            .onFailure { Trace.log("settings screen hook FAIL: $it") }
        runCatching { hookModuleSettingsPage(api, cl) }
            .onFailure { Trace.log("module settings page hook FAIL: $it") }
        runCatching { traceSettingsFinish(api, cl) }
            .onFailure { Trace.log("settings finish trace hook FAIL", it) }
        runCatching { killInfoFlowFeatures(api, cl) }
            .onFailure { Trace.log("infoflow kill FAIL: $it") }
        runCatching { hookDownloadDirPersistence(api, cl) }
            .onFailure { Trace.log("download dir persistence hook FAIL", it) }
        Trace.log("SettingsHooks installed")
    }

    /**
     * 宿主会在列表初始化(O0/a.f / N0/b.h)和新建下载成功(T0/D.S)时把 download_path 强制写回默认，
     * 导致"自定义存储目录重启后复原"。配置了自定义目录时 no-op 掉这些覆写。
     */
    private fun hookDownloadDirPersistence(api: XposedInterface, cl: ClassLoader) {
        fun hasCustomDir(): Boolean = runCatching {
            Settings.load().downloadDir.trim().startsWith("/")
        }.getOrDefault(false)

        // 宿主覆写方法（列表初始化）：配置了自定义目录时直接吞掉
        HostResolvers.downloadPathResetMethod(cl)?.let { m ->
            api.hook(m).intercept { chain ->
                if (hasCustomDir()) {
                    Trace.log("block host download_path reset (${m.declaringClass.simpleName}.${m.name})")
                    null
                } else chain.proceed()
            }
            Trace.log("download_path reset hook installed (${m.declaringClass.name}.${m.name})")
        } ?: Trace.log("download_path reset method not resolved")

        // 宿主默认路径 setter（新建下载成功时调用）：同样拦，否则重启/新任务后自定义目录被冲掉
        HostResolvers.downloadPathDefaultSetter(cl)?.let { m ->
            api.hook(m).intercept { chain ->
                if (hasCustomDir()) {
                    Trace.log("block host download_path default setter (${m.declaringClass.simpleName}.${m.name})")
                    null
                } else chain.proceed()
            }
            Trace.log("download_path default setter hook installed (${m.declaringClass.name}.${m.name})")
        }
    }

    internal fun limitTextRow(row: android.view.View) {
        (row.findViewById<android.view.View>(android.R.id.title) as? android.widget.TextView)?.apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        (row.findViewById<android.view.View>(android.R.id.summary) as? android.widget.TextView)?.apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    private fun hookModuleTextRows(api: XposedInterface, cl: ClassLoader) {
        val bind = HostResolvers.preferenceClass(cl).getDeclaredMethod(
            "onBindViewHolder", HostResolvers.preferenceViewHolderClass(cl))
        api.hook(bind).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val pref = chain.getThisObject() ?: return@runCatching
                val key = pref.javaClass.getMethod("getKey").invoke(pref) as? String
                if (key?.startsWith("pref_dlm_") != true) return@runCatching
                val holder = chain.getArg(0) ?: return@runCatching
                val row = holder.javaClass.getField("itemView").get(holder) as? android.view.View
                    ?: return@runCatching
                limitTextRow(row)
            }.onFailure { Trace.log("text row bind failed", it) }
            result
        }
    }

    internal fun textPreview(option: String, value: String): String {
        if (value.isBlank()) return value
        if (option in listOf("bt-tracker", "bt-exclude-tracker", "ed2k-server")) {
            val count = value.split(',').count { it.isNotBlank() }
            return if (value == "*") "排除全部 Tracker" else "已设置 $count 个地址，点击查看或编辑"
        }
        return value.replace(Regex("[\\r\\n]+"), " ").let {
            if (it.length > 100) it.take(100) + "…" else it
        }
    }

    private fun hookModuleSwitchRows(api: XposedInterface, cl: ClassLoader) {
        val prefCls = Class.forName("androidx.preference.CheckBoxPreference", false, cl)
        val holderCls = HostResolvers.preferenceViewHolderClass(cl)
        val bind = prefCls.getDeclaredMethod("onBindViewHolder", holderCls).apply { isAccessible = true }
        api.hook(bind).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val pref = chain.getThisObject() ?: return@runCatching
                val key = pref.javaClass.getMethod("getKey").invoke(pref) as? String
                if (key == null || !key.startsWith("pref_dlm_")) return@runCatching
                val holder = chain.getArg(0) ?: return@runCatching
                val row = holder.javaClass.getField("itemView").get(holder) as? android.view.View ?: return@runCatching
                val toggle = row.findViewById<android.view.View>(android.R.id.checkbox) ?: return@runCatching
                row.setOnClickListener {
                    val now = android.os.SystemClock.uptimeMillis()
                    val x = toggle.width / 2f; val y = toggle.height / 2f
                    val down = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
                    val up = android.view.MotionEvent.obtain(now, now + 30, android.view.MotionEvent.ACTION_UP, x, y, 0)
                    try { toggle.onTouchEvent(down); toggle.onTouchEvent(up) } finally { down.recycle(); up.recycle() }
                }
            }.onFailure { Trace.log("switch row bind failed", it) }
            result
        }
    }

    // ------------------------------------------------------------------
    // 1. 原生设置页装配
    // ------------------------------------------------------------------
    private fun hookSettingsScreen(api: XposedInterface, cl: ClassLoader) {
        val jCls = HostResolvers.settingsFragment(cl) ?: run {
            Trace.log("settings screen: fragment not resolved")
            return
        }
        // 装配时机只能挂 onCreatePreferences：它是宿主唯一「载入并装配偏好」的入口。
        // 不能用「private 无参 void」兜底 —— 本版本 J0.j 里 z1() 属于模块设置页 J0.m，
        // 而 p1() 是「跳转到模块设置页」的点击方法；挂错会让每次点跳转都重跑一遍装配。
        val setup = HostResolvers.onCreatePreferences(jCls)
        if (setup != null) {
            api.hook(setup).intercept { chain ->
                val r = chain.proceed()
                runCatching { setupScreen(chain.getThisObject(), cl) }
                    .onFailure { Trace.log("settings screen setup FAIL: $it") }
                r
            }
            Trace.log("settings screen hook installed (${jCls.name}.${setup.name})")
        } else {
            Trace.log("settings screen: onCreatePreferences not resolved")
        }
        // 宿主在 onResume 里重写条目可见性（126.07 走 Q1、126.03.24 走 G1，两版 onResume 都不混淆）
        runCatching {
            val onResume = HostResolvers.lifecycle(jCls, "onResume") ?: return@runCatching
            api.hook(onResume).intercept { chain ->
                val result = chain.proceed()
                val frag = chain.getThisObject()
                refreshModuleEntry(frag, cl)
                result
            }
            Trace.log("module entry visibility hook installed (${jCls.simpleName}.onResume)")
        }.onFailure { Trace.log("visibility hook FAIL: $it") }
    }

    private fun setupScreen(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        val findPref = HostResolvers.findPreferenceMethod(cl) ?: run {
            Trace.log("setupScreen: findPreference not resolved")
            return
        }

        // ① 「信息流设置」入口 → 「模块设置」（无副标题；选迅雷引擎时隐藏）
        refreshModuleEntry(fragment, cl)

        // ② 原「使用迅雷下载引擎」开关 → 「下载引擎选择」下拉
        runCatching {
            val current = if (Settings.load().enabled) VALUE_ENGINE else VALUE_THUNDER
            bindNativeDropDown(
                fragment, cl, KEY_ENGINE_ITEM,
                "下载引擎选择",
                ENGINE_ENTRIES, ENGINE_VALUES, current,
                onPick = { picked ->
                    Settings.update { it.enabled = picked == VALUE_ENGINE }
                    refreshModuleEntry(fragment, cl)
                    Trace.log("engine picked: $picked")
                },
            )
            // 旧版「下载引擎智能切换」若存在则不显示，避免两个引擎项
            runCatching {
                findPref.invoke(fragment, KEY_DOUBLE_ENGINE)?.let { p2 ->
                    p2.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                        .invoke(p2, false)
                }
            }.onFailure { Trace.log("hide double_engine FAIL: $it") }
}.onFailure { android.util.Log.w("DLM-Settings", "engine selector FAIL", it) }

        // ③ 「新建下载存储目录」：弹对话框修改路径（用户要求）
        runCatching { hookDownloadPathEntry(fragment, cl, findPref) }
            .onFailure { Trace.log("download_path entry hook FAIL: $it") }

        // ③b 「重新寻找混淆目标」：紧跟在「恢复默认存储目录」下面
        runCatching { addResolveTargetsEntry(fragment, cl, findPref) }
            .onFailure { Trace.log("resolve targets entry FAIL: $it") }

        // ④ 以宿主当前 download_path 为准校正 provider 配置（否则 ABDM 落到系统 Download）。
        //    不能只在 cur.isBlank() 时同步：旧值 /Download/ 会一直残留，重置路径后也永不更新。
        runCatching {
            val p = findPref.invoke(fragment, KEY_DOWNLOAD_PATH)
            val sum = runCatching {
                p?.javaClass?.getMethod("getSummary")?.invoke(p)?.toString()
            }.getOrNull()
            val cur = Settings.load().downloadDir.trim()
            val normalized = sum?.takeIf { it.startsWith("/") }?.let { normalize(it) }
            if (normalized != null && normalized != normalize(cur)) {
                Settings.update { it.downloadDir = normalized }
                Trace.log("migrated download dir: $cur -> $normalized")
            }
        }.onFailure { Trace.log("migrate download dir FAIL", it) }
    }

    /**
     * 「重新寻找混淆目标」：挂在「恢复默认存储目录」下面（该条目缺失时退到「新建下载存储目录」下面）。
     * 点击后清空解析缓存、重建 DexKit bridge、逐个重跑解析器，并把结果直接显示出来，
     * 用于同版本宿主换设备后注入失败时的原地重试与定位。
     */
    private fun addResolveTargetsEntry(fragment: Any, cl: ClassLoader, findPref: Method) {
        runCatching {
            val anchor = runCatching { findPref.invoke(fragment, KEY_REVERT_DEFAULT) }.getOrNull()
                ?: runCatching { findPref.invoke(fragment, KEY_DOWNLOAD_PATH) }.getOrNull()
                ?: return@runCatching
            val parent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return@runCatching
            val prefCls = HostResolvers.preferenceClass(cl)

            val existing = runCatching { findPref.invoke(fragment, KEY_RESOLVE) }.getOrNull()
            val pref = if (existing != null && prefCls.isInstance(existing)) existing else {
                val ctx = anchor.javaClass.getMethod("getContext").invoke(anchor)
                val p = prefCls.getConstructor(Context::class.java).newInstance(ctx)
                p.javaClass.getMethod("setKey", String::class.java).invoke(p, KEY_RESOLVE)
                p.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(p, false)

                // 宿主按 order 二分插入：先把 anchor 之后的条目整体后移一位，再占住 anchor+1
                val anchorOrder = anchor.javaClass.getMethod("getOrder").invoke(anchor) as Int
                runCatching {
                    for (child in childrenOf(parent)) {
                        if (child == null || child === p) continue
                        val order = runCatching {
                            child.javaClass.getMethod("getOrder").invoke(child) as Int
                        }.getOrNull() ?: continue
                        if (order > anchorOrder) {
                            child.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType)
                                .invoke(child, order + 1)
                        }
                    }
                }.onFailure { Trace.log("resolve entry reorder FAIL: $it") }
                p.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(p, anchorOrder + 1)

                val add = HostResolvers.preferenceGroupAdd(parent.javaClass)
                    ?: return@runCatching Trace.log("addResolveTargetsEntry: add method not resolved")
                add.invoke(parent, p)
                p
            }

            pref.javaClass.getMethod("setTitle", CharSequence::class.java)
                .invoke(pref, "重新寻找混淆目标")
            pref.javaClass.getMethod("setSummary", CharSequence::class.java)
                .invoke(pref, "解析失败时手动重试，无需重启宿主")

            val listenerCls = HostResolvers.clickListenerClass(cl)
            val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
                when {
                    isClickCallback(method) -> {
                        runCatching { showResolveResult(fragment, cl) }
                            .onFailure { Trace.log("resolve targets run FAIL: $it") }
                        true
                    }
                    method.name == "equals" -> proxy === args?.getOrNull(0)
                    method.name == "hashCode" -> System.identityHashCode(proxy)
                    method.name == "toString" -> "DLMResolveListener"
                    else -> null
                }
            }
            pref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls).invoke(pref, listener)
            Trace.log("resolve targets entry installed")
        }.onFailure { Trace.log("addResolveTargetsEntry FAIL: $it") }
    }

    /** PreferenceGroup 的子条目列表（内部 List 字段，按类型取，不依赖混淆字段名） */
    private fun childrenOf(group: Any): List<*> = runCatching {
        var c: Class<*>? = group.javaClass
        while (c != null && c != Any::class.java) {
            val f = c.declaredFields.firstOrNull { List::class.java.isAssignableFrom(it.type) }
            if (f != null) {
                f.isAccessible = true
                return@runCatching (f.get(group) as? List<*>) ?: emptyList<Any>()
            }
            c = c.superclass
        }
        emptyList<Any>()
    }.getOrDefault(emptyList<Any>())

    /** 重跑全部解析器并弹窗展示结果；失败项红字，首次解析失败额外弹 Toast */
    private fun showResolveResult(fragment: Any, cl: ClassLoader) {
        val bridgeOk = HostResolvers.reset()
        val report = HostResolvers.resolveReport(cl)
        val failed = report.count { !it.ok }
        Trace.log("resolve targets: bridge=$bridgeOk failed=$failed/${report.size}")
        report.filter { !it.ok }.forEach { Trace.log("  resolve MISS: ${it.label} ${it.detail ?: ""}") }

        val text = SpannableString(buildString {
            append("DexKit：").append(if (bridgeOk) "已重建" else "不可用（签名兜底）")
            append("\n失败 ").append(failed).append(" / 共 ").append(report.size).append(" 项\n")
            for (r in report) {
                append('\n').append(if (r.ok) "✓ " else "✗ ").append(r.label)
                r.detail?.let { append("  ").append(it) }
            }
        })
        // 失败项整行标红（包含 ✓/✗ 与详情）
        val full = text.toString()
        var pos = 0
        for (r in report) {
            val line = (if (r.ok) "✓ " else "✗ ") + r.label + (r.detail?.let { "  $it" } ?: "")
            val start = full.indexOf(line, pos)
            if (start < 0) { pos += line.length; continue }
            if (!r.ok) {
                text.setSpan(ForegroundColorSpan(Color.RED), start, start + line.length,
                    SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            pos = start + line.length
        }

        val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity ?: return
        val builderCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
        val builder = builderCls.getConstructor(Context::class.java).newInstance(act)
        val listenerCls = Class.forName("android.content.DialogInterface\$OnClickListener", false, cl)
        builderCls.getMethod("setTitle", CharSequence::class.java)
            .invoke(builder, if (failed == 0) "混淆目标已全部找到" else "有 $failed 项未找到")
        builderCls.getMethod("setMessage", CharSequence::class.java).invoke(builder, text)
        builderCls.getMethod("setPositiveButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "知道了", null)
        builderCls.getMethod("show").invoke(builder)

        // 首次使用本模块查找混淆目标、且有解析失败时，额外弹 Toast 提醒
        val prefs = act.getSharedPreferences("dlm_resolve", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("checked", false)) {
            prefs.edit().putBoolean("checked", true).apply()
            if (failed > 0) {
                val msg = "有 $failed 项混淆目标解析失败，功能可能无法正常使用\n请检查宿主版本是否受支持"
                runCatching {
                    val toast = Class.forName("android.widget.Toast", false, cl)
                        .getMethod("makeText", Context::class.java, CharSequence::class.java, Int::class.javaPrimitiveType)
                    val duration = toast.invoke(null, act, msg, Toast.LENGTH_LONG) as android.widget.Toast
                    val bg = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xFFB3261E.toInt())
                        cornerRadius = 12 * act.resources.displayMetrics.density
                    }
                    val tv = android.widget.TextView(act).apply {
                        setText(msg); setTextColor(Color.WHITE)
                        textSize = 14f
                        setPadding(24, 16, 24, 16)
                        background = bg
                    }
                    duration.view = tv
                    duration.show()
                }.onFailure {
                    // 自定义 Toast view 失败时退回系统默认 Toast
                    runCatching { Toast.makeText(act, msg, Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    private fun hookDownloadPathEntry(fragment: Any, cl: ClassLoader, findPref: Method) {
        val pathPref = findPref.invoke(fragment, KEY_DOWNLOAD_PATH) ?: return
        val ctx = fragment.javaClass.getMethod("getContext").invoke(fragment) as? Context ?: return
        val listenerCls = HostResolvers.clickListenerClass(cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
            when {
                isClickCallback(method) -> {
                    runCatching {
                        val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                            ?: return@runCatching
                        val current = runCatching {
                            pathPref.javaClass.getMethod("getSummary").invoke(pathPref)?.toString()
                        }.getOrNull()?.takeIf { it.startsWith("/") }
                            ?: "/storage/emulated/0/Download/DLManager"
                        showPathEditDialog(act, cl, "新建下载存储目录", current) { path ->
                            saveDownloadPath(ctx, cl, path)
                            runCatching {
                                pathPref.javaClass.getMethod("setSummary", CharSequence::class.java)
                                    .invoke(pathPref, path)
                            }
                            Trace.log("download_path updated: $path")
                        }
                    }.onFailure { Trace.log("path dialog FAIL: $it") }
                    true
                }
                method.name == "equals" -> proxy === args?.getOrNull(0)
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "toString" -> "DLPathEntryListener"
                else -> null
            }
        }
        pathPref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls)
            .invoke(pathPref, listener)
    }

    /** 归一化到真实可写路径（/storage/sdcard0 等别名 → /storage/emulated/0） */
    private fun normalize(path: String): String = when {
        path == "/sdcard" -> "/storage/emulated/0"
        path.startsWith("/sdcard/") -> "/storage/emulated/0/" + path.removePrefix("/sdcard/")
        else -> path
            .replace("/storage/sdcard0/", "/storage/emulated/0/")
            .replace("/storage/self/primary/", "/storage/emulated/0/")
            .replace("/mnt/sdcard/", "/storage/emulated/0/")
    }

    /** 写原生偏好 `download_path`（`T0/D.n()` 读取的 key）——`D.g0` 写的是 `last_path`（不生效），不再调用 */
    fun saveDownloadPath(ctx: Context, cl: ClassLoader, path: String) {
        val normalized = normalize(path)
        runCatching {
            ctx.getSharedPreferences(ctx.packageName + "_preferences", Context.MODE_PRIVATE)
                .edit().putString(KEY_DOWNLOAD_PATH, normalized).apply()
        }
        // 同步到下载服务私有配置（通过 DownloadProvider 进程间接口）
        val applied = runCatching { Settings.update { it.downloadDir = normalized } }
            .onFailure { Trace.log("saveDownloadPath to abdm settings FAIL", it) }
            .getOrNull()
        Trace.log("download dir set: $normalized -> abdm=${applied?.downloadDir ?: "FAIL"}")
    }

    // ------------------------------------------------------------------
    // 2. 信息流设置二级页 → 模块配置（原生条目原位改造）
    // ------------------------------------------------------------------
    private fun hookModuleSettingsPage(api: XposedInterface, cl: ClassLoader) {
        val mCls = HostResolvers.moduleSettingsFragment(cl) ?: run {
            Trace.log("module settings page: fragment not resolved")
            return
        }
        // onCreatePreferences（126.07=T / 126.03.24=L，按签名找）
        val t = HostResolvers.onCreatePreferences(mCls)
        if (t != null) {
            api.hook(t).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val self = chain.getThisObject()
                    rebuildModuleSettings(self, cl)
                }
                    .onFailure { Trace.log("module settings rebuild FAIL: $it") }
                r
            }
            Trace.log("module settings page hook installed (${mCls.name}.${t.name})")
        } else {
            Trace.log("module settings page: onCreatePreferences not resolved")
        }

        // onStart 会把条目恢复为信息流状态（126.07 走 U0、126.03.24 走 J0；两版 onStart 都不混淆）：
        // 后置重新应用模块设置值
        runCatching {
            val onStart = HostResolvers.lifecycle(mCls, "onStart") ?: return@runCatching
            api.hook(onStart).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val self = chain.getThisObject()
                    rebuildModuleSettings(self, cl)
                }
                    .onFailure { Trace.log("onStart re-apply FAIL: $it") }
                r
            }
            Trace.log("onStart re-apply hook installed (${mCls.simpleName}.onStart)")
        }.onFailure { Trace.log("onStart hook FAIL: $it") }

        // 使用不同的宿主设置组件，避免 singleTop 复用二级页。
        runCatching {
            val infoCls = Class.forName(INFOFLOW_ACTIVITY, false, cl)
            val settingsCls = Class.forName(DOWNLOAD_SETTINGS_ACTIVITY, false, cl)
            val installFragment = infoCls.superclass.declaredMethods.single { method ->
                val params = method.parameterTypes
                params.size == 2 && params[0].isAssignableFrom(mCls) && params[1] == String::class.java &&
                    method.returnType == Void.TYPE
            }
            api.hook(installFragment).intercept { chain ->
                val activity = chain.getThisObject() as? Activity
                if (activity != null && settingsCls.isInstance(activity) && settingsPage(activity) != null) {
                    chain.proceed(arrayOf<Any?>(mCls.getDeclaredConstructor().newInstance(), null))
                } else {
                    chain.proceed()
                }
            }
        }.onFailure { Trace.log("settings subpage hook FAIL", it) }

        // 二级页标题 + 实验性功能页切换：onCreate（新实例）和 onNewIntent（singleTop 复用）都要处理
        runCatching {
            val actCls = Class.forName(INFOFLOW_ACTIVITY, false, cl)
            val onCreate = actCls.getDeclaredMethod("onCreate", Bundle::class.java)
            api.hook(onCreate).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val a = chain.getThisObject() as Activity
                    a.title = modulePageTitle(a)
                }
                r
            }
            Trace.log("InfoFlowSettingActivity onCreate hook installed")

            // onNewIntent → singleTop 复用时走这里（InfoFlowSettingActivity 自身没有 onNewIntent，在父类 activity/a 中）
            runCatching {
                val parentCls = Class.forName("com.android.providers.downloads.ui.activity.a", false, cl)
                val onNewIntent = parentCls.getDeclaredMethod("onNewIntent", android.content.Intent::class.java)
                api.hook(onNewIntent).intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val a = chain.getThisObject() as? Activity ?: return@runCatching
                        if (!actCls.isInstance(a)) return@runCatching
                        val newIntent = chain.getArg(0) as? android.content.Intent ?: return@runCatching
                        a.intent = newIntent
                        a.title = modulePageTitle(a)
                        Trace.log("settings page onNewIntent: title=${a.title}")
                        // singleTop 复用时 onCreatePreferences 不会再次调用，需要主动 rebuild
                        runCatching {
                            val fm = a.javaClass.getMethod("getSupportFragmentManager").invoke(a)
                            val fragments = fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*>
                            val target = fragments?.firstOrNull { it?.javaClass == mCls }
                            if (target != null) {
                                Trace.log("onNewIntent: found ${mCls.name} fragment, rebuilding")
                                rebuildModuleSettings(target, cl)
                            } else {
                                Trace.log("onNewIntent: ${mCls.name} fragment not found (fragments=${fragments?.size ?: 0})")
                            }
                        }
                    }
                    r
                }
                Trace.log("InfoFlowSettingActivity onNewIntent hook installed (parent activity/a)")
            }.onFailure { Trace.log("InfoFlowSettingActivity onNewIntent hook FAIL: $it") }
        }.onFailure { Trace.log("InfoFlowSettingActivity hook FAIL: $it") }
    }

    private fun traceSettingsFinish(api: XposedInterface, cl: ClassLoader) {
        val appCompat = Class.forName("miuix.appcompat.app.AppCompatActivity", false, cl)
        // realFinish can also be called directly by Miuix's floating-page switcher.
        for (name in listOf("finish", "realFinish")) {
            val method = appCompat.getDeclaredMethod(name)
            api.hook(method).intercept { chain ->
                val activity = chain.getThisObject() as? Activity
                if (activity != null) {
                    runCatching {
                        val page = if (activity.javaClass.name == INFOFLOW_ACTIVITY) "module" else settingsPage(activity)
                        if (page != null && Trace.isEnabled()) {
                            val calls = Throwable().stackTrace.take(30).joinToString("\n  ")
                            Trace.log("settings close page=$page method=$name\n  $calls")
                        }
                    }
                }
                chain.proceed()
            }
        }
    }

    /** 只遍历信息流页的原生开关。保留宿主引用和原始存储值，复用第一组开关的容器。 */
    private fun prepareModuleGroup(fragment: Any, cl: ClassLoader): Any? {
        val screen = fragment.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && it.returnType.name == "androidx.preference.PreferenceScreen"
        }?.invoke(fragment) ?: return null
        val groupClass = Class.forName("androidx.preference.PreferenceGroup", false, cl)
        val switchClass = Class.forName("androidx.preference.TwoStatePreference", false, cl)
        val prefClass = HostResolvers.preferenceClass(cl)
        val getKey = prefClass.getMethod("getKey")
        val setVisible = prefClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
        val setPersistent = prefClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType)
        val setChecked = switchClass.getMethod("setChecked", Boolean::class.javaPrimitiveType)
        var parent: Any? = null
        fun visit(group: Any) {
            for (pref in childrenOf(group).filterNotNull()) {
                if (groupClass.isInstance(pref)) {
                    visit(pref)
                    continue
                }
                if (!switchClass.isInstance(pref)) continue
                val key = getKey.invoke(pref) as? String
                if (key?.startsWith("pref_dlm_") == true) continue
                if (parent == null) parent = group
                runCatching {
                    setVisible.invoke(pref, false)
                    setPersistent.invoke(pref, false)
                    setChecked.invoke(pref, false)
                }.onFailure { Trace.log("disable infoflow switch $key FAIL", it) }
            }
        }
        visit(screen)
        return parent ?: screen
    }

    private fun rebuildModuleSettings(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        val findPref = HostResolvers.findPreferenceMethod(cl) ?: run {
            Trace.log("rebuildModuleSettings: findPreference not resolved")
            return
        }
        val activity = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity ?: return
        val page = settingsPage(activity)
        activity.title = modulePageTitle(activity)
        // 读不到配置时用默认值继续建界面，不让整页因为跨进程读失败而空白
        val v = runCatching { Settings.load() }
            .onFailure { Trace.log("rebuildModuleSettings: settings load FAIL: $it") }
            .getOrElse { Settings.Values() }

        val parent = prepareModuleGroup(fragment, cl) ?: return
        if (page == null) {
            addSettingsEntry(fragment, cl, findPref, parent, "general", "通用设置", 0)
            Options.Group.entries.forEachIndexed { index, group ->
                addSettingsEntry(fragment, cl, findPref, parent, group.name, group.title, index + 1)
            }
            return
        }
        if (page != "general") {
            Options.Group.entries.firstOrNull { it.name == page }?.let { group ->
                Options.ofGroup(group).filterNot { it.name == "debug-log" }
                    .forEach { addOption(fragment, cl, it, v, parent) }
            }
            return
        }

        val lineValues = Array(5) { (it + 1).toString() }
        bindNativeDropDown(
            fragment, cl, keyOf(Settings.KEY_MULTILINE_TITLES), "文件名显示行数",
            Array(lineValues.size) { "${lineValues[it]} 行" }, lineValues,
            v.multilineTaskTitleLines.toString(), container = parent,
        ) { picked ->
            Settings.update { it[Settings.KEY_MULTILINE_TITLES] = picked }
            TaskTitleHooks.updateLines(picked.toInt())
        }
        addCheckBox(
            fragment, cl, KEY_SPLIT_PAGES, "下载中与已下载分为两页",
            "关闭后合并为一页，并隐藏底部栏", v.splitPages, parent,
        ) { on ->
            runCatching {
                Settings.update { it.splitPages = on }
                SplitPageHooks.invalidateSplitCache()
                Class.forName("${ModuleRuntime.UI_PKG}.event.InfoFlowSettingEvent", false, cl)
                    .getMethod("postEvent").invoke(null)
            }.onFailure { Trace.log("split pages update FAIL: $it") }
        }
        addCheckBox(
            fragment, cl, "pref_dlm_block_update_reminder", "屏蔽自带更新提醒",
            "不再弹出下载管理自带的发现新版本提示", v.blockUpdateReminder, parent,
        ) { on ->
            runCatching { Settings.update { it.blockUpdateReminder = on } }
                .onFailure { Trace.log("block update reminder update FAIL: $it") }
        }
        addCheckBox(
            fragment, cl, keyOf("debug-log"), "调试日志",
            "写入下载目录下的 dlmanager_enhance.log", v.debugLog, parent,
        ) { on ->
            Trace.setEnabled(on)
            runCatching { Settings.set("debug-log", on.toString()) }
        }
    }

    private fun addSettingsEntry(fragment: Any, cl: ClassLoader, findPref: Method, parent: Any, page: String, title: String, order: Int) {
        val key = "pref_dlm_page_$page"
        if (findPref.invoke(fragment, key) != null) return
        val cls = HostResolvers.preferenceClass(cl)
        val ctx = parent.javaClass.getMethod("getContext").invoke(parent)
        val pref = cls.getConstructor(Context::class.java).newInstance(ctx)
        cls.getMethod("setKey", String::class.java).invoke(pref, key)
        cls.getMethod("setTitle", CharSequence::class.java).invoke(pref, title)
        cls.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(pref, order)
        cls.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(pref, false)
        val listenerClass = HostResolvers.clickListenerClass(cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerClass)) { proxy, method, args ->
            when {
                isClickCallback(method) -> {
                    runCatching { openSettingsPage(fragment, page) }
                        .onFailure { Trace.log("open settings page FAIL", it) }
                    true
                }
                method.name == "equals" -> proxy === args?.getOrNull(0)
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "toString" -> "DLMSettingsPageListener"
                else -> null
            }
        }
        cls.getMethod("setOnPreferenceClickListener", listenerClass).invoke(pref, listener)
        HostResolvers.preferenceGroupAdd(parent.javaClass)?.invoke(parent, pref)
    }

    private fun settingsPage(activity: Activity): String? {
        if (activity.javaClass.name != DOWNLOAD_SETTINGS_ACTIVITY) return null
        val page = activity.intent.getStringExtra(ARG_SETTINGS_PAGE)
        return page?.takeIf { it == "general" || Options.Group.entries.any { group -> group.name == it } }
    }

    private fun modulePageTitle(activity: Activity): String = when (val page = settingsPage(activity)) {
        "general" -> "通用设置"
        null -> if (activity.intent.getBooleanExtra("dl_exp_mode", false)) "实验性功能" else "模块设置"
        else -> Options.Group.entries.first { it.name == page }.title
    }

    private fun openSettingsPage(fragment: Any, page: String) {
        val activity = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity ?: return
        val intent = android.content.Intent().setClassName(activity.packageName, DOWNLOAD_SETTINGS_ACTIVITY)
            .putExtra(ARG_SETTINGS_PAGE, page)
        activity.startActivity(intent)
    }

    /** 按选项表生成单个条目（开关 / 数值 / 大小 / 文本自动分派） */
    private fun addOption(
        fragment: Any, cl: ClassLoader,
        option: Options.Option, v: Settings.Values, container: Any,
    ) {
        val current = v.get(option.name)
        when (option.type) {
            Options.Type.SWITCH -> addCheckBox(
                fragment, cl, keyOf(option.name), option.title, option.summary,
                current.toBooleanStrictOrNull() ?: (option.default == "true"), container,
            ) { on -> runCatching { Settings.set(option.name, on.toString()) } }

            Options.Type.NUMBER -> addLongItem(
                fragment, cl, keyOf(option.name), option.title, option.summary,
                (current.toLongOrNull() ?: option.default.toLongOrNull() ?: 0L)
                    .coerceIn(option.min, option.max),
                option.min, option.max, option.unit, container,
            ) { n -> runCatching { Settings.set(option.name, n.toString()) } }

            // SIZE：按 KiB 输入，存成 aria2 的 "512K" 写法
            Options.Type.SIZE -> addLongItem(
                fragment, cl, keyOf(option.name), option.title, option.summary,
                (Settings.parseSize(current) / 1024).coerceIn(option.min, option.max),
                option.min, option.max, option.unit, container,
            ) { n -> runCatching { Settings.set(option.name, "${n}K") } }

            Options.Type.TEXT -> {
                val choices = when (option.name) {
                    "bt-encryption" -> listOf("preferred" to "优先", "required" to "强制", "disabled" to "禁用")
                    "bt-transport" -> listOf("tcp" to "TCP", "utp" to "uTP", "both" to "两者")
                    "media-format" -> listOf("mp4" to "MP4", "mkv" to "MKV")
                    "media-video", "media-audio", "media-subtitles" ->
                        listOf("best" to "最佳", "none" to "不使用")
                    "file-allocation" -> listOf("none" to "不预分配", "prealloc" to "预分配")
                    else -> emptyList()
                }
                if (choices.isEmpty()) {
                    addTextItem(fragment, cl, keyOf(option.name), option.title, current, option.summary,
                        option.default, container) { Settings.set(option.name, it) }
                } else {
                    val customKey = when (option.name) {
                        "media-video", "media-audio", "media-subtitles" -> "${option.name}-custom"
                        else -> null
                    }
                    addChoiceItem(fragment, cl, option, current, container, choices, customKey, customKey?.let { v[it] }.orEmpty())
                }
            }
        }
    }

    private fun keyOf(optionName: String) = "pref_dlm_opt_" + optionName.replace('-', '_')

    /** 数值条目：在指定容器里创建或复用 preference，点击弹数字输入框 */
    private fun addLongItem(
        fragment: Any, cl: ClassLoader, key: String, title: String, summary: String,
        current: Long, min: Long, max: Long, unit: String,
        container: Any?, save: (Long) -> Unit,
    ) {
        runCatching {
            val find = HostResolvers.findPreferenceMethod(cl) ?: return
            val parent = container ?: return
            val prefClass = HostResolvers.preferenceClass(cl)
            val existing = runCatching { find.invoke(fragment, key) }.getOrNull()
            val pref = if (existing != null && prefClass.isInstance(existing)) existing else {
                prefClass.getConstructor(Context::class.java)
                    .newInstance(parent.javaClass.getMethod("getContext").invoke(parent)).also {
                        it.javaClass.getMethod("setKey", String::class.java).invoke(it, key)
                        it.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(it, false)
                        parent.javaClass.getMethod("b", prefClass).invoke(parent, it)
                    }
            }
            bindNumberItem(pref, fragment, cl, title, summary, current, min, max, unit, save)
        }.onFailure { Trace.log("add long preference failed: $key", it) }
    }

    private fun addChoiceItem(
        fragment: Any, cl: ClassLoader, option: Options.Option, current: String,
        container: Any?, choices: List<Pair<String, String>>, customKey: String?, custom: String,
    ) {
        val parent = container ?: return
        val find = HostResolvers.findPreferenceMethod(cl) ?: return
        val cls = Class.forName("miuix.preference.BasePreference", false, cl)
        val key = keyOf(option.name)
        val pref = find.invoke(fragment, key) ?: cls.getConstructor(Context::class.java)
            .newInstance(parent.javaClass.getMethod("getContext").invoke(parent)).also {
                cls.getMethod("setKey", String::class.java).invoke(it, key)
                cls.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(it, false)
                // Miuix's adapter otherwise attaches a touch foreground after Preference.onBindViewHolder.
                cls.getMethod("setTouchAnimationEnable", Boolean::class.javaPrimitiveType).invoke(it, false)
                cls.getMethod("setClickable", Boolean::class.javaPrimitiveType).invoke(it, false)
                val context = parent.javaClass.getMethod("getContext").invoke(parent) as Context
                val layout = context.resources.getIdentifier("miuix_preference_layout", "layout", context.packageName)
                check(layout != 0) { "Native preference layout missing" }
                cls.getMethod("setLayoutResource", Int::class.javaPrimitiveType).invoke(it, layout)
                cls.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType).invoke(it, 0)
                HostResolvers.preferenceGroupAdd(parent.javaClass)?.invoke(parent, it)
            }
        cls.getMethod("setTitle", CharSequence::class.java).invoke(pref, option.title)
        cls.getMethod("setSummary", CharSequence::class.java).invoke(pref, null)
        cls.getMethod("setSelectable", Boolean::class.javaPrimitiveType).invoke(pref, false)
        val activity = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity ?: return
        val context = parent.javaClass.getMethod("getContext").invoke(parent) as Context
        ChoiceRow.bind(pref, option, current, choices, customKey, custom, context, cl, activity)
    }

    /** 文本类条目（代理 / UA / Tracker 等）：点开输入框，允许清空 */
    private fun addTextItem(
        fragment: Any, cl: ClassLoader, key: String, title: String,
        current: String, summary: String, default: String,
        container: Any?, save: (String) -> Unit,
    ) {
        runCatching {
            val find = HostResolvers.findPreferenceMethod(cl) ?: return
            val parent = container ?: return
            val prefClass = HostResolvers.preferenceClass(cl)
            val existing = runCatching { find.invoke(fragment, key) }.getOrNull()
            val pref = if (existing != null && prefClass.isInstance(existing)) existing else {
                prefClass.getConstructor(Context::class.java)
                    .newInstance(parent.javaClass.getMethod("getContext").invoke(parent)).also {
                        it.javaClass.getMethod("setKey", String::class.java).invoke(it, key)
                        it.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(it, false)
                        parent.javaClass.getMethod("b", prefClass).invoke(parent, it)
                    }
            }
            runCatching { pref.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType).invoke(pref, 0) }
            pref.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(pref, title)
            val value = arrayOf(current)
            fun summary() {
                val shown = value[0].ifBlank {
                    // 默认值为空时不留「默认 ()」这种空壳文案
                    if (default.isBlank()) "未设置" else "默认（$default）"
                }
                pref.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(pref, "$shown\n$summary")
            }
            summary()

            val listenerCls = HostResolvers.clickListenerClass(cl)
            val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
                when {
                    isClickCallback(method) -> {
                        val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                        if (act != null) {
                            val saveValue: (String) -> Unit = { text ->
                                save(text)
                                value[0] = text
                                summary()
                            }
                            val importOption = listOf("bt-tracker", "bt-exclude-tracker", "ed2k-server",
                                Ed2kBootstrap.SERVERS, Ed2kBootstrap.NODES).firstOrNull { key == keyOf(it) }
                            if (importOption != null) {
                                showTextInput(act, cl, title, value[0], default, save = saveValue,
                                    action = "从 URL 导入" to {
                                        val sources = act.getSharedPreferences("dlm_list_sources", Context.MODE_PRIVATE)
                                        val source = sources.getString(importOption, null)
                                            ?: RemoteLists.recommendedUrl(importOption)
                                        var importedUrl = source
                                        showTextInput(act, cl, "从 URL 导入$title", source, "HTTP 或 HTTPS 列表地址",
                                            fetch = { url ->
                                                val result = when (importOption) {
                                                    "bt-tracker", "bt-exclude-tracker" -> TrackerList.fetch(url)
                                                    "ed2k-server" -> Ed2kBootstrap.fetchServers(url)
                                                    else -> Settings.fetchEd2kBootstrap(act, importOption, url)
                                                }
                                                importedUrl = url
                                                result
                                            },
                                            save = { result ->
                                                saveValue(result)
                                                sources.edit().putString(importOption, importedUrl).apply()
                                            })
                                    })
                            } else {
                                showTextInput(act, cl, title, value[0], default, save = saveValue)
                            }
                        }
                        true
                    }
                    method.name == "equals" -> proxy === args?.getOrNull(0)
                    method.name == "hashCode" -> System.identityHashCode(proxy)
                    method.name == "toString" -> "DLMTextListener"
                    else -> null
                }
            }
            pref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls).invoke(pref, listener)
        }.onFailure { Trace.log("add text preference failed: $key", it) }
    }

    internal fun showTextInput(
        act: Context, cl: ClassLoader, title: String, current: String, placeholder: String,
        onDismiss: (() -> Unit)? = null,
        action: Pair<String, () -> Unit>? = null,
        fetch: ((String) -> String)? = null,
        save: (String) -> Unit,
    ) {
        val input = EditText(act).apply {
            setText(current)
            setSelection(text.length)
            hint = placeholder
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(false); maxLines = 3
        }
        val pad = (24 * act.resources.displayMetrics.density).toInt()
        val wrapper = android.widget.FrameLayout(act).apply {
            setPadding(pad, pad / 3, pad, 0); addView(input)
        }
        val builderCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
        val builder = builderCls.getConstructor(Context::class.java).newInstance(act)
        builderCls.getMethod("setTitle", CharSequence::class.java).invoke(builder, title)
        builderCls.getMethod("setView", android.view.View::class.java).invoke(builder, wrapper)
        builderCls.getMethod("setNegativeButton", CharSequence::class.java, DialogInterface.OnClickListener::class.java)
            .invoke(builder, "取消", null)
        builderCls.getMethod("setPositiveButton", CharSequence::class.java, DialogInterface.OnClickListener::class.java)
            .invoke(builder, if (fetch == null) "确定" else "导入并替换", null)
        if (action != null) {
            builderCls.getMethod("setNeutralButton", CharSequence::class.java, DialogInterface.OnClickListener::class.java)
                .invoke(builder, action.first, DialogInterface.OnClickListener { _, _ -> action.second() })
        }
        val dialog = builderCls.getMethod("create").invoke(builder) as android.app.Dialog
        var pending: Job? = null
        dialog.setOnShowListener {
            val ok = dialog.javaClass.getMethod("getButton", Int::class.javaPrimitiveType)
                .invoke(dialog, -1) as android.widget.Button
            ok.setOnClickListener {
                val text = input.text?.toString()?.trim() ?: ""
                fun reportFailure(error: Throwable, fallback: String) {
                    input.error = if (error is IllegalArgumentException) error.message else fallback
                    // A source URL may contain credentials or a signed query string.
                    if (fetch == null) Trace.log("save text failed: $title", error)
                }
                fun commit(value: String) {
                    runCatching { save(value); dialog.dismiss() }
                        .onFailure { reportFailure(it, "保存失败") }
                }
                if (fetch == null) {
                    commit(text)
                } else {
                    ok.isEnabled = false
                    input.isEnabled = false
                    pending = CoroutineScope(Dispatchers.Main).launch {
                        try {
                            val value = withContext(Dispatchers.IO) { fetch(text) }
                            if (dialog.isShowing) commit(value)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            reportFailure(error, "获取列表失败，请检查网络和地址")
                        } finally {
                            ok.isEnabled = true
                            input.isEnabled = true
                        }
                    }
                }
            }
        }
        if (onDismiss != null || fetch != null) dialog.setOnDismissListener {
            pending?.cancel()
            onDismiss?.invoke()
        }
        dialog.show()
    }

    private fun bindNumberItem(
        pref: Any, fragment: Any, cl: ClassLoader, title: String, description: String,
        current: Long, min: Long, max: Long, unit: String,
        save: (Long) -> Unit,
    ) {
        runCatching { pref.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType).invoke(pref, 0) }
        runCatching { pref.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(pref, false) }
        pref.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(pref, title)
        val value = longArrayOf(current)
        fun summary() {
            val shown = if (unit.isBlank()) "${value[0]}" else "${value[0]} $unit"
            pref.javaClass.getMethod("setSummary", CharSequence::class.java)
                .invoke(pref, "$shown\n$description")
        }
        summary()
        val listenerCls = HostResolvers.clickListenerClass(cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
            when {
                isClickCallback(method) -> {
                    val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                    if (act != null) {
                        val input = EditText(act).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(value[0].toString()); selectAll() }
                        val container = android.widget.FrameLayout(act).apply {
                            val p = (24 * resources.displayMetrics.density).toInt()
                            setPadding(p, 0, p, 0); addView(input)
                        }
                        val builderClass = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
                        val builder = builderClass.getConstructor(Context::class.java).newInstance(act)
                        val clickClass = DialogInterface.OnClickListener::class.java
                        builderClass.getMethod("setTitle", CharSequence::class.java).invoke(builder, title)
                        builderClass.getMethod("setMessage", CharSequence::class.java).invoke(builder, "范围：$min～$max $unit")
                        builderClass.getMethod("setView", android.view.View::class.java).invoke(builder, container)
                        builderClass.getMethod("setNegativeButton", CharSequence::class.java, clickClass).invoke(builder, "取消", null)
                        builderClass.getMethod("setPositiveButton", CharSequence::class.java, clickClass).invoke(builder, "确定", null)
                        val dialog = builderClass.getMethod("create").invoke(builder) as android.app.Dialog
                        dialog.setOnShowListener {
                            val button = dialog.javaClass.getMethod("getButton", Int::class.javaPrimitiveType).invoke(dialog, -1) as android.widget.Button
                            button.setOnClickListener {
                                val n = input.text.toString().toLongOrNull()
                                if (n == null || n !in min..max) input.error = "请输入 $min～$max"
                                else runCatching { save(n); value[0] = n; summary(); dialog.dismiss() }
                                    .onFailure { input.error = "保存失败"; Trace.log("save number failed: $title", it) }
                            }
                        }
                        dialog.show()
                    }
                    true
                }
                method.name == "equals" -> proxy === args?.getOrNull(0)
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "toString" -> "DLMNumberListener"
                else -> null
            }
        }
        pref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls).invoke(pref, listener)
    }

    /** 追加型条目：原生 CheckBoxPreference */
    private fun addCheckBox(
        fragment: Any,
        cl: ClassLoader,
        key: String,
        title: String,
        summary: String,
        current: Boolean,
        parent: Any,
        onToggle: (Boolean) -> Unit,
    ) {
        runCatching {
            val findPref = HostResolvers.findPreferenceMethod(cl) ?: return@runCatching
            val cbCls = Class.forName("androidx.preference.CheckBoxPreference", false, cl)

            // 幂等：复用已有条目时，文案/状态/监听器全部重绑（只刷新文案会让点击失效）
            val exists = runCatching { findPref.invoke(fragment, key) }.getOrNull()
            if (exists != null && cbCls.isInstance(exists)) {
                refreshCheckBox(exists, cl, title, summary, current, onToggle)
                return@runCatching
            }

            val ctx = parent.javaClass.getMethod("getContext").invoke(parent)
            val cb = newPreferenceInstance(cbCls, ctx) ?: run {
                Trace.log("addCheckBox: no usable constructor for ${cbCls.name}")
                return@runCatching
            }
            cb.javaClass.getMethod("setKey", String::class.java).invoke(cb, key)
            cb.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(cb, false)
            refreshCheckBox(cb, cl, title, summary, current, onToggle)

            parent.javaClass.getMethod("b", HostResolvers.preferenceClass(cl))
                .invoke(parent, cb)
            Trace.log("addCheckBox ok [$key]")
        }.onFailure { Trace.log("addCheckBox FAIL [$key]: $it") }
    }

    /** 刷新 CheckBox 条目并重绑 change 监听器（rebuild 时复用同一对象） */
    private fun refreshCheckBox(
        cb: Any, cl: ClassLoader, title: String, summary: String,
        current: Boolean, onToggle: (Boolean) -> Unit,
    ) {
        runCatching {
            cb.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(cb, title)
            cb.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(cb, summary)
            runCatching {
                cb.javaClass.getMethod("setChecked", Boolean::class.javaPrimitiveType).invoke(cb, current)
            }
            val changeCls = HostResolvers.changeListenerClass(cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
        container: Any? = null,
                if (method.returnType == Boolean::class.javaPrimitiveType && args != null && args.size == 2) {
                    val b = args[1] as? Boolean ?: false
                    runCatching { onToggle(b) }
                        .onFailure { Trace.log("toggle $title FAIL: $it") }
                    true
                } else null
            }
            cb.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(cb, change)
        }.onFailure { Trace.log("refreshCheckBox FAIL [$title]: $it") }
    }

    /**
     * 使用宿主 DropDownPreference 替换已有条目，或在指定分组中新增。
     * entries/values/value 三个 setter 的名字随版本漂移（126.07 `p/q/r`，126.03.24 `q/r/s`），
     * 全部由 {@link HostResolvers.dropdownSetters} / {@link HostResolvers.dropdownValueSetter} 解析。
     */
    private fun bindNativeDropDown(
        fragment: Any,
        cl: ClassLoader,
        key: String,
        title: String,
        entries: Array<String>,
        values: Array<String>,
        currentValue: String,
        onPick: (String) -> Unit,
    ) {
        runCatching {
            val findPref = HostResolvers.findPreferenceMethod(cl) ?: return@runCatching
            val old = findPref.invoke(fragment, key)
            val dropdownCls = Class.forName("xunleix.preference.DropDownPreference", false, cl)
            val valueSetter = HostResolvers.dropdownValueSetter(dropdownCls)
            if (dropdownCls.isInstance(old)) {
                valueSetter?.invoke(old, currentValue)
                return@runCatching
            }
            val parent = container ?: old?.javaClass?.getMethod("getParent")?.invoke(old) ?: return@runCatching
            val ctx = parent.javaClass.getMethod("getContext").invoke(parent) as Context
            val widget = ctx.resources.getIdentifier("miuix_preference_widget_spinner", "layout", ctx.packageName)
            if (widget == 0) Trace.log("native dropdown [$key]: spinner widget layout not found (fallback widget)")
            val dd = dropdownCls.getConstructor(Context::class.java).newInstance(ctx)
            if (widget != 0) {
                dd.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType)
                    .invoke(dd, widget)
            }
            dd.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(dd, false)
            dd.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(dd, title)
            dd.javaClass.getMethod("setKey", String::class.java).invoke(dd, key)
            if (old != null) {
                val order = old.javaClass.getMethod("getOrder").invoke(old) as Int
                dd.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(dd, order)
            }
            val (entriesSetter, valuesSetter) = HostResolvers.dropdownSetters(dropdownCls)
            entriesSetter?.invoke(dd, entries as Any)
            valuesSetter?.invoke(dd, values as Any)
            valueSetter?.invoke(dd, currentValue)

            val changeCls = HostResolvers.changeListenerClass(cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
                if (method.returnType == Boolean::class.javaPrimitiveType) {
                    val picked = args?.getOrNull(1)?.toString()
                    if (picked != null && picked in values) {
                        onPick(picked)
                        true
                    } else false
                } else null
            }
            dd.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(dd, change)
            // 避免同 key 冲突；添加失败时恢复原条目。
            val add = HostResolvers.preferenceGroupAdd(parent.javaClass)
            if (add == null) {
                Trace.log("native dropdown [$key]: add method not resolved")
                return@runCatching
            }
            if (old == null) {
                add.invoke(parent, dd)
                Trace.log("native dropdown installed [$key]")
                return@runCatching
            }
            // removePreference / addPreference 同签名，必须逐个试并核对条目真的被移出
            val removers = HostResolvers.preferenceGroupRemovers(parent.javaClass)
            if (removers.isEmpty()) Trace.log("native dropdown [$key]: remove method not resolved")
            for (m in removers) {
                runCatching { m.invoke(parent, old) }
                if (childrenOf(parent).none { it === old }) break
            }
            if (childrenOf(parent).any { it === old }) {
                // 兜底：仍留在 group 里就隐藏，避免与下拉重复显示
                runCatching {
                    old.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType).invoke(old, false)
                    Trace.log("native dropdown [$key]: old switch hidden (remove failed)")
                }.onFailure { Trace.log("native dropdown [$key]: hide old switch FAIL", it) }
            }
            try {
                add.invoke(parent, dd)
            } catch (error: Throwable) {
                runCatching { add.invoke(parent, old) }
                throw error
            }
            Trace.log("native engine dropdown installed (entries=${entriesSetter?.name} values=${valuesSetter?.name} value=${valueSetter?.name})")
        }.onFailure { Trace.log("native dropdown failed [$key]", it) }
    }

    // ------------------------------------------------------------------
    // 原生风格路径编辑弹窗（miuix 单输入框对话框）
    // ------------------------------------------------------------------
    private fun showPathEditDialog(
        act: Activity,
        cl: ClassLoader,
        title: String,
        current: String,
        onConfirm: (String) -> Unit,
    ) {
        val input = EditText(act).apply {
            setText(current)
            setSelection(current.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            // 路径过长时自动换行（多行显示），不挤在一行
            setSingleLine(false)
            maxLines = 4
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            // 优化内边距：文字不贴边，与灰色边框保持舒适距离
            val d = act.resources.displayMetrics.density
            setPadding((20 * d).toInt(), (16 * d).toInt(), (20 * d).toInt(), (16 * d).toInt())
        }

        // 包装输入框：添加外层容器增加边距（避免灰色边框离输入框太近）
        val container = android.widget.FrameLayout(act).apply {
            val d = act.resources.displayMetrics.density
            setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
            addView(input)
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
        builderCls.getMethod("setView", Class.forName("android.view.View", false, cl))
            .invoke(builder, container)
        builderCls.getMethod("setPositiveButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "确定", ok)
        builderCls.getMethod("setNegativeButton", CharSequence::class.java, listenerCls)
            .invoke(builder, "取消", null)
        builderCls.getMethod("show").invoke(builder)
    }

    // ------------------------------------------------------------------
    // 4. 强制关闭信息流设置的所有功能
    // ------------------------------------------------------------------
    private fun killInfoFlowFeatures(api: XposedInterface, cl: ClassLoader) {
        val dCls = HostResolvers.prefs(cl) ?: run {
            Trace.log("infoflow kill: config singleton not resolved")
            return
        }
        // 启动时就从原页面解析，用户无需先进入模块设置。旧版已知的键保留作兜底。
        val detected = runCatching { HostResolvers.infoFlowSwitchKeys(dCls, cl) }
            .onFailure { Trace.log("infoflow switch lookup FAIL", it) }
            .getOrDefault(emptySet())
        val keys = detected + listOf(
            "info_flow_show", "key_rank_show", "info_flow_only_load_wifi_new", "Banner_show", "key_minigame_show",
        )
        val hooked = HashSet<Method>()
        for (key in keys) {
            val (getters, setters) = HostResolvers.infoFlowSwitches(dCls, key, cl)
            for (m in getters) {
                if (m in hooked) continue
                runCatching {
                    api.hook(m).intercept { false }
                    hooked.add(m)
                    Trace.log("infoflow getter forced false: ${dCls.name}.${m.name}()")
                }.onFailure { Trace.log("infoflow getter hook FAIL ${dCls.name}.${m.name}: $it") }
            }
            for (m in setters) {
                if (m in hooked) continue
                runCatching {
                    api.hook(m).intercept { null }
                    hooked.add(m)
                    Trace.log("infoflow setter blocked: ${dCls.name}.${m.name}(Z)")
                }.onFailure { Trace.log("infoflow setter hook FAIL ${dCls.name}.${m.name}: $it") }
            }
        }
        android.util.Log.i("DLM-DexKit", "infoflow detected=${detected.size} hooked=${hooked.size}")
        // 复用宿主同一个入口控制底栏、热榜页和横滑；关闭时三者一起关闭。
        runCatching {
            val i = HostResolvers.bottomBarGate(cl) ?: return@runCatching
            api.hook(i).intercept { SplitPageHooks.splitEnabled() }
            Trace.log("${i.declaringClass.name}.${i.name}() bound to split pages")
        }.onFailure { Trace.log("bottom bar gate hook FAIL: $it") }
    }

    /** 「模块设置」入口：改名、清掉副标题，常驻显示（与是否选用 AB 引擎无关） */
    private fun refreshModuleEntry(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        runCatching {
            val findPref = HostResolvers.findPreferenceMethod(cl) ?: return@runCatching
            val infoFlow = findPref.invoke(fragment, KEY_INFO_FLOW) ?: return
            infoFlow.javaClass.getMethod("setTitle", CharSequence::class.java)
                .invoke(infoFlow, "模块设置")
            // 不显示副标题
            runCatching {
                infoFlow.javaClass.getMethod("setSummary", CharSequence::class.java)
                    .invoke(infoFlow, null)
            }
            infoFlow.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                .invoke(infoFlow, true)
            Trace.log("module entry refreshed: visible=true")
        }.onFailure { android.util.Log.w("DLM-Settings", "refreshModuleEntry FAIL", it) }
    }

    /** 宿主里的 Preference 子类构造器可能缺 (Context)，逐个尝试 */
    private fun newPreferenceInstance(cls: Class<*>, ctx: Any?): Any? {
        val ordered = cls.constructors.sortedBy { it.parameterTypes.size }
        for (c in ordered) {
            if (c.parameterTypes.isEmpty()) continue
            val args = c.parameterTypes.mapIndexed { i, t ->
                when {
                    i == 0 -> ctx
                    t == android.util.AttributeSet::class.java -> null
                    t == Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }.toTypedArray()
            runCatching { return c.newInstance(*args) }
        }
        return null
    }

    /**
     * OnPreferenceClickListener 的回调方法名随版本漂移（126.07=`j(Preference)Z`、
     * 126.03.24=`i(Preference)Z`），所以按签名判定而不是方法名。
     */
    private fun isClickCallback(method: Method): Boolean =
        method.returnType == Boolean::class.javaPrimitiveType &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0].name == "androidx.preference.Preference"
}
