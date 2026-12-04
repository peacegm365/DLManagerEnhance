package com.dlmanager.enhance.xposed

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface

/**
 * BT 任务详情页：修复宿主自身的“上下两张卡未拼合”bug。
 *
 * 宿主实现（126.07 反编译实测）：
 *   `DownloadTaskDetailActivity` 布局 download_task_layout 里自上而下：
 *     [0] item_title_card   背景 card_drawable_bg_top（上半圆角）
 *     [1] decorate_line      装饰横线（通常 gone）
 *     [2] ViewStub → bt_detail_sub_layout  「下载详情 / 文件列表」tab 条（37dp + marginTop 33.6dp）
 *     [3] down_container     weight=1，承载 Fragment
 *   Fragment J0.k  inflate download_task_bottom_layout，里面是 detail_card（下半圆角）
 *     内含「下载状态 / 剩余时间 / 下载速度」，顶部还有一条 iv_cardline 横线。
 *
 *   上卡(上圆角) + 下卡(下圆角) 本应紧贴成一整张圆角卡，但中间的 tab 条把两半撑开，
 *   即便隐藏 tab 按钮，那条占位仍在，于是两卡之间空一大坨——这是宿主自身的 bug。
 *
 * 做法：
 *   1) hook `J(Z)` 强制 true，让页面固定显示「下载详情」卡（去掉两个 tab 的切换）；
 *   2) 页面 inflate 完成后，把标题卡之后、down_container 之前的所有占位 view
 *      （装饰线 + tab 条容器）彻底 GONE 且高度清零，并把详情卡顶部横线清零，
 *      使上下两卡紧贴成一个整体。
 */
object DetailTabHooks {
    private const val DETAIL_ACTIVITY = "com.android.providers.downloads.ui.activity.DownloadTaskDetailActivity"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val actCls = runCatching { Class.forName(DETAIL_ACTIVITY, false, cl) }.getOrNull() ?: run {
            Trace.log("detail tab: activity not found")
            return
        }
        // ① 强制只显示「下载详情」卡（J(true) → J0.k）
        val switch = actCls.declaredMethods.firstOrNull {
            it.name == "J" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Boolean::class.javaPrimitiveType && it.returnType == Void.TYPE
        }?.apply { isAccessible = true }
        if (switch == null) {
            Trace.log("detail tab: J(Z) not resolved")
            return
        }
        api.hook(switch).intercept { chain -> chain.proceed(arrayOf<Any?>(true)) }
        Trace.log("detail tab: force detail card (${actCls.simpleName}.${switch.name})")

        // ② 关键：宿主 y() 会给 down_container(字段 C) 设 topMargin=bt_package_switch_tab_top_margin(33.6dip)，
        //    本意是给「下载详情/文件列表」tab 条留位置。我们已去掉 tab 条，这段 margin 就成了中间的空白行。
        //    hook y()，执行后把 C 的 topMargin 清零，让两卡紧贴成一个整体。
        val fixMargin = actCls.declaredMethods.firstOrNull {
            it.name == "y" && it.parameterTypes.isEmpty() && it.returnType == Void.TYPE
        }?.apply { isAccessible = true }
        if (fixMargin != null) {
            val frameField = runCatching {
                actCls.getDeclaredField("C").apply { isAccessible = true }
            }.getOrNull()
            api.hook(fixMargin).intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val act = chain.getThisObject()
                    val c = frameField?.get(act) as? android.widget.FrameLayout
                    ?: act.javaClass.getDeclaredField("C").apply { isAccessible = true }.get(act) as? android.widget.FrameLayout
                    ?: return@runCatching
                    val lp = c.layoutParams
                    if (lp is android.widget.LinearLayout.LayoutParams && lp.topMargin != 0) {
                        lp.topMargin = 0
                        c.layoutParams = lp
                        Trace.log("detail merge: cleared down_container topMargin")
                    }
                }.onFailure { Trace.log("detail merge: clear margin FAIL", it) }
                r
            }
            Trace.log("detail merge: y() topMargin hook installed")
        } else {
            Trace.log("detail merge: y() not resolved")
        }

        // ③ 合并上下两张卡（兜底：隐藏装饰线/tab 占位/卡片横线）
        val resume = actCls.declaredMethods.firstOrNull {
            it.name == "onResume" && it.parameterTypes.isEmpty()
        }?.apply { isAccessible = true }
        if (resume == null) {
            Trace.log("detail tab: onResume not resolved")
            return
        }
        api.hook(resume).intercept { chain ->
            val r = chain.proceed()
            val act = chain.getThisObject() as? Activity ?: return@intercept r
            // ViewStub / Fragment 在 onResume 之后才 inflate，分多次延迟确保命中
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            for (delay in longArrayOf(0L, 150L, 400L, 800L, 1500L)) {
                h.postDelayed({
                    runCatching { mergeCards(act) }
                        .onFailure { Trace.log("detail merge FAIL", it) }
                }, delay)
            }
            r
        }
        Trace.log("detail merge: installed (${actCls.simpleName}.onResume)")
    }

    /** 把标题卡与详情卡之间的占位全部清零，使两卡拼成一整张卡 */
    private fun mergeCards(act: Activity) {
        val res = act.resources
        val pkg = act.packageName
        val root = act.window?.decorView ?: return
        val downId = res.getIdentifier("down_container", "id", pkg)

        // A) 标题卡之后、down_container 之前的 view（装饰线 + tab 条）彻底移除占位
        val titleId = res.getIdentifier("item_title_card", "id", pkg)
        val titles = ArrayList<View>()
        if (titleId != 0) collectById(root, titleId, titles)
        (titles.firstOrNull()?.parent as? ViewGroup)?.let { p ->
            for (i in 1 until p.childCount) {
                val child = p.getChildAt(i)
                if (downId != 0 && child.id == downId) break
                zeroView(child)
            }
        }

        // 兜底：清掉 down_container 自身的 topMargin（宿主 y() 设的 33.6dip）
        if (downId != 0) {
            val downs = ArrayList<View>()
            collectById(root, downId, downs)
            for (d in downs) {
                val lp = d.layoutParams
                if (lp is ViewGroup.MarginLayoutParams && lp.topMargin != 0) {
                    lp.topMargin = 0
                    d.layoutParams = lp
                }
            }
        }

        // B) 详情卡顶部那条横线（cross line）清零
        val cardId = res.getIdentifier("detail_card", "id", pkg)
        val lineId = res.getIdentifier("iv_cardline", "id", pkg)
        if (cardId != 0 && lineId != 0) {
            val cards = ArrayList<View>()
            collectById(root, cardId, cards)
            for (card in cards) {
                if (card is ViewGroup) {
                    for (i in 0 until card.childCount) {
                        val child = card.getChildAt(i)
                        if (child.id == lineId) zeroView(child)
                    }
                }
            }
        }
    }
private fun zeroView(v: View) {
        v.visibility = View.GONE
        runCatching {
            val lp = v.layoutParams
            if (lp != null) {
                lp.height = 0
                if (lp is ViewGroup.MarginLayoutParams) {
                    lp.topMargin = 0
                    lp.bottomMargin = 0
                }
                v.layoutParams = lp
            }
        }
    }

    private fun collectById(v: View, id: Int, out: MutableList<View>) {
        if (v.id == id) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectById(v.getChildAt(i), id, out)
        }
    }
}