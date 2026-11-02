package com.dlmanager.enhance.xposed

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 设置页改造 + 信息流全关（UI 进程）——全部复用原生 UI，零自绘。
 *
 * 1. 「信息流设置」入口（key `pref_info_flow`）原位改名「模块设置」，跳转不变；
 * 2. 「信息流设置」二级页（InfoFlowSettingActivity → Fragment `J0.m`）的三个原生
 *    CheckBoxPreference 条目**原位改造**为模块配置（UI 结构零改动，100% 原生样式）：
 *    - `pref_info_flow_show`           →「多线程下载」开关（勾选框即开关）；
 *    - `pref_info_flow_only_wifi_load` →「并行连接数」（隐藏勾选框，点击弹原生单选框）；
 *    - `pref_rank_show`                →「最小启用大小」（同上）。
 *    （RE：`J0.m.T(Bundle,String)` 装配、`R0()` 挂 `Preference$d` change 监听；
 *     `Preference$e.j(Preference)Z` 点击监听返回 true 可阻止 CheckBoxPreference 自身 toggle；
 *     `setWidgetLayoutResource(0)` 隐藏勾选框。）
 * 3. 「新建下载存储目录」（key `download_path`）点击 → 启动**原生 FilePicker**
 *    （`ui.activity.FilePicker`，exported，确定键回传 `INTENT_EXTRA_PATH`），
 *    确认后写原生偏好 `download_path`（`T0/D.n()` 读取的 key）；
 * 4. 强制关闭信息流设置的所有功能（T0/D 开关读 false/写丢弃），
 *    并强制 `D0/c.i()` = true —— 底栏与双页是页面框架，与信息流内容无关。
 */
object SettingsHooks {
    private const val KEY_INFO_FLOW = "pref_info_flow"
    private const val KEY_DOWNLOAD_PATH = "download_path"
    private const val KEY_PREF_INFO_SHOW = "pref_info_flow_show"
    private const val KEY_PREF_INFO_WIFI = "pref_info_flow_only_wifi_load"
    private const val KEY_PREF_RANK = "pref_rank_show"
    // 下载速度优化开关 key（pref_opt_*，动态创建的 SwitchPreference 用）
    private const val KEY_OPT_CONN_REUSE = "pref_opt_conn_reuse"
    private const val KEY_OPT_BIG_BUFFER = "pref_opt_big_buffer"
    private const val KEY_OPT_PROGRESS_THROTTLE = "pref_opt_progress_throttle"
    private const val KEY_OPT_RESUME_PARTS = "pref_opt_resume_parts"
    private const val KEY_OPT_DYNAMIC_THREADS = "pref_opt_dynamic_threads"

    private const val INFOFLOW_ACTIVITY =
        "com.android.providers.downloads.ui.activity.InfoFlowSettingActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookSettingsScreen(api, cl) }
            .onFailure { Trace.log("settings screen hook FAIL: $it") }
        runCatching { hookModuleSettingsPage(api, cl) }
            .onFailure { Trace.log("module settings page hook FAIL: $it") }
        runCatching { killInfoFlowFeatures(api, cl) }
            .onFailure { Trace.log("infoflow kill FAIL: $it") }
        Trace.log("SettingsHooks installed")
    }

    // ------------------------------------------------------------------
    // 1. 原生设置页装配（J0/j.z1）
    // ------------------------------------------------------------------
    private fun hookSettingsScreen(api: XposedInterface, cl: ClassLoader) {
        val jCls = Class.forName("J0.j", false, cl)
        val z1 = jCls.getDeclaredMethod("z1").apply { isAccessible = true }
        api.hook(z1).intercept { chain ->
            val r = chain.proceed()
            runCatching { setupScreen(chain.getThisObject(), cl) }
                .onFailure { Trace.log("settings screen setup FAIL: $it") }
            r
        }
        Trace.log("settings screen hook installed (J0/j.z1)")
    }

    private fun setupScreen(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        val findPref = findPrefMethod(cl)

        // ① 移除「模块设置」条目（仅保留 UI 修改，不显示多余入口）
        runCatching {
            val infoFlow = findPref.invoke(fragment, KEY_INFO_FLOW)
            if (infoFlow != null) {
                infoFlow.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                    .invoke(infoFlow, false)
                Trace.log("hidden module settings entry")
            }
        }.onFailure { Trace.log("hide module settings FAIL: $it") }

        // ② 「新建下载存储目录」：弹对话框修改路径（用户要求）
        runCatching { hookDownloadPathEntry(fragment, cl, findPref) }
            .onFailure { Trace.log("download_path entry hook FAIL: $it") }
    }

    private fun hookDownloadPathEntry(fragment: Any, cl: ClassLoader, findPref: Method) {
        val pathPref = findPref.invoke(fragment, KEY_DOWNLOAD_PATH) ?: return
        val ctx = fragment.javaClass.getMethod("getContext").invoke(fragment) as? Context ?: return
        val listenerCls = Class.forName("androidx.preference.Preference\$e", false, cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
            when (method.name) {
                "j" -> {
                    runCatching {
                        val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                            ?: return@runCatching
                        val current = runCatching {
                            pathPref.javaClass.getMethod("getSummary").invoke(pathPref)?.toString()
                        }.getOrNull()?.takeIf { it.startsWith("/") }
                            ?: "/storage/sdcard0/Download/DLManager"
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
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DLPathEntryListener"
                else -> null
            }
        }
        pathPref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls)
            .invoke(pathPref, listener)
    }

    /** 写原生偏好 `download_path`（`T0/D.n()` 读取的 key）——`D.g0` 写的是 `last_path`（不生效），不再调用 */
    fun saveDownloadPath(ctx: Context, cl: ClassLoader, path: String) {
        runCatching {
            ctx.getSharedPreferences(ctx.packageName + "_preferences", Context.MODE_PRIVATE)
                .edit().putString(KEY_DOWNLOAD_PATH, path).apply()
        }
    }

    // ------------------------------------------------------------------
    // 2. 信息流设置二级页 → 模块配置（原生条目原位改造）
    // ------------------------------------------------------------------
    private fun hookModuleSettingsPage(api: XposedInterface, cl: ClassLoader) {
        val mCls = Class.forName("J0.m", false, cl)
        // T(Bundle, String) = onCreatePreferences（RE：装配入口，内部 R0() 绑定三开关）
        val t = mCls.getDeclaredMethod("T", Bundle::class.java, String::class.java)
            .apply { isAccessible = true }
        api.hook(t).intercept { chain ->
            val r = chain.proceed()
            runCatching { rebuildModuleSettings(chain.getThisObject(), cl) }
                .onFailure { Trace.log("module settings rebuild FAIL: $it") }
            r
        }
        Trace.log("module settings page hook installed (J0/m.T)")

        // onStart → U0() 会把三开关恢复为信息流状态（S0()/T0/D.D()/E() 被我们恒 false
        // 后即清空显示）：后置重新应用模块设置值（RE：U0 是私有方法，置空监听避免写回）
        runCatching {
            val u0 = mCls.getDeclaredMethod("U0").apply { isAccessible = true }
            api.hook(u0).intercept { chain ->
                val r = chain.proceed()
                runCatching { rebuildModuleSettings(chain.getThisObject(), cl) }
                    .onFailure { Trace.log("U0 re-apply FAIL: $it") }
                r
            }
            Trace.log("U0 re-apply hook installed (J0/m.U0)")
        }.onFailure { Trace.log("U0 hook FAIL: $it") }

        // 二级页标题 + 实验性功能页切换：onCreate（新实例）和 onNewIntent（singleTop 复用）都要处理
        runCatching {
            val actCls = Class.forName(INFOFLOW_ACTIVITY, false, cl)

            // onCreate → 设置标题 + 如果 dl_exp_mode=true 则重建实验性功能页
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

            // onNewIntent → singleTop 复用时走这里：更新 intent + 重新 rebuild 二级页
            // 注意：InfoFlowSettingActivity 自身没有 onNewIntent，它在父类 activity/a 中
            runCatching {
                val parentCls = Class.forName("com.android.providers.downloads.ui.activity.a", false, cl)
                val onNewIntent = parentCls.getDeclaredMethod("onNewIntent", Intent::class.java)
                api.hook(onNewIntent).intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val a = chain.getThisObject() as Activity
                        val newIntent = chain.getArg(0) as? Intent
                        if (newIntent != null) {
                            // 更新 activity.intent（singleTop 复用时 getIntent 返回旧的）
                            runCatching {
                                val setIntent = a.javaClass.getMethod("setIntent", Intent::class.java)
                                setIntent.invoke(a, newIntent)
                            }
                        }
                        val exp = runCatching {
                            newIntent?.getBooleanExtra("dl_exp_mode", false) ?: false
                        }.getOrDefault(false)
                        a.title = if (exp) "实验性功能" else "模块设置"
                        Trace.log("InfoFlowSettingActivity.onNewIntent: exp_mode=$exp, title=${a.title}")
                        // singleTop 复用时 J0/m.T 不会再次调用，需要主动 rebuild 二级页内容
                        runCatching {
                            val fmCls = Class.forName("androidx.fragment.app.FragmentActivity", false, cl)
                            val fm = fmCls.getMethod("getSupportFragmentManager").invoke(a)
                            val fragments = fm.javaClass.getMethod("getFragments").invoke(fm) as? List<*>
                            val target = fragments?.firstOrNull { it?.javaClass?.name == "J0.m" }
                            if (target != null) {
                                Trace.log("onNewIntent: found J0.m fragment, rebuilding")
                                rebuildModuleSettings(target, cl)
                            } else {
                                Trace.log("onNewIntent: J0.m fragment not found (fragments=${fragments?.size ?: 0})")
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
        val findPref = findPrefMethod(cl)

        // 仅保留 UI 修改：设置页标题改为「模块设置」
        Trace.log("rebuildModuleSettings: UI only mode (download engine removed)")
        
        // 隐藏多线程下载相关的设置条目（引擎已移除）
        for (key in listOf(KEY_PREF_INFO_SHOW, KEY_PREF_INFO_WIFI, KEY_PREF_RANK)) {
            runCatching {
                val p = findPref.invoke(fragment, key) ?: return@runCatching
                p.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                    .invoke(p, false)
                Trace.log("hidden setting entry: $key")
            }
        }
    }

    /**
     * 在模块设置页追加 5 个下载速度优化开关（连接复用/大缓冲区/进度节流/分片断点续传/动态线程数），
     * 与原生 3 个条目同组（无灰色分隔），UI 为原生 Switch（开关）样式。
     */
    private fun addExtraOptItems(fragment: Any, cl: ClassLoader, findPref: Method) {
        // 多线程下载引擎已移除，无需额外设置项
        Trace.log("extra opt items: skipped (UI only mode)")
    }

    /** 实验性功能页面（已弃用，改为在模块设置页直接显示 5 个开关） */
    private fun buildExperimentalPage(
        fragment: Any,
        cl: ClassLoader,
        act: Activity,
        findPref: Method,
    ) {
        // 多线程下载引擎已移除，此方法不再使用
        Trace.log("buildExperimentalPage: skipped (UI only mode)")
    }

    /**
     * 把原 CheckBoxPreference **整体移除**，替换为 `miuix.preference.DropDownPreference`
     * （miuix 原厂单选控件，点击弹出的 DialogPopup 与原厂「数据网络下载限制」完全同款：
     * 标题 + 当前值 summary + 选项列表 + 取消按钮）。
     * 设置值变化时通过 OnPreferenceChangeListener 同步到 ModuleSettings（持久化给下载引擎用）。
     */
    private fun replaceWithDropDown(
        fragment: Any,
        cl: ClassLoader,
        act: Activity,
        key: String,
        title: String,
        entries: Array<String>,
        entryValues: Array<String>,
        currentValue: String,
        onPick: (String) -> Unit,
    ) {
        runCatching {
            val findPref = findPrefMethod(cl)
            val old = findPref.invoke(fragment, key) ?: return@runCatching
            // 幂等保护：如果已经是 DropDownPreference（上次 rebuild 已替换过），跳过重建，仅同步当前值
            val ddCls = Class.forName("miuix.preference.DropDownPreference", false, cl)
            if (ddCls.isInstance(old)) {
                runCatching {
                    ddCls.getMethod("r", String::class.java).invoke(old, currentValue)
                }
                return@runCatching
            }
            val parent = old.javaClass.getMethod("getParent").invoke(old) ?: return@runCatching

            // 1. 移除旧 CheckBoxPreference（PreferenceGroup.k(Preference)Z = removePreference）
            runCatching {
                val removeMethod = parent.javaClass.getMethod("k", Class.forName("androidx.preference.Preference", false, cl))
                removeMethod.invoke(parent, old)
            }.onFailure { Trace.log("remove old pref FAIL [$key]: $it") }

            // 2. 创建 miuix DropDownPreference（ddCls 已在上方定义）
            val ctx = old.javaClass.getMethod("getContext").invoke(old)
            val dd = ddCls.getConstructor(Context::class.java).newInstance(ctx)

            // 3. 设置标题/entries/entryValues/value（混淆方法名 p/q/r，RE 确认对应 setEntries/setEntryValues/setValue）
            dd.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(dd, title)
            ddCls.getMethod("p", Array<CharSequence>::class.java).invoke(dd, entries as Array<CharSequence>)
            ddCls.getMethod("q", Array<CharSequence>::class.java).invoke(dd, entryValues as Array<CharSequence>)
            ddCls.getMethod("r", String::class.java).invoke(dd, currentValue)
            // key 需与旧的保持一致（避免 findPreference 逻辑断裂），但 DropDownPreference 是持久化的，
            // 持久化 key 会写进原生 SharedPreferences——无妨，我们真正的值来源是 ModuleSettings，
            // 所以额外设 persistent=false 避免污染原生偏好（值同步走 listener）。
            runCatching {
                dd.javaClass.getMethod("setKey", String::class.java).invoke(dd, key)
            }
            runCatching {
                dd.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(dd, false)
            }

            // 4. 保持原顺序（order 值继承旧 Preference，避免跑到列表末尾）
            runCatching {
                val order = old.javaClass.getMethod("getOrder").invoke(old) as Int
                dd.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(dd, order)
            }

            // 5. 值变化 → 同步 ModuleSettings（DropDownPreference 内部选择后触发 onPreferenceChange）
            val changeCls = Class.forName("androidx.preference.Preference\$d", false, cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
                // 混淆后接口方法为 c(Preference, Object)Z；按参数签名匹配，其他方法返回类型默认值
                if (method.returnType == Boolean::class.javaPrimitiveType && args != null && args.size == 2) {
                    val newValue = args[1]?.toString()
                    if (newValue != null) {
                        runCatching { onPick(newValue) }
                        true
                    } else true
                } else if (method.returnType == Boolean::class.javaPrimitiveType) false
                else null
            }
            dd.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(dd, change)

            // 6. 加入 PreferenceGroup（PreferenceGroup.b(Preference)V = addPreference 的 void 封装）
            val addMethod = parent.javaClass.getMethod("b", Class.forName("androidx.preference.Preference", false, cl))
            addMethod.invoke(parent, dd)

            Trace.log("DropDownPreference replaced [$key] entries=${entries.size}")
        }.onFailure { Trace.log("replaceWithDropDown FAIL [$key]: $it") }
    }

    /** miuix 原生单选对话框（checked：当前值在列表中的下标，-1 表示不高亮） */
    private fun showChoiceDialog(
        act: Activity,
        cl: ClassLoader,
        title: String,
        options: Array<String>,
        checked: Int = -1,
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

    /** 原生风格路径编辑弹窗（miuix 单输入框对话框） */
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
        builderCls.getMethod(
            "setView",
            Class.forName("android.view.View", false, cl),
        ).invoke(builder, container)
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
        val dCls = Class.forName("T0.D", false, cl)
        for (name in listOf("F", "e", "E", "D")) {
            runCatching {
                val m = dCls.getDeclaredMethod(name).apply { isAccessible = true }
                api.hook(m).intercept { false }
                Trace.log("infoflow getter forced false: T0/D.$name()")
            }.onFailure { Trace.log("infoflow getter hook FAIL T0/D.$name: $it") }
        }
        for (name in listOf("V", "c0", "d0")) {
            runCatching {
                val m = dCls.getDeclaredMethod(name, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                api.hook(m).intercept { null }
                Trace.log("infoflow setter blocked: T0/D.$name(Z)")
            }.onFailure { Trace.log("infoflow setter hook FAIL T0/D.$name: $it") }
        }
        // 页面框架开关：底栏与双页结构强制常在（与信息流内容无关）
        runCatching {
            val cCls = Class.forName("D0.c", false, cl)
            val i = cCls.getDeclaredMethod("i").apply { isAccessible = true }
            api.hook(i).intercept { true }
            Trace.log("D0/c.i() forced true (bottom bar & two pages)")
        }.onFailure { Trace.log("D0/c.i() hook FAIL: $it") }
    }

    /** androidx.preference.h.o(CharSequence) = findPreference（RE 确认） */
    private fun findPrefMethod(cl: ClassLoader): Method =
        Class.forName("androidx.preference.h", false, cl)
            .getDeclaredMethod("o", CharSequence::class.java).apply { isAccessible = true }

    /**
     * 把原 CheckBoxPreference **原位改造**为模块开关（UI 零改动，100% 原生样式）。
     * 与「多线程下载」总开关同款：改标题/摘要，挂 OnPreferenceChange，setChecked 同步当前值。
     */
    private fun replaceWithCheckBox(
        fragment: Any,
        cl: ClassLoader,
        key: String,
        title: String,
        summary: String,
        currentValue: Boolean,
        onToggle: (Boolean) -> Unit,
    ) {
        runCatching {
            val findPref = findPrefMethod(cl)
            val p = findPref.invoke(fragment, key) ?: return@runCatching
            p.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(p, title)
            p.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(p, summary)
            val changeCls = Class.forName("androidx.preference.Preference\$d", false, cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
                if (method.returnType == Boolean::class.javaPrimitiveType && args?.size == 2) {
                    val v = args[1] as? Boolean ?: false
                    runCatching { onToggle(v) }
                    true
                } else null
            }
            p.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(p, change)
            p.javaClass.getMethod("setChecked", Boolean::class.javaPrimitiveType).invoke(p, currentValue)
            Trace.log("CheckBox replaced [$key] title=$title current=$currentValue")
        }.onFailure { Trace.log("replaceWithCheckBox FAIL [$key]: $it") }
    }
}