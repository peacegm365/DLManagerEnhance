package com.dlmanager.enhance.xposed

import com.dlmanager.enhance.engine.Settings
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.util.ArrayList

/**
 * 原生底栏两页拆分（UI 进程）——完全基于原生结构，不注入任何自绘界面。
 *
 * 所有类名/方法名/资源 ID 都经 {@link HostResolvers} 解析，126.07.02 与 126.03.24 实测均可命中：
 * - 主页控制器（126.07 `J0.h` / 126.03.24 `I0.h`）
 *   ① ActionBar 装配（`e0` / `V`）后置隐藏迅雷图标（字段 `n` / `o`，类内唯一 ImageView）；
 *   ② 切页（`i0(I)` / `Y(I)`）后置改写 ActionBar 标题。
 * - 底栏菜单（`miuix.navigator.navigation.h.inflate(I, Menu)`，两版同名）+ ActionBar Tab
 *   （`androidx.appcompat.app.a$d.setText(I)`，两版同名）：页签改名 + 换图标。
 * - ViewPager 适配器（`J0/h$b` / `I0/h$b`，插入方法两版都是 `e(int, Fragment)`）：
 *   位置 1 的热榜页（126.07 `J0.s` / 126.03.24 `I0.q`）替换为第二个列表页
 *   （126.07 `J0.q` / 126.03.24 `I0.o`，携带 `dl_tab=1`）。
 * - 列表提交入口（126.07 `r0.1/b.g0` / 126.03.24 `r0/b.X`，7 参数含 `VideoEntranceRespose`）：
 *   按 `dl_tab` 清空另一分区、摘除重复副标题条与「查看更多」收拢卡（强制展开）。
 *   两版分区列表都是共享实例（126.03 为静态字段），所以**复制后再改**，绝不原地清空。
 * - 空态「下载热榜」按钮（`viewholder.k.k()Z` 两版同名 + 列表页内唯一 TextView 字段 `H` / `J`）
 *   与合并卡「查看更多」（`viewholder.e.c(holder,I,model)`，两版同名）后置隐藏。
 *
 * 资源 ID 两版差异极大（`action_page_4` 0x7f0a005a→0x7f0a0052、`more_button` 0x7f0a0291→0x7f0a0255、
 * `download_in_process` 0x7f1200f9→0x7f1200f6 …），一律按资源名解析。
 */
object SplitPageHooks {

    private const val ARG_TAB = "dl_tab"

    /** 双页分离开关：带短缓存，避免标题/icon 渲染时每次跨进程读配置 */
    @Volatile private var splitOn = true
    @Volatile private var splitReadAt = 0L
    private fun splitEnabled(): Boolean {
        val now = System.currentTimeMillis()
        if (now - splitReadAt > 2000L || !splitInitialized) {
            splitOn = runCatching { com.dlmanager.enhance.engine.Settings.load().splitPages }.getOrDefault(true)
            splitReadAt = now
            splitInitialized = true
        }
        return splitOn
    }
    @Volatile private var splitInitialized = false
    /** section filter 只在首次生效时打一条明细日志，便于反馈者回报解析结果 */
    private val sectionLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 设置页切换开关后立即失效缓存，返回页面即可生效 */
    fun invalidateSplitCache() { splitInitialized = false }
    /** 卡片类型：「查看更多」收拢表头卡（126.07 与 126.03.24 都是 6，两版 smali 实测） */
    private const val TYPE_COMBINED_HEADER = 6

    /** 「已下载」页签图标候选（宿主包内已有 drawable 名，按名解析） */
    private val ICON_DONE_LIGHT_CANDIDATES = listOf(
        "miuix_action_icon_confirm_light",
        "miuix_action_icon_immersion_done_light",
    )
    private val ICON_DONE_DARK_CANDIDATES = listOf(
        "miuix_action_icon_confirm_dark",
        "miuix_action_icon_immersion_done_dark",
    )

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookTitles(api, cl) }
            .onFailure { Trace.log("SplitPageHooks titles FAIL: $it") }
        runCatching { hookXunleiIcon(api, cl) }
            .onFailure { Trace.log("SplitPageHooks Xunlei icon FAIL: $it") }
        runCatching { hookXunleiTitleText(api, cl) }
            .onFailure { Trace.log("SplitPageHooks Xunlei text FAIL: $it") }
        runCatching { hookPageSplit(api, cl) }
            .onFailure { Trace.log("SplitPageHooks split FAIL: $it") }
        runCatching { hookListTrimming(api, cl) }
            .onFailure { Trace.log("SplitPageHooks trimming FAIL: $it") }
        Trace.log("SplitPageHooks installed")
    }

    /** 只隐藏宿主的迅雷会员图标，不动引擎和其它工具栏动作 */
    private fun hookXunleiIcon(api: XposedInterface, cl: ClassLoader) {
        val host = HostResolvers.homeController(cl) ?: return
        val method = HostResolvers.homeActionBarMethod(host) ?: return
        val icon = HostResolvers.fieldByType(host, "android.widget.ImageView")
        api.hook(method).intercept { chain ->
            val result = chain.proceed()
            runCatching { (icon?.get(chain.getThisObject()) as? android.view.View)?.visibility = android.view.View.GONE }
                .onFailure { Trace.log("hide Xunlei icon FAIL: $it") }
            result
        }
        Trace.log("Xunlei toolbar icon hook installed (${host.simpleName}.${method.name})")
    }

    /**
     * 隐藏标题栏里的「迅雷下载加速中」文字（126.03.24 专有）：
     * 该 TextView 由宿主 `DownloadListDelegate` 直接 addView 到 Window decor，
     * 创建后由 `setTitleVisibility(int)` / 布局回调反复置 VISIBLE，只 hook 创建方法会被重新显示。
     * 所以挂钩「所有会改可见性的方法」（DexKit 按体内 `View.setVisibility(I)` 调用定位），
     * 每个执行完都把那个 TextView 压回 GONE。126.07 宿主没有这个类，直接跳过。
     */
    private fun hookXunleiTitleText(api: XposedInterface, cl: ClassLoader) {
        val delegate = HostResolvers.xunleiTitleDelegate(cl)
        if (delegate == null) {
            Trace.log("xunlei title text: 宿主无 DownloadListDelegate（本版本无此文案）")
            return
        }
        val field = HostResolvers.xunleiTitleField(delegate)
        if (field == null) {
            Trace.log("xunlei title text: TextView 字段未解析")
            return
        }
        val methods = HostResolvers.xunleiVisibilityMethods(cl, delegate)
        if (methods.isEmpty()) {
            Trace.log("xunlei title text: 无可见性方法")
            return
        }
        for (m in methods) {
            api.hook(m).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    (field.get(chain.getThisObject()) as? android.view.View)?.apply {
                        visibility = android.view.View.GONE
                    }
                }.onFailure { Trace.log("hide xunlei title FAIL: $it") }
                r
            }
        }
        Trace.log("xunlei title text hidden (${delegate.simpleName}: ${methods.map { it.name }})")
    }

    // ------------------------------------------------------------------
    // 1. 页签/标题改名：下载管理→下载中，下载热榜→已下载
    // ------------------------------------------------------------------
    private fun hookTitles(api: XposedInterface, cl: ClassLoader) {
        // 所有文案都在**运行时**解析：
        // - hook 安装那一刻宿主 Context 可能还没就绪（GlobalApplication 静态字段未赋值）；
        // - 不给 126.07 的旧资源 id 兜底 —— 那些旧 id 在 126.03.24 里正好是「取消」(0x7f1200f9)
        //   和「下载详情」(0x7f1200ec)，用户看到的「标题=取消」「热榜页签=下载详情」就是这么来的。
        val downloading = { hostText(cl, "download_in_process") }   // 目标：下载中
        val downloaded = { hostText(cl, "download_complete") }     // 目标：已下载

        // ① ActionBar 标题（切页方法按 a[page] setTitle）→ 直接改写为目标文案
        val host = HostResolvers.homeController(cl)
        val tabSelect = host?.let { HostResolvers.homeTabSelectMethod(it) }
        if (host != null && tabSelect != null) {
            val pageField = HostResolvers.homePageField(host)
            val barField = HostResolvers.fieldByType(host, "miuix.appcompat.app.ActionBar")
            api.hook(tabSelect).intercept { chain ->
                val r = chain.proceed()
                if (!splitEnabled()) return@intercept r
                runCatching {
                    val h = chain.getThisObject() ?: return@runCatching
                    val page = pageField?.getInt(h) ?: 0
                    val bar = barField?.get(h) ?: return@runCatching
                    val label = if (page == 1) downloaded() else downloading()
                    if (label != null) {
                        bar.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(bar, label)
                    }
                }.onFailure { Trace.log("tab title FAIL: $it") }
                r
            }
            Trace.log("tab title hook installed (${host.simpleName}.${tabSelect.name})")
        } else {
            Trace.log("tab title: controller/tabSelect not resolved")
        }

        // ② ActionBar 标题渲染处（两版宿主里类名都未混淆）：宿主写「下载管理 / 下载热榜」时换成目标文案。
        //    覆盖切页、窗口标题、导航框架等所有来源；目标文案本身不在映射表里，不会自触发。
        runCatching {
            val cls = Class.forName("miuix.appcompat.internal.app.widget.ActionBarView", false, cl)
            val setTitle = cls.getDeclaredMethod("setTitle", CharSequence::class.java)
            api.hook(setTitle).intercept { chain ->
                if (!splitEnabled()) chain.proceed() else renameTitleArg(chain, cl)
            }
            Trace.log("actionbar title render hook installed (${cls.name}.setTitle)")
        }.onFailure { Trace.log("actionbar title render hook FAIL: ${it.javaClass.simpleName} $it") }

        // ③ 底栏页签标签渲染处：126.03.24 = miuix.navigator.navigation.b（标题来自 MenuItem），
        //    126.07 = miuix.bottomnavigation.x（标题来自导航 NavInfo）。两处都挂，缺失自动跳过。
        for (clsName in listOf("miuix.navigator.navigation.b", "miuix.bottomnavigation.x")) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val target = cls.declaredMethods.firstOrNull {
                    it.name == "setTitle" && it.parameterTypes.size == 1 &&
                        it.parameterTypes[0] == CharSequence::class.java
                } ?: cls.declaredMethods.firstOrNull {
                    it.name == "setText" && it.parameterTypes.size == 1 &&
                        it.parameterTypes[0] == CharSequence::class.java
                } ?: return@runCatching Trace.log("bottom tab label: $clsName 无 setTitle/setText")
                api.hook(target).intercept { chain -> if (splitEnabled()) renameTitleArg(chain, cl) else chain.proceed() }
                Trace.log("bottom tab label hook installed (${cls.name}.${target.name})")
            }.onFailure { Trace.log("bottom tab label hook skipped ($clsName): ${it.javaClass.simpleName}") }
        }

        // ④ 底栏菜单（bottom_nav_menu）：inflate 后改写两个 item 的标题/图标
        val rename = { menu: Any? -> renameMenuItems(menu, cl) }
        for (clsName in listOf("miuix.navigator.navigation.h", "android.view.MenuInflater")) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val inflate = cls.getDeclaredMethod(
                    "inflate", Int::class.javaPrimitiveType, Class.forName("android.view.Menu", false, cl),
                )
                api.hook(inflate).intercept { chain ->
                    val r = chain.proceed()
                    if (splitEnabled()) rename(chain.getArg(1))
                    r
                }
                Trace.log("bottom nav menu rename hook installed ($clsName.inflate)")
            }.onFailure { Trace.log("menu inflate hook FAIL ($clsName): $it") }
        }

        // ⑤ ActionBar Tab（平板形态）：setText(I) 后改写。
        // 接口方法不能直接 hook，挂的是它的两个实现类（两版宿主里类名都未混淆）。
        runCatching {
            val impls = listOf(
                "miuix.appcompat.internal.app.widget.ActionBarImpl\$TabImpl",
                "androidx.appcompat.app.y\$e",
            )
            var hooked = 0
            for (name in impls) {
                runCatching {
                    val cls = Class.forName(name, false, cl)
                    val setText = cls.getDeclaredMethod("setText", Int::class.javaPrimitiveType)
                    api.hook(setText).intercept { chain ->
                        val r = chain.proceed()
                        if (!splitEnabled()) return@intercept r
                        runCatching {
                            val mapped = when (chain.getArg(0) as Int) {
                                HostResolvers.resId(cl, "download", "string") ->
                                    HostResolvers.resId(cl, "download_in_process", "string")
                                HostResolvers.resId(cl, "rank", "string") ->
                                    HostResolvers.resId(cl, "download_complete", "string")
                                else -> 0
                            }
                            if (mapped != 0) {
                                cls.getMethod("setText", Int::class.javaPrimitiveType)
                                    .invoke(chain.getThisObject(), mapped)
                            }
                        }.onFailure { Trace.log("actionbar tab rename FAIL: $it") }
                        r
                    }
                    hooked++
                    Trace.log("actionbar tab rename hook installed ($name.setText)")
                }.onFailure { Trace.log("actionbar tab hook skipped ($name): ${it.javaClass.simpleName}") }
            }
            if (hooked == 0) Trace.log("actionbar tab: no setText(I) implementation resolved")
        }.onFailure { Trace.log("actionbar tab hook FAIL: $it") }
    }

    /** 底栏两个页签的标题/图标改写（资源 id 全部在调用时解析） */
    private fun renameMenuItems(menu: Any?, cl: ClassLoader) {
        if (menu == null) return
        runCatching {
            val pageDownload = HostResolvers.resId(cl, "action_page_4", "id")
            val pageRank = HostResolvers.resId(cl, "action_page_5", "id")
            val downloadingId = HostResolvers.resId(cl, "download_in_process", "string")
            val downloadedId = HostResolvers.resId(cl, "download_complete", "string")
            if (downloadingId == 0 || downloadedId == 0) {
                Trace.log("renameMenu: 文案资源未解析（宿主 Context 未就绪）")
                return@runCatching
            }
            val findItem = menu.javaClass.getMethod("findItem", Int::class.javaPrimitiveType)
            val itemCls = Class.forName("android.view.MenuItem", false, menu.javaClass.classLoader)
            val setTitle = itemCls.getMethod("setTitle", Int::class.javaPrimitiveType)
            findItem.invoke(menu, pageDownload)?.let { setTitle.invoke(it, downloadingId) }
                ?: Trace.log("renameMenu: action_page_4 未找到 (menu=${menu.javaClass.name})")
            findItem.invoke(menu, pageRank)?.let { item ->
                setTitle.invoke(item, downloadedId)
                // 「已下载」图标 = 模块自带「方框 + ✅」vector，与「下载中」的「方框 + 下载箭头」风格统一。
                // 模块资源必须经 createPackageContext 加载（宿主命名空间查不到插件 drawable）。
                val ctx = runCatching {
                    generateSequence(menu.javaClass) { it.superclass }
                        .flatMap { it.declaredFields.asSequence() }
                        .firstOrNull { it.type.name == "android.content.Context" }
                        ?.apply { isAccessible = true }?.get(menu)
                }.getOrNull() as? android.content.Context
                if (ctx != null) {
                    val isDark = runCatching {
                        val config = ctx.resources.configuration
                        (config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                            android.content.res.Configuration.UI_MODE_NIGHT_YES
                    }.getOrDefault(false)
                    val icon = loadModuleIcon(ctx, if (isDark) "dl_icon_done_dark" else "dl_icon_done_light")
                    if (icon != null) {
                        itemCls.getMethod("setIcon", android.graphics.drawable.Drawable::class.java)
                            .invoke(item, icon)
                    }
                }
            }
        }.onFailure { Trace.log("menu items rename FAIL: $it") }
    }

    /** 加载模块自身 drawable（`createPackageContext` 绕过宿主命名空间），失败返回 null */
    private fun loadModuleIcon(ctx: android.content.Context, name: String): android.graphics.drawable.Drawable? =
        runCatching {
            val modCtx = ctx.createPackageContext(ModuleRuntime.MODULE_PKG, android.content.Context.CONTEXT_IGNORE_SECURITY)
            val id = modCtx.resources.getIdentifier(name, "drawable", ModuleRuntime.MODULE_PKG)
            if (id == 0) null else modCtx.getDrawable(id)
        }.onFailure { Trace.log("loadModuleIcon FAIL: $it") }.getOrNull()

    /** 把第 0 个参数（标题/页签文案）换成目标文案后再放行；没有映射就原样放行 */
    private fun renameTitleArg(chain: XposedInterface.Chain, cl: ClassLoader): Any? {
        val mapped = mapText(
            chain.getArg(0),
            hostText(cl, "download"), hostText(cl, "download_in_process"),
            hostText(cl, "rank"), hostText(cl, "download_complete"),
        )
        if (mapped == null) return chain.proceed()
        Trace.log("title/tab rename: ${chain.getArg(0)} -> $mapped")
        return chain.proceed(arrayOf<Any?>(mapped))
    }

    /** 宿主自己的字符串资源（按名字取，取不到返回 null） */
    private fun hostText(cl: ClassLoader, name: String): String? {
        val ctx = HostResolvers.hostContext(cl) ?: return null
        val id = HostResolvers.resId(cl, name, "string")
        if (id == 0) return null
        return runCatching { ctx.getString(id) }.getOrNull()
    }

    /**
     * 「宿主页签/标题文案」→「目标文案」映射：只映射宿主的 `download`（下载管理）与 `rank`（下载热榜），
     * 目标文案（下载中 / 已下载）不在映射表内，因此改写后再进同方法不会被二次替换。
     */
    private fun mapText(
        arg: Any?,
        hostDownload: String?,
        targetDownloading: String?,
        hostRank: String?,
        targetDownloaded: String?,
    ): String? {
        val text = arg?.toString() ?: return null
        return when {
            targetDownloading != null && text == hostDownload -> targetDownloading
            targetDownloaded != null && text == hostRank -> targetDownloaded
            else -> null
        }
    }

    // ------------------------------------------------------------------
    // 2. 双页拆分：位置 1 的热榜页 → 第二个列表页（已下载）
    // ------------------------------------------------------------------
    private fun hookPageSplit(api: XposedInterface, cl: ClassLoader) {
        val host = HostResolvers.homeController(cl)
        val adapterCls = host?.let { HostResolvers.homePagerAdapter(it) }
        val insert = adapterCls?.let { HostResolvers.adapterInsertMethod(it) }
        val listCls = HostResolvers.homeListFragment(cl)
        val rankCls = HostResolvers.rankFragment(cl)
        val modelCls = HostResolvers.taskModel(cl)
        if (adapterCls == null || insert == null || listCls == null) {
            Trace.log("page split: adapter/list not resolved")
            return
        }
        val listMethod = HostResolvers.adapterList(adapterCls)
        val listField = HostResolvers.adapterListField(adapterCls)
        if (listMethod == null && listField == null) Trace.log("page split: adapter list accessor missing (method & field)")
        api.hook(insert).intercept { chain ->
            val r = chain.proceed()
            if (!splitEnabled()) return@intercept r
            runCatching {
                val pos = chain.getArg(0) as Int
                val frag = chain.getArg(1) ?: return@runCatching
                if (pos != 1) return@runCatching
                if (rankCls != null && !rankCls.isInstance(frag)) return@runCatching
                val repl = listCls.getConstructor().newInstance()
                val args = android.os.Bundle().apply { putInt(ARG_TAB, 1) }
                Class.forName("androidx.fragment.app.Fragment", false, cl)
                    .getMethod("setArguments", android.os.Bundle::class.java).invoke(repl, args)
                val self = chain.getThisObject()
                val list = (listMethod?.invoke(null, self) as? MutableList<Any?>)
                    ?: (listField?.let { runCatching { it.get(self) as? MutableList<Any?> }.getOrNull() })
                if (list != null) {
                    val idx = if (list.size > 1 && list[1] === frag) 1 else list.indexOf(frag)
                    if (idx >= 0) {
                        list[idx] = repl
                        Trace.log("page1 swapped: ${rankCls?.simpleName} -> ${listCls.simpleName}(dl_tab=1)")
                    } else {
                        Trace.log("page1 swap: slot not found (size=${list.size})")
                    }
                } else {
                    Trace.log("page1 swap: adapter list accessor missing")
                }
            }.onFailure { Trace.log("page1 swap FAIL: $it") }
            r
        }
        Trace.log("page1 swap hook installed (${adapterCls.simpleName}.${insert.name})")

        // 兜底：hook 安装晚于宿主 insert 时（页列表已建好），拦截 adapter 的 getItem(int)
        // —— 它在渲染页时读列表字段，返回前把位置 1 的热榜片段换成列表片段。
        runCatching {
            val getItem = adapterCls.declaredMethods.firstOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.returnType.name == "androidx.fragment.app.Fragment"
            } ?: return@runCatching Trace.log("page1 getItem: adapter getItem(int) not resolved")
            api.hook(getItem).intercept { chain ->
                val r = chain.proceed()
                if (r == null) return@intercept r
                if (!splitEnabled()) {
                    // 关闭分离：把已被替换的槽位回滚成宿主原生的热榜片段，
                    // 否则关掉开关后页 1 仍是列表页（表现为「关不掉分离」）。
                    runCatching {
                        if ((chain.getArg(0) as? Int) != 1) return@runCatching
                        if (tabOf(r) != 1) return@runCatching
                        if (rankCls == null) return@runCatching
                        val restored = rankCls.getConstructor().newInstance()
                        Trace.log("page1 getItem restored: ${r.javaClass.simpleName} -> ${rankCls.simpleName}")
                        return@intercept restored
                    }.onFailure { Trace.log("page1 getItem restore FAIL: $it") }
                    return@intercept r
                }
                runCatching {
                    if ((chain.getArg(0) as? Int) != 1) return@runCatching
                    if (rankCls != null && !rankCls.isInstance(r)) return@runCatching
                    // 已在 hook 早期换过（r 是带 dl_tab=1 的列表片段）就不再动
                    if (tabOf(r) == 1) return@runCatching
                    val repl = listCls!!.getConstructor().newInstance()
                    val args = android.os.Bundle().apply { putInt(ARG_TAB, 1) }
                    Class.forName("androidx.fragment.app.Fragment", false, cl)
                        .getMethod("setArguments", android.os.Bundle::class.java).invoke(repl, args)
                    Trace.log("page1 getItem fallback: ${(r as Any).javaClass.simpleName} -> ${listCls.simpleName}(dl_tab=1)")
                    return@intercept repl
                }.onFailure { Trace.log("page1 getItem fallback FAIL: $it") }
                r
            }
            Trace.log("page1 getItem hook installed (${adapterCls.simpleName}.${getItem.name})")
        }.onFailure { Trace.log("page1 getItem hook FAIL: $it") }

        // 列表提交入口：按 dl_tab 只保留本页分区，并摘除重复副标题条与「查看更多」收拢表头。
        // 提交的两个分区列表是宿主共享实例（126.03.24 为静态字段），必须复制后再改。
        val submits = HostResolvers.listSubmitMethods(cl)
        // 关键解析结论无条件打 logcat（调试开关依赖跨进程配置，早期常读不到，不能靠 Trace）
        android.util.Log.i("DLM-Split", "listSubmitMethods=${submits.size} ${submits.map { "${it.declaringClass.name}.${it.name}" }}")
        if (submits.isEmpty()) {
            Trace.log("section filter: submit method not resolved")
            return
        }
        for (m in submits) {
            api.hook(m).intercept { chain ->
                if (!splitEnabled()) return@intercept chain.proceed()
                val args = chain.getArgs().toMutableList()
                // 返回 true 表示已按 dl_tab 换好分区列表
                    val replaced = runCatching {
                        val tab = tabOf(args.getOrNull(0))
                        val first = args.getOrNull(1) as? List<*>
                        val second = args.getOrNull(2) as? List<*>
                        android.util.Log.i(
                            "DLM-Split",
                            "submit called arg0=${args.getOrNull(0)?.javaClass?.name} tab=$tab " +
                                "first=${first?.size} second=${second?.size} split=${splitEnabled()}",
                        )
                        if (first == null || second == null) {
                            Trace.log("section filter: list args not List (first=${args.getOrNull(1)?.javaClass?.name})")
                            false
                        } else {
                            // 文案必须在触发时刻读：install 时宿主 Context 可能还没就绪（GlobalApplication.j() 返回 null）
                            val sectionTitles = sectionTitles(cl)
                            val keepDownloading = tab == 0
                            val filtered = ArrayList(trimSection(if (keepDownloading) first else second, sectionTitles))
                            args[1] = if (keepDownloading) filtered else ArrayList<Any?>()
                            args[2] = if (keepDownloading) ArrayList<Any?>() else filtered
                            if (sectionLogged.compareAndSet(false, true)) {
                                Trace.log(
                                    "section filter applied: tab=$tab titles=$sectionTitles " +
                                        "kept=${filtered.size} dropFirst=${first.size} dropSecond=${second.size}",
                                )
                            }
                            true
                        }
                    }.onFailure { Trace.log("section filter FAIL: $it") }.getOrDefault(false)
                if (replaced) chain.proceed(args.toTypedArray()) else chain.proceed()
            }
            Trace.log("section filter hook installed (${m.declaringClass.name}.${m.name})")
        }
    }

    /** 宿主两个分区标题（「下载中」/「已下载」）；必须在 hook 触发时读，install 时 Context 可能未就绪 */
    private fun sectionTitles(cl: ClassLoader): List<String> =
        listOfNotNull(hostText(cl, "download_in_process"), hostText(cl, "download_complete"))

    /** 读取列表页的 dl_tab（第二个实例携带 1） */
    private fun tabOf(fragment: Any?): Int = runCatching {
        (fragment?.javaClass?.getMethod("getArguments")?.invoke(fragment) as? android.os.Bundle)
            ?.getInt(ARG_TAB, 0) ?: 0
    }.getOrDefault(0)

    /**
     * 摘除重复副标题条（标题即「下载中」/「已下载」）与「查看更多」收拢卡（type=6）。
     *
     * 只有这两类卡片要被丢掉，任务卡一律保留；读取失败时同样保留，避免整页空白。
     * 卡片类型/标题在基类上声明（126.03.24 `J0/a`、126.07 `K0/b`），子类卡（`k0/a`、`k0.1/b`、`K0/a`）
     * 自身没有这两个字段，所以必须沿父类链查找。
     */
    private fun trimSection(list: List<*>, sectionTitles: List<String>): List<*> {
        return list.filter { item ->
            if (item == null) return@filter false
            val type = item.intField("a")
            if (type != null && type == TYPE_COMBINED_HEADER) return@filter false
            val title = item.stringField("c")
            !(title != null && sectionTitles.any { it == title })
        }
    }

    private fun Any.intField(name: String): Int? = field(name)?.let { f ->
        runCatching { f.getInt(this) }.getOrNull()
    }

    private fun Any.stringField(name: String): String? = field(name)?.let { f ->
        runCatching { f.get(this) as? String }.getOrNull()
    }

    private fun Any.field(name: String): Field? = generateSequence(javaClass) { it.superclass }
        .mapNotNull { sc -> runCatching { sc.getDeclaredField(name).apply { isAccessible = true } }.getOrNull() }
        .firstOrNull()

    private fun modelTypeField(list: List<*>): Field? {
        val model = list.firstNotNullOfOrNull { it } ?: return HostResolvers.taskModel(contextClassLoader())
            ?.let { HostResolvers.modelField(it, "a", Int::class.javaPrimitiveType) }
        return runCatching {
            model.javaClass.getDeclaredField("a").apply { isAccessible = true }
                .takeIf { it.type == Int::class.javaPrimitiveType }
        }.getOrNull()
    }

    private fun contextClassLoader(): ClassLoader =
        runCatching { HostResolvers.hostContext(moduleLoader())?.classLoader }.getOrNull()
            ?: ClassLoader.getSystemClassLoader()

    private fun moduleLoader(): ClassLoader = SplitPageHooks::class.java.classLoader

    private fun moduleText(cl: ClassLoader, resId: Int): String? {
        val ctx = HostResolvers.hostContext(cl) ?: return null
        return runCatching { ctx.getString(resId) }.getOrNull()
    }

    // ------------------------------------------------------------------
    // 3. 列表瘦身：热榜入口按钮 / 「查看更多」按钮全部隐藏
    // ------------------------------------------------------------------
    private fun hookListTrimming(api: XposedInterface, cl: ClassLoader) {
        // ① 空态卡片的「下载热榜」按钮（RE：viewholder.k.k() 决定按钮可见性，两版方法名未变）
        runCatching {
            val ks = HostResolvers.rankButtonMethods(cl)
            android.util.Log.i("DLM-Split", "rankButtonMethods=${ks.size} ${ks.map { "${it.declaringClass.name}.${it.name}" }}")
            if (ks.isEmpty()) {
                Trace.log("rank button: viewholder.k.k not resolved")
            }
            for (k in ks) {
                api.hook(k).intercept { false }
                Trace.log("rank empty-state button hidden (${k.declaringClass.name}.${k.name})")
            }
        }.onFailure { Trace.log("rank button hook FAIL: $it") }

        // ①b 空态视图里的「下载热榜」按钮（列表页内唯一的 TextView 字段，126.07=H / 126.03.24=J）：
        //     空态装配方法后置强制 GONE
        runCatching {
            val listCls = HostResolvers.homeListFragment(cl) ?: return@runCatching
            val empty = HostResolvers.listEmptyStateMethod(listCls) ?: return@runCatching
            val button = HostResolvers.listButtonField(listCls)
            api.hook(empty).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val field = button ?: HostResolvers.listButtonField(listCls) ?: return@runCatching
                    (field.get(chain.getThisObject()) as? android.view.View)?.visibility = android.view.View.GONE
                }.onFailure { Trace.log("rank button hide FAIL: $it") }
                r
            }
            Trace.log("rank empty-state button hidden (${listCls.simpleName}.${empty.name})")
        }.onFailure { Trace.log("empty-state hook FAIL: $it") }

        // ② 已下载合并卡片的「查看更多」：绑定方法可能分布在多个 holder（两版都有 9 个同签名 holder），
        //     全部挂钩 —— 卡里没有 more_button 时 findViewById 返回 null，无副作用。
        runCatching {
            val model = HostResolvers.taskModel(cl) ?: return@runCatching
            val moreId = HostResolvers.resId(cl, "more_button", "id", 0x7f0a0291)
            val binds = HostResolvers.combinedCardBindMethods(cl, model)
            if (binds.isEmpty()) {
                Trace.log("more button: bind method not resolved")
                return@runCatching
            }
            for (bind in binds) {
                api.hook(bind).intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val holder = chain.getArg(0) ?: return@runCatching
                        val itemView = holder.javaClass.getField("itemView").get(holder) as? android.view.View
                        itemView?.findViewById<android.view.View>(moreId)?.visibility = android.view.View.GONE
                    }.onFailure { Trace.log("more button hide FAIL: $it") }
                    r
                }
            }
            Trace.log("more button hidden (${binds.size} holders)")
            android.util.Log.i("DLM-Split", "moreButton bind holders=${binds.size}")
        }.onFailure { Trace.log("more button hook FAIL: $it") }
    }
}