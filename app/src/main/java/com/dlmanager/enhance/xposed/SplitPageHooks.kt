package com.dlmanager.enhance.xposed

import io.github.libxposed.api.XposedInterface

/**
 * 原生底栏两页拆分（UI 进程）——完全基于原生结构，不注入任何自绘界面。
 *
 * RE 依据（v126.07.02.806006）：
 * - 原生底栏（miuix BottomNavigation，`J0/h.s`，菜单 `bottom_nav_menu` 0x7f0e0000）
 *   两个页签：action_page_4（@string/download=「下载管理」）/ action_page_5（@string/rank=「下载热榜」），
 *   「下载热榜」开启（D0/c.i()）时出现；页面为 ViewPager 双 Fragment：
 *   位置 0 = J0/q（首页混合列表），位置 1 = J0/s（热榜）。
 * - 页签标题：`J0/h.a:[I`（ActionBar 标题数组，i0(I) 取 a[page] setTitle）、
 *   T0/y 的 ActionBar Tab（a$d.setText(I)，平板形态）、底栏菜单 title。
 *
 * 实现：
 * 1. 改名 —— 「下载管理」→「下载中」（@string/download_in_process 0x7f1200f9），
 *    「下载热榜」→「已下载」（@string/download_complete 0x7f1200ec），三处标题全部改写；
 * 2. 拆页 —— 把 ViewPager 位置 1 的 J0/s（热榜）替换为第二个 J0/q（携带 dl_tab=1），
 *    两个 J0/q 各持独立 HomeViewModel（`androidx.lifecycle.H(fragment)`，RE 确认
 *    Fragment 级隔离），提交列表时按 dl_tab 清空另一分区（x$a.a=下载中 / x$a.b=已下载，
 *    观察者桥 `J0/q.n0(q, x$a)` 前置过滤）——「下载中」「已下载」成为两个真正独立的页面。
 */
object SplitPageHooks {
    // zh-CN 资源（各语言皆有对应翻译，跟随系统语言）
    private const val STR_DOWNLOADING = 0x7f1200f9 // download_in_process = 下载中
    private const val STR_DOWNLOADED = 0x7f1200ec // download_complete = 已下载
    private const val STR_TAB_DOWNLOAD = 0x7f1200ea // download = 下载管理
    private const val STR_TAB_RANK = 0x7f12024f // rank = 下载热榜

    private const val ID_PAGE_DOWNLOAD = 0x7f0a005a // action_page_4
    private const val ID_PAGE_RANK = 0x7f0a005b // action_page_5

    /**
     * 「已下载」页签图标名——「任务完成」图标（miuix symbol 确认/完成符号），分 light/dark 变体。
     * 优先 miuix_action_icon_confirm（确认✓），按名在宿主包查找；查不到逐级兜底。
     * 注意：必须用宿主包（com.android.providers.downloads.ui）内已有的 drawable 名，
     * 因为 getIdentifier 以宿主包命名空间解析，插件自身 drawable 查不到（返回 0 → 回退原图标）。
     */
    private const val NAME_ICON_DONE_LIGHT = "miuix_action_icon_confirm_light"
    private const val NAME_ICON_DONE_DARK = "miuix_action_icon_confirm_dark"
    /** 图标名兜底候选（依次尝试，取第一个 getIdentifier != 0 的） */
    private val ICON_DONE_LIGHT_CANDIDATES = listOf(
        "miuix_action_icon_confirm_light",
        "miuix_action_icon_immersion_done_light",
    )
    private val ICON_DONE_DARK_CANDIDATES = listOf(
        "miuix_action_icon_confirm_dark",
        "miuix_action_icon_immersion_done_dark",
    )

    /** 「查看更多」收拢表头卡（RE：K0/b.a==6 → viewholder.e，把 N 项已下载收拢成一张卡） */
    private const val TYPE_COMBINED_HEADER = 6

    /** 重复副标题条：15/14=「下载中」副标题，2=「已下载」副标题（RE：x.smali 中
     *  0x7f1200f9/0x7f1200ec 文案对应 K0/b.a=15/14/2），与 ActionBar 页标题重复，全部摘除 */
    private val SUBTITLE_TYPES = setOf(15, 14, 2)

    /** 要从列表移除的重复/收拢卡：副标题条 + 「查看更多」合并表头卡 */
    private val STRIP_TYPES = SUBTITLE_TYPES + TYPE_COMBINED_HEADER

    /** 合并卡片「查看更多」按钮（RE：download_list_item_combinedownload @id/more_button） */
    private const val ID_MORE_BUTTON = 0x7f0a0291

    private const val J0_H = "J0.h"
    private const val J0_Q = "J0.q"
    private const val J0_S = "J0.s"
    private const val ADAPTER = "J0.h\$b"
    private const val VM_X = "com.android.providers.downloads.ui.viewmodel.x"
    private const val ARG_TAB = "dl_tab"

    fun install(api: XposedInterface, cl: ClassLoader) {
        runCatching { hookTitles(api, cl) }
            .onFailure { Trace.log("SplitPageHooks titles FAIL: $it") }
        runCatching { hookXunleiIcon(api, cl) }
            .onFailure { Trace.log("SplitPageHooks Xunlei icon FAIL: $it") }
        runCatching { hookPageSplit(api, cl) }
            .onFailure { Trace.log("SplitPageHooks split FAIL: $it") }
        runCatching { hookListTrimming(api, cl) }
            .onFailure { Trace.log("SplitPageHooks trimming FAIL: $it") }
        Trace.log("SplitPageHooks installed")
    }

    /** Hide only the host's Xunlei membership icon, not the engine or other toolbar actions. */
    private fun hookXunleiIcon(api: XposedInterface, cl: ClassLoader) {
        val cls = Class.forName(J0_H, false, cl)
        val actionBar = Class.forName("miuix.appcompat.app.ActionBar", false, cl)
        val method = cls.getDeclaredMethod("e0", actionBar).apply { isAccessible = true }
        val icon = cls.getDeclaredField("n").apply { isAccessible = true }
        api.hook(method).intercept { chain ->
            val result = chain.proceed()
            runCatching { (icon.get(chain.getThisObject()) as? android.view.View)?.visibility = android.view.View.GONE }
                .onFailure { Trace.log("hide Xunlei icon FAIL: $it") }
            result
        }
        Trace.log("Xunlei toolbar icon hook installed")
    }

    // ------------------------------------------------------------------
    // 1. 页签/标题改名：下载管理→下载中，下载热榜→已下载
    // ------------------------------------------------------------------
    private fun hookTitles(api: XposedInterface, cl: ClassLoader) {
        // ① ActionBar 标题（J0/h.i0(I) 按 a[page] setTitle）→ 直接改写为目标文案
        val hCls = Class.forName(J0_H, false, cl)
        val i0 = hCls.getDeclaredMethod("i0", Int::class.javaPrimitiveType).apply { isAccessible = true }
        api.hook(i0).intercept { chain ->
            val r = chain.proceed()
            runCatching {
                val h = chain.getThisObject() ?: return@runCatching
                val page = hCls.getDeclaredField("j").apply { isAccessible = true }.getInt(h)
                val ab = hCls.getDeclaredField("l").apply { isAccessible = true }.get(h) ?: return@runCatching
                val label = titleOf(h, if (page == 1) STR_DOWNLOADED else STR_DOWNLOADING)
                ab.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(ab, label)
            }.onFailure { Trace.log("tab title FAIL: $it") }
            r
        }
        Trace.log("tab title hook installed (J0/h.i0)")

        // ② 底栏菜单（bottom_nav_menu）：inflate 后改写两个 item 的标题
        val rename = { menu: Any? -> renameMenuItems(menu) }
        for (clsName in listOf("miuix.navigator.navigation.h", "android.view.MenuInflater")) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val inflate = cls.getDeclaredMethod("inflate", Int::class.javaPrimitiveType, Class.forName("android.view.Menu", false, cl))
                api.hook(inflate).intercept { chain ->
                    val r = chain.proceed()
                    rename(chain.getArg(1))
                    r
                }
                Trace.log("bottom nav menu rename hook installed ($clsName.inflate)")
            }.onFailure { Trace.log("menu inflate hook FAIL ($clsName): $it") }
        }

        // ③ ActionBar Tab（T0/y，平板形态）：setText(I) 后改写
        runCatching {
            val tabCls = Class.forName("androidx.appcompat.app.a\$d", false, cl)
            val setText = tabCls.getDeclaredMethod("setText", Int::class.javaPrimitiveType)
            api.hook(setText).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val id = chain.getArg(0) as Int
                    val mapped = when (id) {
                        STR_TAB_DOWNLOAD -> STR_DOWNLOADING
                        STR_TAB_RANK -> STR_DOWNLOADED
                        else -> 0
                    }
                    if (mapped != 0) {
                        tabCls.getMethod("setText", Int::class.javaPrimitiveType)
                            .invoke(chain.getThisObject(), mapped)
                    }
                }.onFailure { Trace.log("actionbar tab rename FAIL: $it") }
                r
            }
            Trace.log("actionbar tab rename hook installed (a\$d.setText)")
        }.onFailure { Trace.log("actionbar tab hook FAIL: $it") }
    }

    /** 底栏两个页签的标题/图标改写 */
    private fun renameMenuItems(menu: Any?) {
        if (menu == null) return
        runCatching {
            val findItem = menu.javaClass.getMethod("findItem", Int::class.javaPrimitiveType)
            val itemCls = Class.forName("android.view.MenuItem", false, menu.javaClass.classLoader)
            val setTitle = itemCls.getMethod("setTitle", Int::class.javaPrimitiveType)
            val setIcon = itemCls.getMethod("setIcon", Int::class.javaPrimitiveType)
            findItem.invoke(menu, ID_PAGE_DOWNLOAD)?.let { setTitle.invoke(it, STR_DOWNLOADING) }
            findItem.invoke(menu, ID_PAGE_RANK)?.let {
                setTitle.invoke(it, STR_DOWNLOADED)
                // 「已完成」图标 = 模块自带「方框 + ✅」vector（dl_icon_done_light/dark），
                // 与「下载中」的「方框 + 下载箭头」风格统一。模块资源经 createPackageContext 加载。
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
                            .invoke(it, icon)
                    }
                }
            }
        }.onFailure { Trace.log("menu items rename FAIL: $it") }
    }

    /** 按候选名依次 getIdentifier（宿主包命名空间），返回第一个非 0 的资源 ID；全失败返回 0 */
    private fun resolveIconId(resources: Any, primary: String, candidates: List<String>): Int {
        val getIdentifier = resources.javaClass.getMethod(
            "getIdentifier", String::class.java, String::class.java, String::class.java,
        )
        val names = (listOf(primary) + candidates).distinct()
        for (n in names) {
            val id = runCatching {
                getIdentifier.invoke(resources, n, "drawable", ModuleRuntime.UI_PKG) as Int
            }.getOrDefault(0)
            if (id != 0) return id
        }
        return 0
    }

    /** 加载模块自身 drawable（`createPackageContext` 绕过宿主命名空间），失败返回 null */
    private fun loadModuleIcon(ctx: android.content.Context, name: String): android.graphics.drawable.Drawable? = runCatching {
        val modCtx = ctx.createPackageContext(ModuleRuntime.MODULE_PKG, android.content.Context.CONTEXT_IGNORE_SECURITY)
        val id = modCtx.resources.getIdentifier(name, "drawable", ModuleRuntime.MODULE_PKG)
        if (id == 0) null else modCtx.getDrawable(id)
    }.onFailure { Trace.log("loadModuleIcon FAIL: $it") }.getOrNull()
    private fun titleOf(host: Any, resId: Int): CharSequence = runCatching {
        val ctx = host.javaClass.getMethod("getContext").invoke(host) as android.content.Context
        ctx.getText(resId)
    }.getOrDefault("")

    // ------------------------------------------------------------------
    // 2. 双页拆分：位置 1 热榜页 → 第二个 J0/q（已下载），提交时按页过滤分区
    // ------------------------------------------------------------------
    private fun hookPageSplit(api: XposedInterface, cl: ClassLoader) {
        // ① PagerAdapter 注册：位置 1 的 J0/s 替换为 J0/q(dl_tab=1)
        val adapterCls = Class.forName(ADAPTER, false, cl)
        val sCls = Class.forName(J0_S, false, cl)
        val qCls = Class.forName(J0_Q, false, cl)
        val e = adapterCls.getDeclaredMethod("e", Int::class.javaPrimitiveType, Class.forName("androidx.fragment.app.Fragment", false, cl))
            .apply { isAccessible = true }
        api.hook(e).intercept { chain ->
            val r = chain.proceed()
            runCatching {
                val pos = chain.getArg(0) as Int
                val frag = chain.getArg(1) ?: return@runCatching
                if (pos == 1 && sCls.isInstance(frag)) {
                    val list = adapterCls.getDeclaredMethod("d", adapterCls)
                        .apply { isAccessible = true }.invoke(null, chain.getThisObject()) as? MutableList<Any?>
                    val repl = qCls.getConstructor().newInstance()
                    val args = android.os.Bundle().apply { putInt(ARG_TAB, 1) }
                    Class.forName("androidx.fragment.app.Fragment", false, cl)
                        .getMethod("setArguments", android.os.Bundle::class.java).invoke(repl, args)
                    if (list != null && list.size > 1 && list[1] === frag) {
                        list[1] = repl
                        Trace.log("page1 swapped: J0.s -> J0.q(dl_tab=1)")
                    } else {
                        // 兜底：按位置替换失败则整体尝试
                        runCatching {
                            val idx = list?.indexOf(frag) ?: -1
                            if (idx >= 0) list!![idx] = repl
                        }
                        Trace.log("page1 swapped (fallback)")
                    }
                }
            }.onFailure { Trace.log("page1 swap FAIL: $it") }
            r
        }
        Trace.log("page1 swap hook installed (J0/h\$b.e)")

        // ② 列表提交前置过滤：E0(x$a) 是提交入口（内部 X0→adapter.g0 把 a+b 拼成一份）。
        //    按 dl_tab 只处理「另一分区」（清空，保证双页独立）；本页分区只摘除重复
        //    副标题条（a=15/14「下载中」/ a=2「已下载」）与「查看更多」收拢表头卡（a=6），
        //    在 g0 拼接前生效，UI 无需额外刷新。强制展开 = 移除收拢卡后 N 项直接铺开。
        val e0 = qCls.getDeclaredMethod("E0", Class.forName("$VM_X\$a", false, cl))
            .apply { isAccessible = true }
        api.hook(e0).intercept { chain ->
            runCatching {
                val q = chain.getThisObject() ?: return@runCatching
                val data = chain.getArg(0) ?: return@runCatching
                val tab = runCatching {
                    q.javaClass.getMethod("getArguments").invoke(q)
                        ?.let { (it as android.os.Bundle).getInt(ARG_TAB, 0) } ?: 0
                }.getOrDefault(0)
                // dl_tab=0（下载中页）保留 a（下载中）清 b（已下载）；dl_tab=1（已下载页）反之
                val ownField = if (tab == 1) "b" else "a"
                val otherField = if (tab == 1) "a" else "b"
                // 另一分区清空
                runCatching {
                    (data.javaClass.getDeclaredField(otherField)
                        .apply { isAccessible = true }.get(data) as? MutableList<Any?>)?.clear()
                }
                // 本页分区：摘除重复副标题 + 「查看更多」收拢表头（强制展开）
                val own = data.javaClass.getDeclaredField(ownField)
                    .apply { isAccessible = true }.get(data) as? MutableList<Any?>
                if (own != null && own.isNotEmpty()) {
                    val before = own.size
                    own.removeAll { item ->
                        item != null && runCatching {
                            item.javaClass.getField("a").getInt(item) in STRIP_TYPES
                        }.getOrDefault(false)
                    }
                    Trace.log("section filter tab=$tab own=$ownField(${before - own.size} stripped) other=$otherField cleared")
                }
            }.onFailure { Trace.log("section filter FAIL: $it") }
            chain.proceed()
        }
        Trace.log("section filter hook installed (J0/q.E0)")
    }

    // ------------------------------------------------------------------
    // 3. 列表瘦身：热榜入口按钮 / 「查看更多」按钮全部隐藏
    // ------------------------------------------------------------------
    private fun hookListTrimming(api: XposedInterface, cl: ClassLoader) {
        // ① 空态卡片的「下载热榜」按钮（RE：viewholder.k.k() 决定按钮可见性，
        //    k()=false → 按钮 INVISIBLE）：强制不可见，下载中页不出现「下载热榜」
        runCatching {
            val kCls = Class.forName("com.android.providers.downloads.ui.adapter.home.viewholder.k", false, cl)
            val k = kCls.getDeclaredMethod("k").apply { isAccessible = true }
            api.hook(k).intercept { false }
            Trace.log("rank empty-state button hidden (viewholder.k.k)")
        }.onFailure { Trace.log("rank button hook FAIL: $it") }

        // ①b 空态视图「下载热榜」按钮（RE：J0/q.J0() 设 H:TextView(=EmptyStateView 按钮)
        //    的 visibility；条件含 D0/c.i() 恒 true → 恒 VISIBLE）：后置强制 GONE
        runCatching {
            val qC = Class.forName(J0_Q, false, cl)
            val j0 = qC.getDeclaredMethod("J0", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            api.hook(j0).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val q = chain.getThisObject() ?: return@runCatching r
                    val h = qC.getDeclaredField("H").apply { isAccessible = true }.get(q)
                        as? android.view.View
                    h?.visibility = android.view.View.GONE
                }.onFailure { Trace.log("rank button hide FAIL: $it") }
                r
            }
            Trace.log("rank empty-state button hidden (J0/q.J0)")
        }.onFailure { Trace.log("J0 hook FAIL: $it") }

        // ② 已下载合并卡片的「查看更多」（RE：viewholder.e.c 绑定 @id/more_button）：
        //    绑定后置隐藏
        runCatching {
            val pCls = Class.forName("com.android.providers.downloads.ui.adapter.home.viewholder.p", false, cl)
            val bCls = Class.forName("K0.b", false, cl)
            val eCls = Class.forName("com.android.providers.downloads.ui.adapter.home.viewholder.e", false, cl)
            val c = eCls.getDeclaredMethod(
                "c", pCls, Int::class.javaPrimitiveType, bCls,
            ).apply { isAccessible = true }
            api.hook(c).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val holder = chain.getArg(0) ?: return@runCatching
                    val itemView = holder.javaClass.getField("itemView").get(holder) as? android.view.View
                    itemView?.findViewById<android.view.View>(ID_MORE_BUTTON)?.visibility = android.view.View.GONE
                }.onFailure { Trace.log("more button hide FAIL: $it") }
                r
            }
            Trace.log("more button hidden (viewholder.e.c)")
        }.onFailure { Trace.log("more button hook FAIL: $it") }
    }
}