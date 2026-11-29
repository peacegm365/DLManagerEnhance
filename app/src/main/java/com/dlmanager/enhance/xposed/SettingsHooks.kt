package com.dlmanager.enhance.xposed

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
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
    /** 「使用迅雷下载引擎」开关的 key（原厂文案 xunlei_switch）；它就是引擎开关 */
    private const val KEY_ENGINE_ITEM = "xunlei_usage_permission"
    /** 旧版残留的「下载引擎智能切换」（存在就隐藏，避免重复） */
    private const val KEY_DOUBLE_ENGINE = "double_engine_toggle"

    private const val VALUE_ABDM = "abdm"
    private const val VALUE_THUNDER = "thunder"
    private val ENGINE_ENTRIES = arrayOf("迅雷下载引擎", "AB下载引擎")
    private val ENGINE_VALUES = arrayOf(VALUE_THUNDER, VALUE_ABDM)
    // 下载速度优化开关 key（pref_opt_*，动态创建的 SwitchPreference 用）
    private const val KEY_OPT_CONN_REUSE = "pref_opt_conn_reuse"
    private const val KEY_OPT_BIG_BUFFER = "pref_opt_big_buffer"
    private const val KEY_OPT_PROGRESS_THROTTLE = "pref_opt_progress_throttle"
    private const val KEY_OPT_RESUME_PARTS = "pref_opt_resume_parts"
    private const val KEY_OPT_DYNAMIC_THREADS = "pref_opt_dynamic_threads"

    private const val INFOFLOW_ACTIVITY =
        "com.android.providers.downloads.ui.activity.InfoFlowSettingActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { Trace.setEnabled(AbdmSettings.load().debugLog) }
            .onFailure { Trace.log("trace init FAIL: $it") }
        Trace.log("MODULE BUILD=20261117-b31 SettingsHooks.install begin")
        runCatching { hookModuleSwitchRows(api, cl) }
            .onFailure { Trace.log("switch row hook FAIL", it) }
        runCatching { hookSettingsScreen(api, cl) }
            .onFailure { Trace.log("settings screen hook FAIL: $it") }
        runCatching { hookModuleSettingsPage(api, cl) }
            .onFailure { Trace.log("module settings page hook FAIL: $it") }
        runCatching { killInfoFlowFeatures(api, cl) }
            .onFailure { Trace.log("infoflow kill FAIL: $it") }
        Trace.log("SettingsHooks installed")
    }

    private fun hookModuleSwitchRows(api: XposedInterface, cl: ClassLoader) {
        val prefCls = Class.forName("androidx.preference.CheckBoxPreference", false, cl)
        val holderCls = Class.forName("androidx.preference.m", false, cl)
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
        // The host calls Q1 again from onResume and otherwise overwrites our visibility.
        val q1 = jCls.getDeclaredMethod("Q1").apply { isAccessible = true }
        api.hook(q1).intercept { chain ->
            val result = chain.proceed()
            refreshModuleEntry(chain.getThisObject(), cl)
            result
        }
        Trace.log("module entry visibility hook installed (J0/j.Q1)")
    }

    private fun setupScreen(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        val findPref = findPrefMethod(cl)

        // ① 「信息流设置」入口 → 「模块设置」（无副标题；选迅雷引擎时隐藏）
        refreshModuleEntry(fragment, cl)

        // ② 原「下载引擎智能切换」开关 → 「下载引擎选择」下拉
        runCatching {
            val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                ?: return@runCatching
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

        // ② 「新建下载存储目录」：弹对话框修改路径（用户要求）
        runCatching { hookDownloadPathEntry(fragment, cl, findPref) }
            .onFailure { Trace.log("download_path entry hook FAIL: $it") }

        // ③ 自动把已存在的下载路径同步给 provider 进程（否则 ABDM 会落到系统 Download）
        runCatching {
            val p = findPref.invoke(fragment, KEY_DOWNLOAD_PATH)
            val sum = runCatching {
                p?.javaClass?.getMethod("getSummary")?.invoke(p)?.toString()
            }.getOrNull()
            val cur = AbdmSettings.load().downloadDir
            if (cur.isBlank() && !sum.isNullOrBlank() && sum.startsWith("/")) {
                AbdmSettings.update { it.downloadDir = sum }
                Trace.log("migrated download dir -> $sum")
            }
        }.onFailure { Trace.log("migrate download dir FAIL", it) }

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
        // 归一化到真实可写路径（/storage/sdcard0 等别名 → /storage/emulated/0）
        val normalized = when {
            path == "/sdcard" -> "/storage/emulated/0"
            path.startsWith("/sdcard/") -> "/storage/emulated/0/" + path.removePrefix("/sdcard/")
            else -> path
                .replace("/storage/sdcard0/", "/storage/emulated/0/")
                .replace("/storage/self/primary/", "/storage/emulated/0/")
                .replace("/mnt/sdcard/", "/storage/emulated/0/")
        }
        runCatching {
            ctx.getSharedPreferences(ctx.packageName + "_preferences", Context.MODE_PRIVATE)
                .edit().putString(KEY_DOWNLOAD_PATH, normalized).apply()
        }
        // 同步到下载服务私有配置（通过 DownloadProvider 进程间接口）
        runCatching { AbdmSettings.update { it.downloadDir = normalized } }
            .onFailure { Trace.log("saveDownloadPath to abdm settings FAIL", it) }
        Trace.log("download dir set: $normalized")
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
        
        // ---- 应用 ABDM 引擎设置：原位改造 3 个原生条目 + 追加 4 个 ----
        val act = runCatching {
            fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
        }.getOrNull() ?: return
        val v = AbdmSettings.load()

        // ① 原信息流总开关条目：引擎选择已移到主设置页，这里直接隐藏，避免重复
        runCatching {
            findPrefMethod(cl).invoke(fragment, KEY_PREF_INFO_SHOW)?.let { p ->
                p.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                    .invoke(p, false)
            }
        }.onFailure { Trace.log("hide info_show FAIL: $it") }

        // ② 下载线程数（原位 → miuix DropDownPreference，与原厂单选弹窗同款）
        setupNumberItem(fragment, cl, KEY_PREF_INFO_WIFI, "下载线程数", v.threads.toLong(), 1, 256, "线程") { n -> AbdmSettings.update { it.threads = n.toInt() } }
        setupNumberItem(fragment, cl, KEY_PREF_RANK, "最大并发下载数", v.maxConcurrent.toLong(), 0, Int.MAX_VALUE.toLong(), "个（0 为不限）") { n -> AbdmSettings.update { it.maxConcurrent = n.toInt() } }

        // ④ 动态分段（追加）
        addCheckBox(
            fragment, cl, "pref_abdm_dynamic_part", "动态分段",
            "按剩余大小自动拆分 / 合并分段",
            v.dynamicPart,
        ) { on -> AbdmSettings.update { it.dynamicPart = on } }

        // ⑤ 最小分段大小
        addNumberItem(fragment, cl, "pref_abdm_min_part", "最小分段大小", v.minPartKb.toLong(), 1, 2097152, "KiB") { n -> AbdmSettings.update { it.minPartKb = n.toInt() } }
        addNumberItem(fragment, cl, "pref_abdm_speed_limit", "全局限速", v.speedLimitMbps, 0, Long.MAX_VALUE / (1024L * 1024), "MiB/s（0 为不限）") { n -> AbdmSettings.update { it.speedLimitMbps = n } }
        addNumberItem(fragment, cl, "pref_abdm_retry", "失败重试次数", v.retry.toLong(), 0, 1024, "次") { n -> AbdmSettings.update { it.retry = n.toInt() } }

        // ⑧ 调试日志开关（默认开）
        addCheckBox(
            fragment, cl, "pref_abdm_debug_log", "调试日志",
            "写入新建下载存储目录下的 dlmanager_enhance.log",
            v.debugLog,
        ) { on ->
            Trace.setEnabled(on)
            AbdmSettings.update { it.debugLog = on }
        }
    }

    private fun setupNumberItem(fragment: Any, cl: ClassLoader, key: String, title: String, current: Long, min: Long, max: Long, unit: String, save: (Long) -> Unit) {
        runCatching {
            val pref = findPrefMethod(cl).invoke(fragment, key) ?: return
            bindNumberItem(pref, fragment, cl, title, current, min, max, unit, save)
        }.onFailure { Trace.log("number preference failed: $key", it) }
    }

    private fun addNumberItem(fragment: Any, cl: ClassLoader, key: String, title: String, current: Long, min: Long, max: Long, unit: String, save: (Long) -> Unit) {
        runCatching {
            val find = findPrefMethod(cl)
            val anchor = find.invoke(fragment, KEY_PREF_INFO_SHOW) ?: return
            val prefClass = Class.forName("androidx.preference.Preference", false, cl)
            val parent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return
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
        val listenerCls = Class.forName("androidx.preference.Preference\$e", false, cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
            when (method.name) {
                "j" -> {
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
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DLMNumberListener"
                else -> null
            }
        }
        pref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls).invoke(pref, listener)
    }

    // ---- 追加型条目：原生 CheckBoxPreference / miuix DropDownPreference ----

    private fun addCheckBox(
        fragment: Any,
        cl: ClassLoader,
        key: String,
        title: String,
        summary: String,
        current: Boolean,
        onToggle: (Boolean) -> Unit,
    ) {
        runCatching {
            val findPref = findPrefMethod(cl)
            val anchor = findPref.invoke(fragment, KEY_PREF_INFO_SHOW) ?: return@runCatching
            val parent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return@runCatching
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

            val changeCls = Class.forName("androidx.preference.Preference\$d", false, cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
                if (method.returnType == Boolean::class.javaPrimitiveType && args != null && args.size == 2) {
                    val b = args[1] as? Boolean ?: false
                    runCatching { onToggle(b) }
                    true
                } else null
            }
            cb.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(cb, change)

            parent.javaClass.getMethod("b", Class.forName("androidx.preference.Preference", false, cl))
                .invoke(parent, cb)
            Trace.log("addCheckBox ok [$key]")
        }.onFailure { Trace.log("addCheckBox FAIL [$key]: $it") }
    }

    private fun addDropDown(
        fragment: Any,
        cl: ClassLoader,
        key: String,
        title: String,
        entries: Array<String>,
        entryValues: Array<String>,
        currentValue: String,
        onPick: (String) -> Unit,
    ) {
        runCatching {
            val findPref = findPrefMethod(cl)
            val anchor = findPref.invoke(fragment, KEY_PREF_INFO_SHOW) ?: return@runCatching
            val parent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return@runCatching
            val ddCls = Class.forName("miuix.preference.DropDownPreference", false, cl)

            // 幂等：已追加过则只同步当前值
            val exists = runCatching { findPref.invoke(fragment, key) }.getOrNull()
            if (exists != null && ddCls.isInstance(exists)) {
                runCatching { setDropDownValue(exists, ddCls, displayOf(entries, entryValues, currentValue)) }
                return@runCatching
            }

            val ctx = anchor.javaClass.getMethod("getContext").invoke(anchor)
            val dd = ddCls.getConstructor(Context::class.java).newInstance(ctx)

            // 关键：DropDownPreference 的 onBindViewHolder 会 findViewById(@id/spinner) 并直接使用，
            // 若没指定 widget 布局拿到 null 就会 NPE → 必须显式给它原厂 spinner widget 布局
            runCatching {
                if (ctx is Context) {
                    val id = ctx.resources.getIdentifier(
                        "miuix_preference_widget_spinner", "layout", ctx.packageName
                    )
                    Trace.log("spinner widget layout id=$id")
                    if (id != 0) {
                        dd.javaClass.getMethod(
                            "setWidgetLayoutResource", Int::class.javaPrimitiveType
                        ).invoke(dd, id)
                    }
                }
            }.onFailure { Trace.log("setWidgetLayoutResource FAIL", it) }

            dd.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(dd, title)
            ddCls.getMethod("p", Array<CharSequence>::class.java).invoke(dd, entries as Array<CharSequence>)
            setDropDownValue(dd, ddCls, displayOf(entries, entryValues, currentValue))
            runCatching { dd.javaClass.getMethod("setKey", String::class.java).invoke(dd, key) }
            runCatching {
                dd.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(dd, false)
            }

            val changeCls = Class.forName("androidx.preference.Preference\$d", false, cl)
            val change = Proxy.newProxyInstance(cl, arrayOf(changeCls)) { _, method, args ->
                if (method.returnType == Boolean::class.javaPrimitiveType && args != null && args.size == 2) {
                    val newValue = args[1]?.toString()
                    if (newValue != null) {
                        runCatching { onPick(valueOf(entries, entryValues, newValue)) }
                        true
                    } else true
                } else if (method.returnType == Boolean::class.javaPrimitiveType) false
                else null
            }
            dd.javaClass.getMethod("setOnPreferenceChangeListener", changeCls).invoke(dd, change)

            parent.javaClass.getMethod("b", Class.forName("androidx.preference.Preference", false, cl))
                .invoke(parent, dd)
            Trace.log("addDropDown ok [$key] entries=${entries.size}")
        }.onFailure { android.util.Log.w("DLM-Settings", "addDropDown FAIL [$key]", it) }
    }


    // ---- 多选项条目：原生条目 + 点击弹 miuix 单选列表（与「数据网络下载限制」同款交互）----

    /** 使用宿主“数据网络下载限制”的实际控件和 p/q/r 设置流程。 */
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
            val findPref = findPrefMethod(cl)
            val old = findPref.invoke(fragment, key) ?: return@runCatching
            val prefCls = Class.forName("androidx.preference.Preference", false, cl)
            val dropdownCls = Class.forName("xunleix.preference.DropDownPreference", false, cl)
            if (dropdownCls.isInstance(old)) {
                dropdownCls.getMethod("r", String::class.java).invoke(old, currentValue)
                return@runCatching
            }
            val parent = old.javaClass.getMethod("getParent").invoke(old) ?: return@runCatching
            val ctx = old.javaClass.getMethod("getContext").invoke(old) as Context
            val widget = ctx.resources.getIdentifier("miuix_preference_widget_spinner", "layout", ctx.packageName)
            check(widget != 0) { "native spinner widget layout not found" }
            val dd = dropdownCls.getConstructor(Context::class.java).newInstance(ctx)
            dd.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType).invoke(dd, widget)
            dd.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(dd, false)
            dd.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(dd, title)
            dd.javaClass.getMethod("setKey", String::class.java).invoke(dd, key)
            val order = old.javaClass.getMethod("getOrder").invoke(old) as Int
            dd.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(dd, order)
            dropdownCls.getMethod("p", Array<CharSequence>::class.java).invoke(dd, entries as Any)
            dropdownCls.getMethod("q", Array<CharSequence>::class.java).invoke(dd, values as Any)
            dropdownCls.getMethod("r", String::class.java).invoke(dd, currentValue)
            val changeCls = Class.forName("androidx.preference.Preference\$d", false, cl)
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
            parent.javaClass.getMethod("k", prefCls).invoke(parent, old)
            try {
                parent.javaClass.getMethod("b", prefCls).invoke(parent, dd)
            } catch (error: Throwable) {
                runCatching { parent.javaClass.getMethod("b", prefCls).invoke(parent, old) }
                throw error
            }
            Trace.log("native engine dropdown installed")
        }.onFailure { Trace.log("native engine dropdown failed", it) }
    }

    /** 把已存在的条目改造成多选项（CheckBox 会隐藏勾选框，不再像开关） */
    private fun setupChoiceItem(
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
            val p = findPrefMethod(cl).invoke(fragment, key) ?: return@runCatching
            Trace.log("setupChoiceItem found [$key] cls=${p.javaClass.name}")
            applyChoice(p, fragment, cl, title, entries, values, currentValue, onPick)
        }.onFailure { Trace.log("setupChoiceItem FAIL [$key]", it) }
    }

    /** 追加一个新的多选项条目 */
    private fun addChoiceItem(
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
            val findPref = findPrefMethod(cl)
            val anchor = findPref.invoke(fragment, KEY_PREF_INFO_SHOW) ?: return@runCatching
            val parent = anchor.javaClass.getMethod("getParent").invoke(anchor) ?: return@runCatching

            val exists = runCatching { findPref.invoke(fragment, key) }.getOrNull()
            if (exists != null) {
                applyChoice(exists, fragment, cl, title, entries, values, currentValue, onPick)
                return@runCatching
            }

            val prefCls = Class.forName("androidx.preference.Preference", false, cl)
            val ctx = anchor.javaClass.getMethod("getContext").invoke(anchor)
            val p = prefCls.getConstructor(Context::class.java).newInstance(ctx)
            p.javaClass.getMethod("setKey", String::class.java).invoke(p, key)
            runCatching {
                p.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(p, false)
            }
            applyChoice(p, fragment, cl, title, entries, values, currentValue, onPick)
            parent.javaClass.getMethod("b", prefCls).invoke(parent, p)
            Trace.log("addChoiceItem ok [$key]")
        }.onFailure { Trace.log("addChoiceItem FAIL [$key]", it) }
    }

    /** 公共：隐藏勾选框 + 设标题/summary + 点击弹单选列表 */
    private fun applyChoice(
        pref: Any,
        fragment: Any,
        cl: ClassLoader,
        title: String,
        entries: Array<String>,
        values: Array<String>,
        currentValue: String,
        onPick: (String) -> Unit,
        disabledIndices: Set<Int> = emptySet(),
    ) {
        runCatching {
            // 隐藏勾选框 / switch（非 CheckBoxPreference 时 setChecked 会抛，忽略）
            runCatching {
                pref.javaClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType)
                    .invoke(pref, 0)
            }
            runCatching {
                pref.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType)
                    .invoke(pref, false)
            }
            runCatching {
                pref.javaClass.getMethod("setChecked", Boolean::class.javaPrimitiveType).invoke(pref, false)
            }

            pref.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(pref, title)
            val display = displayOf(entries, values, currentValue)
            // 用可变 holder 跟踪当前选中索引：点选后立即更新，下次打开弹窗高亮才正确
            val checkedIdx = intArrayOf(entries.indexOf(display))
            pref.javaClass.getMethod("setSummary", CharSequence::class.java).invoke(pref, display)

            val listenerCls = Class.forName("androidx.preference.Preference\$e", false, cl)
            val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { proxy, method, args ->
                when (method.name) {
                    "j" -> {
                        runCatching {
                            val act = fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Activity
                                ?: return@runCatching
                            showChoiceDialog(act, cl, title, entries, checkedIdx[0], disabledIndices) { which ->
                                checkedIdx[0] = which
                                val picked = values.getOrElse(which) { entries[which] }
                                Trace.log("choice picked [$title] -> $picked (idx=$which)")
                                onPick(picked)
                                runCatching {
                                    pref.javaClass.getMethod("setSummary", CharSequence::class.java)
                                        .invoke(pref, entries[which])
                                }
                            }
                        }.onFailure { Trace.log("choice dialog FAIL [$title]", it) }
                        true
                    }
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "DLMChoiceListener"
                    else -> null
                }
            }
            pref.javaClass.getMethod("setOnPreferenceClickListener", listenerCls).invoke(pref, listener)
            Trace.log("applyChoice ok [$title] display=$display")
        }.onFailure { Trace.log("applyChoice FAIL [$title]", it) }
    }

    // ---- 选项表 ----

    private val THREAD_ENTRIES = arrayOf("1 线程", "2 线程", "4 线程", "8 线程", "16 线程", "24 线程", "32 线程")
    private val THREAD_VALUES = arrayOf("1", "2", "4", "8", "16", "24", "32")

    private val CONC_ENTRIES = arrayOf("1 个", "2 个", "3 个", "4 个", "5 个", "8 个", "16 个")
    private val CONC_VALUES = arrayOf("1", "2", "3", "4", "5", "8", "16")

    private val MINPART_ENTRIES = arrayOf("128 KB", "256 KB", "512 KB", "1 MB", "2 MB", "4 MB")
    private val MINPART_VALUES = arrayOf("128", "256", "512", "1024", "2048", "4096")

    private val SPEED_ENTRIES = arrayOf("不限速", "1 MB/s", "2 MB/s", "5 MB/s", "10 MB/s", "20 MB/s", "50 MB/s")
    private val SPEED_VALUES = arrayOf("0", "1", "2", "5", "10", "20", "50")

    private val RETRY_ENTRIES = arrayOf("不重试", "1 次", "3 次", "5 次", "10 次", "20 次")
    private val RETRY_VALUES = arrayOf("0", "1", "3", "5", "10", "20")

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
                    setDropDownValue(old, ddCls, displayOf(entries, entryValues, currentValue))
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

            // 3. 标题 + 选项（miuix 只有 p(entries)：它同时把 entryValues 设为 entries，显示文本即值；
            //    当前值存在私有字段 c）
            dd.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(dd, title)
            ddCls.getMethod("p", Array<CharSequence>::class.java).invoke(dd, entries as Array<CharSequence>)
            setDropDownValue(dd, ddCls, displayOf(entries, entryValues, currentValue))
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
                        // miuix 回传的是显示文本，转回 value
                        runCatching { onPick(valueOf(entries, entryValues, newValue)) }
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
        }.onFailure { android.util.Log.w("DLM-Settings", "replaceWithDropDown FAIL [$key]", it) }
    }

    /** miuix 原生单选对话框（checked：当前值在列表中的下标，-1 表示不高亮） */
    private fun showChoiceDialog(
        act: Activity,
        cl: ClassLoader,
        title: String,
        options: Array<String>,
        checked: Int = -1,
        disabledIndices: Set<Int> = emptySet(),
        onPick: (Int) -> Unit,
    ) {
        val builderCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
        val builder = builderCls.getConstructor(Context::class.java).newInstance(act)
        val listenerCls = Class.forName("android.content.DialogInterface\$OnClickListener", false, cl)
        val listener = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { _, method, args ->
            if (method.name == "onClick" && args != null) {
                val which = args[1] as Int
                if (which in disabledIndices) {
                    // 禁用的选项：不回调、不关弹窗（置灰 + 不可点）
                    Trace.log("choice disabled [$title] idx=$which ignored")
                } else {
                    runCatching { onPick(which) }
                    runCatching { (args[0] as? DialogInterface)?.dismiss() }
                }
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

    /** 「模块设置」入口：改名、清掉副标题，并按当前引擎选择决定是否显示 */
    private fun refreshModuleEntry(fragment: Any?, cl: ClassLoader) {
        if (fragment == null) return
        runCatching {
            val infoFlow = findPrefMethod(cl).invoke(fragment, KEY_INFO_FLOW) ?: return
            infoFlow.javaClass.getMethod("setTitle", CharSequence::class.java)
                .invoke(infoFlow, "模块设置")
            // 不显示副标题
            runCatching {
                infoFlow.javaClass.getMethod("setSummary", CharSequence::class.java)
                    .invoke(infoFlow, null)
            }
            val show = AbdmSettings.load().enabled
            infoFlow.javaClass.getMethod("setVisible", Boolean::class.javaPrimitiveType)
                .invoke(infoFlow, show)
            Trace.log("module entry refreshed: visible=$show")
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

    /** 把当前页面所有 Preference 的 key/标题/类型写进日志，便于定位真实 key */
    private fun dumpPreferences(fragment: Any, tagText: String = "") {
        runCatching {
            val screen = fragment.javaClass.getMethod("getPreferenceScreen").invoke(fragment)
                ?: return@runCatching
            val count = screen.javaClass.getMethod("e").invoke(screen) as Int
            Trace.log("---- dump prefs $tagText count=$count ----")
            for (i in 0 until count) {
                val p = screen.javaClass.getMethod("g", Int::class.javaPrimitiveType).invoke(screen, i)
                    ?: continue
                val key = runCatching { p.javaClass.getMethod("getKey").invoke(p) }.getOrNull()
                val title = runCatching { p.javaClass.getMethod("getTitle").invoke(p) }.getOrNull()
                val summary = runCatching { p.javaClass.getMethod("getSummary").invoke(p) }.getOrNull()
                Trace.log("pref[$i] cls=${p.javaClass.simpleName} key=$key title=$title summary=$summary")
            }
        }.onFailure { Trace.log("dumpPreferences FAIL", it) }
    }

    /**
     * 用【原厂同款】`xunleix.preference.DropDownPreference`（即「数据网络下载限制」那个控件）
     * 整体替换指定条目：右侧显示当前值 + 上下箭头，点开是 miuix 单选列表。
     */
    /**
     * 把指定条目改造成多选项（稳定实现）。
     *
     * 注意：宿主里的 `miuix.preference.DropDownPreference.onBindViewHolder` 拿到空 spinner 时
     * 不做判空直接调用方法，动态创建会 NPE 闪退，因此这里用普通 Preference + 点击弹 miuix 单选列表，
     * 当前值显示在副标题上。
     */
    private fun replaceWithRealDropDown(
        fragment: Any,
        cl: ClassLoader,
        key: String,
        title: String,
        entries: Array<String>,
        values: Array<String>,
        currentValue: String,
        onPick: (String) -> Unit,
        disabledIndices: Set<Int> = emptySet(),
    ) {
        runCatching {
            val findPref = findPrefMethod(cl)
            val old = findPref.invoke(fragment, key) ?: return@runCatching
            val parent = old.javaClass.getMethod("getParent").invoke(old) ?: return@runCatching
            val prefCls = Class.forName("androidx.preference.Preference", false, cl)

            // 幂等：已经是普通条目（非 CheckBox）则只刷新
            if (!Class.forName("androidx.preference.CheckBoxPreference", false, cl).isInstance(old)) {
                applyChoice(old, fragment, cl, title, entries, values, currentValue, onPick, disabledIndices)
                return@runCatching
            }

            val ctx = old.javaClass.getMethod("getContext").invoke(old)
            val order = runCatching { old.javaClass.getMethod("getOrder").invoke(old) as Int }
                .getOrDefault(0)
            val realKey = runCatching { old.javaClass.getMethod("getKey").invoke(old) as? String }
                .getOrNull() ?: key

            val p = newPreferenceInstance(prefCls, ctx) ?: return@runCatching
            p.javaClass.getMethod("setKey", String::class.java).invoke(p, realKey)
            runCatching {
                p.javaClass.getMethod("setPersistent", Boolean::class.javaPrimitiveType).invoke(p, false)
            }
            runCatching {
                p.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(p, order)
            }
            applyChoice(p, fragment, cl, title, entries, values, currentValue, onPick, disabledIndices)

            // 先加入新条目，成功后再移除旧 CheckBox（它的原生 change 监听会弹确认框）
            parent.javaClass.getMethod("b", prefCls).invoke(parent, p)
            runCatching {
                parent.javaClass.getMethod("k", prefCls).invoke(parent, old)
                Trace.log("old pref removed [$key]")
            }.onFailure { Trace.log("remove old pref FAIL [$key]", it) }
            Trace.log("plainChoice replaced [$key]")
        }.onFailure { Trace.log("replaceWithRealDropDown FAIL [$key]", it) }
    }

    /** miuix DropDownPreference 的当前值存在私有字段 c；显示文本即值 */
    private fun setDropDownValue(dd: Any, ddCls: Class<*>, displayValue: String) {
        runCatching {
            ddCls.getDeclaredField("c").apply { isAccessible = true }.set(dd, displayValue)
        }.onFailure { Trace.log("setDropDownValue FAIL: $it") }
    }

    /** value → 显示文本（找不到就用原值） */
    private fun displayOf(entries: Array<String>, values: Array<String>, value: String): String {
        val i = values.indexOf(value)
        return if (i >= 0 && i < entries.size) entries[i] else value
    }

    /** 显示文本 → value */
    private fun valueOf(entries: Array<String>, values: Array<String>, picked: String): String {
        val i = entries.indexOf(picked)
        return if (i >= 0 && i < values.size) values[i] else picked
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