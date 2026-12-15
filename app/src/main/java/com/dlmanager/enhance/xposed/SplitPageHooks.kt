package com.dlmanager.enhance.xposed

import android.app.Application
import android.content.Context
import android.database.Cursor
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
 * - ViewPager 读取位置 1 时返回原生已下载列表，保留宿主热榜占位供关闭分页时移除。
 * - 完成记录在宿主预览阶段展开，列表提交时按 `dl_tab` 分区，不修改共享源列表。
 * - 隐藏空态热榜入口，单页和双页都直接展示全部已下载记录。
 *
 * 资源 ID 两版差异极大（`action_page_4` 0x7f0a005a→0x7f0a0052、`more_button` 0x7f0a0291→0x7f0a0255、
 * `download_in_process` 0x7f1200f9→0x7f1200f6 …），一律按资源名解析。
 */
object SplitPageHooks {

    private const val ARG_TAB = "dl_tab"

    /** 双页分离开关：带短缓存，避免标题/icon 渲染时每次跨进程读配置 */
    @Volatile private var splitOn = true
    @Volatile private var splitReadAt = 0L
    internal fun splitEnabled(): Boolean {
        val now = System.currentTimeMillis()
        if (now - splitReadAt > 2000L || !splitInitialized) {
            splitOn = runCatching { Settings.load().splitPages }.getOrDefault(true)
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
        runCatching { hookCompletedHistory(api, cl) }
            .onFailure { Trace.log("SplitPageHooks completed history FAIL: $it") }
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

    /** 宿主先生成「已下载」预览，再提交给 adapter；必须在预览阶段保留完整任务。 */
    private fun hookCompletedHistory(api: XposedInterface, cl: ClassLoader) {
        val list = HostResolvers.homeListFragment(cl) ?: return
        val int = Int::class.javaPrimitiveType!!
        when (list.name) {
            "J0.q", "N0.q" -> {
                // HomeViewModel.l 把后续记录折成「查看更多」，直接复用宿主的完整列表转换。
                val is12610 = list.name == "N0.q"
                val vm = Class.forName("${ModuleRuntime.UI_PKG}.viewmodel.x", false, cl)
                val params = arrayOf(List::class.java, Application::class.java)
                val preview = vm.getDeclaredMethod("l", *params)
                val full = vm.getDeclaredMethod(if (is12610) "y" else "w", *params).apply { isAccessible = true }
                api.hook(preview).intercept { chain ->
                    val raw = chain.getArg(0) as? List<*>
                    if (raw.isNullOrEmpty()) return@intercept chain.proceed()
                    runCatching { full.invoke(chain.getThisObject(), raw, chain.getArg(1)) }
                        .onFailure { Trace.log("completed history expand FAIL: $it") }
                        .getOrElse { chain.proceed() }
                }
                // 浏览器样式每次只转换前 4 条。分批用原方法生成卡片，保留宿主设置的来源等字段。
                val browserPreview = vm.getDeclaredMethod("m", List::class.java, int, Map::class.java, Map::class.java)
                val render = api.getInvoker(browserPreview).setType(XposedInterface.Invoker.Type.ORIGIN)
                api.hook(browserPreview).intercept { chain ->
                    val raw = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                    if (chain.getArg(1) != 4 || raw.size <= 4) return@intercept chain.proceed()
                    runCatching {
                        val cards = ArrayList<Any?>(raw.size)
                        for (start in raw.indices step 4) {
                            val batch = raw.subList(start, minOf(start + 4, raw.size))
                            val rows = render.invoke(chain.getThisObject(), batch, 4, chain.getArg(2), chain.getArg(3)) as List<*>
                            cards.addAll(rows)
                        }
                        val index = requireNotNull(cards.first()).field(if (is12610) "V" else "S") ?: error("missing card index")
                        for (i in 4 until cards.size) index.setInt(cards[i], i)
                        cards
                    }.onFailure { Trace.log("browser completed history expand FAIL: $it") }
                        .getOrElse { chain.proceed() }
                }
            }
            "I0.o" -> {
                // 旧版在查询时 LIMIT 2/5。沿用同一个查询（含隐私过滤、排序）和卡片转换。
                val repo = Class.forName("K0.i", false, cl)
                val preview = repo.getDeclaredMethod("a", int)
                val query = Class.forName("S0.l", false, cl).getDeclaredMethod("k", Context::class.java, int)
                val convert = repo.getDeclaredMethod("d", Cursor::class.java, int, int).apply { isAccessible = true }
                val context = HostResolvers.fieldByType(repo, "android.content.Context") ?: return
                api.hook(preview).intercept { chain ->
                    val count = chain.getArg(0) as Int
                    if (count <= 0) return@intercept chain.proceed()
                    runCatching {
                        val target = chain.getThisObject()
                        val cursor = query.invoke(null, context.get(target), Int.MAX_VALUE) as? Cursor
                        cursor?.use { convert.invoke(target, it, count, 4) }
                    }.onFailure { Trace.log("completed history query FAIL: $it") }
                        .getOrNull() ?: chain.proceed()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 2. 双页拆分：位置 1 的热榜页 → 第二个列表页（已下载）
    // ------------------------------------------------------------------
    private fun hookPageSplit(api: XposedInterface, cl: ClassLoader) {
        val host = HostResolvers.homeController(cl)
        val adapterCls = host?.let { HostResolvers.homePagerAdapter(it) }
        val listCls = HostResolvers.homeListFragment(cl)
        val rankCls = HostResolvers.rankFragment(cl)
        if (adapterCls != null && listCls != null && rankCls != null) {
            val getItem = adapterCls.declaredMethods.single {
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType)) &&
                    it.returnType.name == "androidx.fragment.app.Fragment"
            }
            val getPosition = adapterCls.getMethod("getItemPosition", Any::class.java)
            val setArguments = getItem.returnType.getMethod("setArguments", android.os.Bundle::class.java)
            // 宿主关闭分页时按对象移除热榜占位，不改写 adapter 的内部列表。
            api.hook(getItem).intercept { chain ->
                val original = chain.proceed()
                if (!splitEnabled() || chain.getArg(0) != 1 || !rankCls.isInstance(original)) {
                    return@intercept original
                }
                runCatching {
                    listCls.getConstructor().newInstance().also {
                        setArguments.invoke(it, android.os.Bundle().apply { putInt(ARG_TAB, 1) })
                    }
                }.onFailure { Trace.log("page1 swap FAIL: $it") }.getOrDefault(original)
            }
            api.hook(getPosition).intercept { chain ->
                if (adapterCls.isInstance(chain.getThisObject()) && !splitEnabled() && tabOf(chain.getArg(0)) == 1) {
                    -2 // POSITION_NONE：让 ViewPager 移除已挂载的第二页。
                } else chain.proceed()
            }
        }
        if (listCls == null) return
        for (m in HostResolvers.listSubmitMethods(cl)) {
            val full = m.declaringClass.superclass?.declaredMethods?.singleOrNull {
                it.parameterCount == 8 && it.returnType == Void.TYPE &&
                    it.parameterTypes.take(7) == m.parameterTypes.toList() &&
                    it.parameterTypes.last() == Boolean::class.javaPrimitiveType
            }
            // 浏览器样式会再次截取每组前 4 条。已下载始终走完整提交，下载中保留原行为。
            val submit = full?.let { api.getInvoker(it).setType(XposedInterface.Invoker.Type.ORIGIN) }
            val differ = if (submit != null) HostResolvers.fieldByType(m.declaringClass, "androidx.recyclerview.widget.d") else null
            api.hook(m).intercept { chain ->
                if (!listCls.isInstance(chain.getArg(0))) return@intercept chain.proceed()
                val args = chain.getArgs().toMutableList()
                val first = args[1] as? List<*> ?: return@intercept chain.proceed()
                val second = args[2] as? List<*> ?: return@intercept chain.proceed()
                if (splitEnabled()) {
                    val tab = tabOf(args[0])
                    val keepDownloading = tab == 0
                    val filtered = ArrayList(trimSection(if (keepDownloading) first else second, sectionTitles(cl)))
                    args[1] = if (keepDownloading) filtered else ArrayList<Any?>()
                    args[2] = if (keepDownloading) ArrayList<Any?>() else filtered
                    if (sectionLogged.compareAndSet(false, true)) {
                        Trace.log("section filter applied: tab=$tab kept=${filtered.size} first=${first.size} second=${second.size}")
                    }
                    if (keepDownloading || submit == null) return@intercept chain.proceed(args.toTypedArray())
                } else {
                    // 合并页保留两个分区和标题，只绕过已下载分区的截断。
                    if (submit == null || second.size <= 4) return@intercept chain.proceed()
                    if (first.size > 4) args[1] = first.subList(0, 4)
                }
                differ?.set(chain.getThisObject(), null)
                submit.invoke(chain.getThisObject(), *(args + true).toTypedArray())
            }
            Trace.log("section filter hook installed (${m.declaringClass.name}.${m.name})")
        }
        val layoutEvent = Class.forName("${ModuleRuntime.UI_PKG}.event.InfoFlowSettingEvent", false, cl)
        val changed = listCls.getDeclaredMethod("onEventMainThread", layoutEvent)
        val resubmit = when (listCls.name) {
            "N0.q" -> "f1"
            "J0.q" -> "X0"
            "I0.o" -> "T0"
            else -> return
        }.let { listCls.getDeclaredMethod(it).apply { isAccessible = true } }
        val getView = listCls.getMethod("getView")
        api.hook(changed).intercept { chain ->
            val result = chain.proceed()
            val page = chain.getThisObject()
            runCatching {
                if (tabOf(page) == 0 && getView.invoke(page) != null) resubmit.invoke(page)
            }.onFailure { Trace.log("refresh download list FAIL: $it") }
            result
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
     * 摘除重复副标题；若展开未生效，保留宿主「查看更多」卡片。
     * 标题声明在模型基类上，沿父类查找。
     */
    private fun trimSection(list: List<*>, sectionTitles: List<String>): List<*> =
        list.filter { item -> item != null && item.stringField("c") !in sectionTitles }

    private fun Any.stringField(name: String): String? = field(name)?.let { f ->
        runCatching { f.get(this) as? String }.getOrNull()
    }

    private fun Any.field(name: String): Field? = generateSequence(javaClass) { it.superclass }
        .mapNotNull { sc -> runCatching { sc.getDeclaredField(name).apply { isAccessible = true } }.getOrNull() }
        .firstOrNull()

    /** 隐藏列表空态里的热榜入口。 */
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

    }
}
