package com.dlmanager.enhance.xposed

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import com.dlmanager.enhance.abdm.AbdmSettings
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 设置页改造 + 信息流全关（UI 进程）——全部复用原生 UI，零自绘。
 *
 * 1. 「信息流设置」入口（key `pref_info_flow`）原位改名「模块设置」，跳转不变；
 * 2. 「信息流设置」二级页（InfoFlowSettingActivity → 设置片段，126.07=`J0.m` / 126.03.24=`I0.m`）
 *    的原生条目**原位改造**为模块配置（UI 结构零改动，100% 原生样式）；
 * 3. 「新建下载存储目录」（key `download_path`）点击 → 弹原生风格输入框，
 *    确认后写原生偏好 `download_path`（126.07 `T0/D.n()`、126.03.24 `S0/D.o()` 读取的 key）；
 * 4. 强制关闭信息流设置的所有功能（配置单例开关读 false/写丢弃），
 *    并强制 `D0/c.i()` = true —— 底栏与双页是页面框架，与信息流内容无关。
 *
 * 混淆类/方法名全部经 {@link HostResolvers} 解析（两版锚点实测唯一命中），
 * 解析不到的 hook 直接跳过，不再因为某个版本类名不同而整个模块失效。
 */
object SettingsHooks {
    private const val KEY_INFO_FLOW = "pref_info_flow"
    private const val KEY_DOWNLOAD_PATH = "download_path"
    private const val KEY_PREF_INFO_SHOW = "pref_info_flow_show"
    private const val KEY_PREF_INFO_WIFI = "pref_info_flow_only_wifi_load"
    private const val KEY_PREF_RANK = "pref_rank_show"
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

    private const val VALUE_ABDM = "abdm"
    private const val VALUE_THUNDER = "thunder"
    private val ENGINE_ENTRIES = arrayOf("迅雷下载引擎", "AB下载引擎")
    private val ENGINE_VALUES = arrayOf(VALUE_THUNDER, VALUE_ABDM)

    /** 模块设置里的原生分组标题 */
    private const val KEY_CAT_GENERAL = "pref_dlm_cat_general"
    private const val KEY_CAT_ABDM = "pref_dlm_cat_abdm"


    private const val INFOFLOW_ACTIVITY =
        "com.android.providers.downloads.ui.activity.InfoFlowSettingActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { Trace.setEnabled(AbdmSettings.load().debugLog) }
            .onFailure { Trace.log("trace init FAIL: $it") }
        Trace.log("MODULE BUILD=20261201-resolver SettingsHooks.install begin")
        runCatching { hookModuleSwitchRows(api, cl) }
            .onFailure { Trace.log("switch row hook FAIL", it) }
        runCatching { hookSettingsScreen(api, cl) }
            .onFailure { Trace.log("settings screen hook FAIL: $it") }
        runCatching { hookModuleSettingsPage(api, cl) }
            .onFailure { Trace.log("module settings page hook FAIL: $it") }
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
            AbdmSettings.load().downloadDir.trim().startsWith("/")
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

    private fun hookModuleSwitchRows(api: XposedInterface, cl: ClassLoader) {
        val prefCls = Class.forName("androidx.preference.CheckBoxPreference", false, cl)
        val holderCls = HostResolvers.preferenceViewHolderClass(cl)
        val bind = prefCls.getDeclaredMethod("onBindViewHolder", holderCls).apply { isAccessible = true }
        api.hook(bind).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val pref = chain.getThisObject() ?: return@runCatching
                val key = pref.javaClass.getMethod("getKey").invoke(pref) as? String
                if (key != "pref_abdm_dynamic_part" && key != "pref_abdm_debug_log") return@runCatching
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
        val setup = HostResolvers.settingsSetupMethod(jCls, cl)
        if (setup != null) {
            api.hook(setup).intercept { chain ->
                val r = chain.proceed()
                runCatching { setupScreen(chain.getThisObject(), cl) }
                    .onFailure { Trace.log("settings screen setup FAIL: $it") }
                r
            }
            Trace.log("settings screen hook installed (${jCls.name}.${setup.name})")
        } else {
            Trace.log("settings screen: setup method not resolved")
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

        // ② 原「下载引擎智能切换」开关 → 「下载引擎选择」下拉
        runCatching {
            val current = if (AbdmSettings.load().enabled) VALUE_ABDM else VALUE_THUNDER
            replaceWithNativeEngineDropDown(
                fragment, cl, KEY_ENGINE_ITEM,
                "下载引擎选择",
                ENGINE_ENTRIES, ENGINE_VALUES, current,
                onPick = { picked ->
                    AbdmSettings.update { it.enabled = picked == VALUE_ABDM }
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
            val cur = AbdmSettings.load().downloadDir.trim()
            val normalized = sum?.takeIf { it.startsWith("/") }?.let { normalize(it) }
            if (normalized != null && normalized != normalize(cur)) {
                AbdmSettings.update { it.downloadDir = normalized }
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

    /** 重跑全部解析器并弹窗展示结果 */
    private fun showResolveResult(fragment: Any, cl: ClassLoader) {
        val bridgeOk = HostResolvers.reset()
        val report = HostResolvers.resolveReport(cl)
        val failed = report.count { !it.ok }
        Trace.log("resolve targets: bridge=$bridgeOk failed=$failed/${report.size}")
        report.filter { !it.ok }.forEach { Trace.log("  resolve MISS: ${it.label} ${it.detail ?: ""}") }

        val text = buildString {
            append("DexKit：").append(if (bridgeOk) "已重建" else "不可用（签名兜底）")
            append("\n失败 ").append(failed).append(" / 共 ").append(report.size).append(" 项\n")
            for (r in report) {
                append('\n').append(if (r.ok) "✓ " else "✗ ").append(r.label)
                r.detail?.let { append("  ").append(it) }
            }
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
        val applied = runCatching { AbdmSettings.update { it.downloadDir = normalized } }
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
                runCatching { rebuildModuleSettings(chain.getThisObject(), cl) }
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
                runCatching { rebuildModuleSettings(chain.getThisObject(), cl) }
                    .onFailure { Trace.log("onStart re-apply FAIL: $it") }
                r
            }
            Trace.log("onStart re-apply hook installed (${mCls.simpleName}.onStart)")
        }.onFailure { Trace.log("onStart hook FAIL: $it") }

        // 二级页标题 + 实验性功能页切换：onCreate（新实例）和 onNewIntent（singleTop 复用）都要处理
        runCatching {
            val actCls = Class.forName(INFOFLOW_ACTIVITY, false, cl)

            val onCreate = actCls.getDeclaredMethod("onCreate", Bundle::class.java)
            api.hook(onCreate).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val a = chain.getThisObject() as Activity
                    val exp = runCatching {
                        a.intent?.getBooleanExtra("dl_exp_mode", false) ?: false
                    }.getOrDefault(false)
                    a.title = if (exp) "实验性功能" else "模块设置"
                    Trace.log("InfoFlowSettingActivity.onCreate: exp_mode=$exp, title=${a.title}")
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
                        val a = chain.getThisObject() as Activity
                        val newIntent = chain.getArg(0) as? android.content.Intent
                        if (newIntent != null) {
                            // 更新 activity.intent（singleTop 复用时 getIntent 返回旧的）
                            runCatching {
                                a.javaClass.getMethod("setIntent", android.content.Intent::class.java)
                                    .invoke(a, newIntent)
                            }
                        }
                        val exp = runCatching {
                            newIntent?.getBooleanExtra("dl_exp_mode", false) ?: false
                        }.getOrDefault(false)
                        a.title = if (exp) "实验性功能" else "模块设置"
                        Trace.log("InfoFlowSettingActivity.onNewIntent: exp_mode=$exp, title=${a.title}")
                        // singleTop 复用时 onCreatePreferences 不会再次调用，需要主动 rebuild 二级页内容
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

    private fun rebuildModuleSettings(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        val findPref = HostResolvers.findPreferenceMethod(cl) ?: run {
            Trace.log("rebuildModuleSettings: findPreference not resolved")
            return
        }

        // ---- 应用 ABDM 引擎设置：原位改造原生条目 + 追加模块条目 ----
        val act = runCatching {
            fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
        }.getOrNull() ?: return
        val v = AbdmSettings.load()

        // ① 原信息流总开关条目：引擎选择已移到主设置页，这里直接隐藏，避免重复
        runCatching {
            findPref.invoke(fragment, KEY_PREF_INFO_SHOW)?.let { p ->
                p.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                    .invoke(p, false)
            }
        }.onFailure { Trace.log("hide info_show FAIL: $it") }

        // 分组：通用 + AB 下载引擎（原生 PreferenceCategory，带标题）
        val general = getOrCreateCategory(fragment, cl, findPref, KEY_CAT_GENERAL, "通用", KEY_PREF_INFO_SHOW)
        val abdm = getOrCreateCategory(fragment, cl, findPref, KEY_CAT_ABDM, "AB 下载引擎设置", KEY_PREF_INFO_SHOW)

        // ② 双页分离开关（模块通用设置，与是否选用 AB 引擎无关，始终显示）
        addCheckBox(
            fragment, cl, KEY_SPLIT_PAGES, "下载中与已下载分为两页",
            "关闭后恢复宿主原生的单页列表",
            v.splitPages, container = general,
        ) { on ->
            AbdmSettings.update { it.splitPages = on }
            SplitPageHooks.invalidateSplitCache()
        }

        // ③ 下载线程数 / 最大并发下载数：隐藏宿主原位条目，改到 AB 分组内重建
        for (k in listOf(KEY_PREF_INFO_WIFI, KEY_PREF_RANK)) {
            runCatching {
                findPref.invoke(fragment, k)?.let { p ->
                    p.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType).invoke(p, false)
                }
            }
        }
        addNumberItem(fragment, cl, "pref_dlm_threads", "下载线程数", v.threads.toLong(), 1, 256, "线程", container = abdm) { n -> AbdmSettings.update { it.threads = n.toInt() } }
        addNumberItem(fragment, cl, "pref_dlm_concurrent", "最大并发下载数", v.maxConcurrent.toLong(), 0, Int.MAX_VALUE.toLong(), "个（0 为不限）", container = abdm) { n -> AbdmSettings.update { it.maxConcurrent = n.toInt() } }

        // ④ 动态分段 / 最小分段 / 限速 / 重试 / 调试日志（AB 分组）
        addCheckBox(
            fragment, cl, "pref_abdm_dynamic_part", "动态分段",
            "按剩余大小自动拆分 / 合并分段",
            v.dynamicPart, container = abdm,
        ) { on -> AbdmSettings.update { it.dynamicPart = on } }

        addNumberItem(fragment, cl, "pref_abdm_min_part", "最小分段大小", v.minPartKb.toLong(), 1, 2097152, "KiB", container = abdm) { n -> AbdmSettings.update { it.minPartKb = n.toInt() } }
        addNumberItem(fragment, cl, "pref_abdm_speed_limit", "全局限速", v.speedLimitMbps, 0, Long.MAX_VALUE / (1024L * 1024), "MiB/s（0 为不限）", container = abdm) { n -> AbdmSettings.update { it.speedLimitMbps = n } }
        addNumberItem(fragment, cl, "pref_abdm_retry", "失败重试次数", v.retry.toLong(), 0, 1024, "次", container = abdm) { n -> AbdmSettings.update { it.retry = n.toInt() } }

        addCheckBox(
            fragment, cl, "pref_abdm_debug_log", "调试日志",
            "写入新建下载存储目录下的 dlmanager_enhance.log",
            v.debugLog, container = abdm,
        ) { on ->
            Trace.setEnabled(on)
            AbdmSettings.update { it.debugLog = on }
        }

        // ⑤ 未选用 AB 引擎时隐藏整个 AB 分组（通用分组里的分离开关保留）
        runCatching {
            abdm?.let {
                it.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                    .invoke(it, v.enabled)
            }
        }.onFailure { Trace.log("AB category visibility FAIL: $it") }
    }

    /**
     * 取或建一个带标题的 PreferenceCategory（幂等：onStart 会多次 rebuild）。
     * 放在锚点所在 parent 下，order 紧跟锚点。
     */
    private fun getOrCreateCategory(
        fragment: Any, cl: ClassLoader, findPref: Method,
        key: String, title: String, anchorKey: String,
    ): Any? = runCatching {
        val anchor = findPref.invoke(fragment, anchorKey) ?: return@runCatching null
        val parent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return@runCatching null
        findPref.invoke(fragment, key)?.let { return@runCatching it }
        val catCls = Class.forName("androidx.preference.PreferenceCategory", false, cl)
        val ctx = anchor.javaClass.getMethod("getContext").invoke(anchor)
        val cat = newPreferenceInstance(catCls, ctx) ?: return@runCatching null
        cat.javaClass.getMethod("setKey", String::class.java).invoke(cat, key)
        cat.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(cat, title)
        cat.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(cat, false)
        val anchorOrder = anchor.javaClass.getMethod("getOrder").invoke(anchor) as Int
        cat.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(cat, anchorOrder + 1)
        val add = HostResolvers.preferenceGroupAdd(parent.javaClass) ?: return@runCatching null
        add.invoke(parent, cat)
        cat
}.onFailure { Trace.log("getOrCreateCategory FAIL [$key]: $it") }.getOrNull()

    private fun addNumberItem(fragment: Any, cl: ClassLoader, key: String, title: String, current: Long, min: Long, max: Long, unit: String, container: Any? = null, save: (Long) -> Unit) {
        runCatching {
            val find = HostResolvers.findPreferenceMethod(cl) ?: return
            val anchor = find.invoke(fragment, KEY_PREF_INFO_SHOW) ?: return
            val prefClass = HostResolvers.preferenceClass(cl)
            val hostParent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return
            val parent = container ?: hostParent
            val existing = find.invoke(fragment, key)
            val pref = existing ?: prefClass.getConstructor(Context::class.java).newInstance(anchor.javaClass.getMethod("getContext").invoke(anchor)).also {
                it.javaClass.getMethod("setKey", String::class.java).invoke(it, key)
                it.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(it, false)
                parent.javaClass.getMethod("b", prefClass).invoke(parent, it)
            }
            bindNumberItem(pref, fragment, cl, title, current, min, max, unit, save)
        }.onFailure { Trace.log("add number preference failed: $key", it) }
    }

    private fun bindNumberItem(pref: Any, fragment: Any, cl: ClassLoader, title: String, current: Long, min: Long, max: Long, unit: String, save: (Long) -> Unit) {
        runCatching { pref.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType).invoke(pref, 0) }
        runCatching { pref.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(pref, false) }
        pref.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(pref, title)
        val value = longArrayOf(current)
        fun summary() = pref.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(pref, "${value[0]} $unit")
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
        container: Any? = null,
        onToggle: (Boolean) -> Unit,
    ) {
        runCatching {
            val findPref = HostResolvers.findPreferenceMethod(cl) ?: return@runCatching
            val anchor = findPref.invoke(fragment, KEY_PREF_INFO_SHOW) ?: return@runCatching
            val hostParent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return@runCatching
            val parent = container ?: hostParent
            val cbCls = Class.forName("androidx.preference.CheckBoxPreference", false, cl)

            // 幂等：已追加过则只刷新文案与状态
            val exists = runCatching { findPref.invoke(fragment, key) }.getOrNull()
            if (exists != null && cbCls.isInstance(exists)) {
                exists.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(exists, title)
                exists.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(exists, summary)
                exists.javaClass.getMethod("setChecked", Boolean::class.javaPrimitiveType)
                    .invoke(exists, current)
                return@runCatching
            }

            val ctx = anchor.javaClass.getMethod("getContext").invoke(anchor)
            val cb = newPreferenceInstance(cbCls, ctx) ?: run {
                Trace.log("addCheckBox: no usable constructor for ${cbCls.name}")
                return@runCatching
            }
            cb.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(cb, title)
            cb.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(cb, summary)
            cb.javaClass.getMethod("setKey", String::class.java).invoke(cb, key)
            cb.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(cb, false)
            cb.javaClass.getMethod("setChecked", Boolean::class.javaPrimitiveType).invoke(cb, current)

            val changeCls = HostResolvers.changeListenerClass(cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
                if (method.returnType == Boolean::class.javaPrimitiveType && args != null && args.size == 2) {
                    val b = args[1] as? Boolean ?: false
                    runCatching { onToggle(b) }
                    true
                } else null
            }
            cb.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(cb, change)

            parent.javaClass.getMethod("b", HostResolvers.preferenceClass(cl))
                .invoke(parent, cb)
            Trace.log("addCheckBox ok [$key]")
        }.onFailure { Trace.log("addCheckBox FAIL [$key]: $it") }
    }

    // ---- 引擎选择：用宿主「数据网络下载限制」同款控件 xunleix.preference.DropDownPreference ----

    /**
     * 用原厂同款 `xunleix.preference.DropDownPreference` 替换指定条目。
     * entries/values/value 三个 setter 的名字随版本漂移（126.07 `p/q/r`，126.03.24 `q/r/s`），
     * 全部由 {@link HostResolvers.dropdownSetters} / {@link HostResolvers.dropdownValueSetter} 解析。
     */
    private fun replaceWithNativeEngineDropDown(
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
            val old = findPref.invoke(fragment, key) ?: return@runCatching
            val dropdownCls = Class.forName("xunleix.preference.DropDownPreference", false, cl)
            val valueSetter = HostResolvers.dropdownValueSetter(dropdownCls)
            if (dropdownCls.isInstance(old)) {
                valueSetter?.invoke(old, currentValue)
                return@runCatching
            }
            val parent = old.javaClass.getMethod("getParent").invoke(old) ?: return@runCatching
            val ctx = old.javaClass.getMethod("getContext").invoke(old) as Context
            val widget = ctx.resources.getIdentifier("miuix_preference_widget_spinner", "layout", ctx.packageName)
            if (widget == 0) Trace.log("native engine dropdown: spinner widget layout not found (fallback widget)")
            val dd = dropdownCls.getConstructor(Context::class.java).newInstance(ctx)
            if (widget != 0) {
                dd.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType)
                    .invoke(dd, widget)
            }
            dd.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(dd, false)
            dd.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(dd, title)
            dd.javaClass.getMethod("setKey", String::class.java).invoke(dd, key)
            val order = old.javaClass.getMethod("getOrder").invoke(old) as Int
            dd.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(dd, order)
            val (entriesSetter, valuesSetter) = HostResolvers.dropdownSetters(dropdownCls)
            entriesSetter?.invoke(dd, entries as Array<CharSequence>)
            valuesSetter?.invoke(dd, values as Array<CharSequence>)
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
                Trace.log("native engine dropdown: add method not resolved")
                return@runCatching
            }
            // removePreference / addPreference 同签名，必须逐个试并核对条目真的被移出
            val removers = HostResolvers.preferenceGroupRemovers(parent.javaClass)
            if (removers.isEmpty()) Trace.log("native engine dropdown: remove method not resolved")
            for (m in removers) {
                runCatching { m.invoke(parent, old) }
                if (childrenOf(parent).none { it === old }) break
            }
            if (childrenOf(parent).any { it === old }) {
                // 兜底：仍留在 group 里就隐藏，避免与下拉重复显示
                runCatching {
                    old.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType).invoke(old, false)
                    Trace.log("native engine dropdown: old switch hidden (remove failed)")
                }.onFailure { Trace.log("native engine dropdown: hide old switch FAIL", it) }
            }
            try {
                add.invoke(parent, dd)
            } catch (error: Throwable) {
                runCatching { add.invoke(parent, old) }
                throw error
            }
            Trace.log("native engine dropdown installed (entries=${entriesSetter?.name} values=${valuesSetter?.name} value=${valueSetter?.name})")
        }.onFailure { Trace.log("native engine dropdown failed", it) }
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
        val hooked = HashSet<Method>()
        for (key in listOf(
            "info_flow_show", "key_rank_show", "info_flow_only_load_wifi_new", "Banner_show",
        )) {
            val (getters, setters) = HostResolvers.infoFlowSwitches(dCls, key, cl)
            for (m in getters.filter { hooked.add(it) }) {
                runCatching {
                    api.hook(m).intercept { false }
                    Trace.log("infoflow getter forced false: ${dCls.name}.${m.name}()")
                }.onFailure { Trace.log("infoflow getter hook FAIL ${dCls.name}.${m.name}: $it") }
            }
            for (m in setters.filter { hooked.add(it) }) {
                runCatching {
                    api.hook(m).intercept { null }
                    Trace.log("infoflow setter blocked: ${dCls.name}.${m.name}(Z)")
                }.onFailure { Trace.log("infoflow setter hook FAIL ${dCls.name}.${m.name}: $it") }
            }
        }
        // 页面框架开关：底栏与双页结构强制常在（与信息流内容无关）
        runCatching {
            val i = HostResolvers.bottomBarGate(cl) ?: return@runCatching
            api.hook(i).intercept { true }
            Trace.log("${i.declaringClass.name}.i() forced true (bottom bar & two pages)")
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