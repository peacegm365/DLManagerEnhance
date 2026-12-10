package com.dlmanager.enhance.xposed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.RelativeLayout
import android.widget.FrameLayout
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ViewCompositionStrategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import android.widget.Toast
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.dlmanager.enhance.engine.Options
import com.dlmanager.enhance.engine.Settings
import io.github.libxposed.api.XposedInterface
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Settings as SettingsIcon
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRowDefaults
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import java.util.WeakHashMap

/**
 * 标题下方的 Miuix 分段选择行（UI 与 2.0.1 发布版完全相同：GlassSegmentedTabRow + 齿轮叠层）。
 *
 * 与 2.0.1 的区别只在“什么时候创建组合”：
 * - 组合按 **选项** 建一次，并在页面构建时（[bind]）就挂进一个 0 尺寸的预热宿主跑完首帧，
 *   和宿主自己的控件一样，滑到该行时不需要再新建任何组合 —— 这是卡顿的根因；
 * - 组合策略为 [ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed]，
 *   在预热宿主与真实行之间搬运不会销毁组合；
 * - 点击仍由 Compose 的 GlassSegmentedTabRow 处理，和 2.0.1 一致。
 */
internal object ChoiceRow {
    private const val CUSTOM_LABEL = "自定义"
    private const val CUSTOM_PREVIEW_MS = 250L
    private const val MARKER = "dlmen.inline.choice"

    private class Model(
        val option: Options.Option, val choices: List<Pair<String, String>>, current: String,
        val customKey: String?, savedCustom: String, val cl: ClassLoader,
    ) {
        val presetIndex = choices.indexOfFirst { it.first == current }
        val customIndex = choices.size
        var custom = if (customKey != null && presetIndex < 0 && current.isNotBlank()) current else savedCustom
            private set
        var selected by mutableIntStateOf(when {
            presetIndex >= 0 -> presetIndex
            customKey != null && current.isNotBlank() -> customIndex
            else -> choices.indexOfFirst { it.first == option.default }.coerceAtLeast(0)
        })
            private set
        var previewCustom by mutableStateOf(false)
            private set
        val displayedSelection get() = if (previewCustom) customIndex else selected
        val labels = choices.map { it.second } + if (customKey == null) emptyList() else listOf(CUSTOM_LABEL)

        fun saveSelection(index: Int) {
            val value = if (index == customIndex) custom else choices[index].first
            Settings.update {
                it[option.name] = value
                if (customKey != null && custom.isNotBlank()) it[customKey] = custom
            }
            selected = index
        }

        fun select(index: Int, view: View, cl: ClassLoader) {
            if (previewCustom || index == selected) return
            if (index == customIndex && custom.isBlank()) {
                // Let the Miuix indicator move before showing the dialog, without saving the selection.
                previewCustom = true
                view.postDelayed({
                    if (!view.isAttachedToWindow) {
                        previewCustom = false
                    } else {
                        runCatching { editCustom(view.context, this.cl, activate = true) }.onFailure {
                            previewCustom = false
                            showSaveFailure(view.context, option.name, it)
                        }
                    }
                }, CUSTOM_PREVIEW_MS)
            } else {
                saveSelection(index)
            }
        }

        fun editCustom(context: Context, cl: ClassLoader = this.cl, activate: Boolean = false) {
            if (previewCustom && !activate) return
            val key = checkNotNull(customKey)
            SettingsHooks.showTextInput(
                context, cl, "自定义${option.title}", custom, "语言或轨道 ID",
                onDismiss = { if (activate) previewCustom = false },
            ) { value ->
                require(value.isNotBlank() && choices.none { it.first == value }) { "请输入语言或轨道 ID" }
                val applyNow = activate || selected == customIndex
                Settings.update {
                    it[key] = value
                    if (applyNow) it[option.name] = value
                }
                custom = value
                if (applyNow) selected = customIndex
            }
        }
    }

    private val models = WeakHashMap<Any, Model>()
    /** 每个选项一份常驻组合（预热后复用），不随条目回收销毁 */
    private val holders = WeakHashMap<Model, Holder>()
    /** 预热宿主：附着在窗口上的 0 尺寸容器，让组合在页面构建阶段就跑完首帧 */
    private var preloadHost: FrameLayout? = null
    private var preloadActivity: Activity? = null

    /**
     * 进程级共享 Recomposer。
     *
     * 每个组合各建一个 Recomposer 都要在主线程构造并启动一条重组协程，
     * 首次挂载时会卡 30ms 以上。Compose 的常规做法是同一窗口内的多个 root
     * 共享一个 Recomposer，这里照做：整个进程只建一次。
     */
    private var sharedRecomposer: Recomposer? = null

    private fun sharedRecomposer(): Recomposer {
        sharedRecomposer?.let { return it }
        val dispatcher = AndroidUiDispatcher.CurrentThread
        return Recomposer(dispatcher).also {
            sharedRecomposer = it
            CoroutineScope(dispatcher).launch { it.runRecomposeAndApplyChanges() }
        }
    }

    fun bind(
        pref: Any, option: Options.Option, current: String, choices: List<Pair<String, String>>,
        customKey: String?, custom: String, context: Context, cl: ClassLoader,
    ) {
        val model = Model(option, choices, current, customKey, custom, cl)
        models[pref] = model
        // 页面构建阶段就把组合建好并跑完首帧，滑到该行时不再有创建开销
        holders[model] = Holder(context, model).also { prewarm(it) }
    }

    private class Holder(val context: Context, val model: Model) {
        private class ChoiceOwner : SavedStateRegistryOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
            private val controller = SavedStateRegistryController.create(this)
            override val savedStateRegistry get() = controller.savedStateRegistry
            init {
                controller.performAttach()
                controller.performRestore(null)
                registry.currentState = Lifecycle.State.CREATED
            }
        }

        val owner = ChoiceOwner()

        val compose = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            // 搬动父容器不销毁组合；只有宿主窗口销毁才释放
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setParentCompositionContext(sharedRecomposer())
            setContent {
                val dark = isSystemInDarkTheme()
                MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
                    SegmentedRowContent(model, this@apply)
                }
            }
        }
    }

    /** 预热：把组合放进窗口内的 0 尺寸宿主，立即完成首次组合与测量 */
    private fun prewarm(holder: Holder) {
        val activity = holder.context.findActivity() ?: return
        if (preloadActivity !== activity || preloadHost?.isAttachedToWindow != true) {
            val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            val host = FrameLayout(activity)
            // 参与测量但不显示：0×0 尺寸，不影响页面布局
            root.addView(host, FrameLayout.LayoutParams(0, 0))
            preloadHost = host
            preloadActivity = activity
        }
        val host = preloadHost ?: return
        if (holder.compose.parent !== host) {
            (holder.compose.parent as? ViewGroup)?.removeView(holder.compose)
            host.addView(holder.compose, FrameLayout.LayoutParams(-1, -2))
        }
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val method = HostResolvers.preferenceClass(cl).getDeclaredMethod("onBindViewHolder", HostResolvers.preferenceViewHolderClass(cl))
        api.hook(method).intercept { chain ->
            val row = runCatching {
                val holder = chain.getArg(0)
                holder?.javaClass?.getField("itemView")?.get(holder) as? View
            }.onFailure { Trace.log("inline choice holder lookup failed", it) }.getOrNull()
            val result = chain.proceed()
            runCatching {
                if (row == null) return@runCatching
                val model = models[chain.getThisObject()]
                val wrapper = row.findViewWithTag<FrameLayout>(MARKER)
                if (model == null) {
                    // 这一行被回收去放普通条目了：把组合挪回预热宿主，行内容器移除
                    wrapper?.let { w ->
                        (w.getChildAt(0) as? View)?.let { c ->
                            holders.values.firstOrNull { it.compose === c }?.let { prewarm(it) }
                        }
                        (w.parent as? ViewGroup)?.removeView(w)
                    }
                    arrow(row)?.visibility = View.VISIBLE
                    return@runCatching
                }
                val holder = holders[model] ?: return@runCatching
                val title = row.findViewById<View>(android.R.id.title) ?: return@runCatching
                val parent = title.parent as? RelativeLayout ?: error("Native title container missing")
                if (wrapper == null || wrapper.parent !== parent) {
                    val w = wrapper ?: FrameLayout(row.context).apply { tag = MARKER }
                    (w.parent as? ViewGroup)?.removeView(w)
                    val params = RelativeLayout.LayoutParams(-1, -2).apply {
                        addRule(RelativeLayout.BELOW, android.R.id.title)
                        addRule(RelativeLayout.ALIGN_START, android.R.id.title)
                        topMargin = (8 * row.resources.displayMetrics.density).toInt()
                    }
                    parent.addView(w, params)
                    if (holder.compose.parent !== w) {
                        (holder.compose.parent as? ViewGroup)?.removeView(holder.compose)
                        w.addView(holder.compose, FrameLayout.LayoutParams(-1, -2))
                    }
                }
                arrow(row)?.visibility = View.GONE
                row.isClickable = false
            }.onFailure { Trace.log("inline choice bind failed", it) }
            result
        }
    }

    private fun showSaveFailure(context: Context, option: String, error: Throwable) {
        Trace.log("choice save failed: $option", error)
        Toast.makeText(context, "保存失败", Toast.LENGTH_SHORT).show()
    }

    private fun arrow(row: View): View? {
        val id = row.resources.getIdentifier("arrow_right", "id", row.context.packageName)
        return if (id != 0) row.findViewById(id) else null
    }

    private fun Context.findActivity(): Activity? {
        var current: Context? = this
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }

    @Composable
    private fun SegmentedRowContent(model: Model, view: ComposeView) {
        val dark = isSystemInDarkTheme()
        Box {
            GlassSegmentedTabRow(
                tabs = model.labels, selectedIndex = model.displayedSelection,
                backdrop = rememberLayerBackdrop(),
                // This inline row has no backdrop to refract. Draw only the solid fills.
                surfaceAlpha = 0f,
                shadow = null,
                trackColor = if (dark) Color(0xFF292929) else Color(0xFFF0F0F0),
                indicatorColor = if (dark) Color(0xFF474747) else Color(0xFFD9D9D9),
                stroke = GlassSegmentedTabRowDefaults.stroke().copy(width = 0.dp),
                onSelect = { index ->
                    runCatching { model.select(index, view, model.cl) }.onFailure {
                        showSaveFailure(view.context, model.option.name, it)
                    }
                }, modifier = Modifier.fillMaxWidth(),
            )
            if (model.customKey != null) {
                // Match the segmented row's equal-width cells without replacing its gestures.
                val styles = MiuixTheme.textStyles
                val style = if (model.displayedSelection == model.customIndex) styles.subtitle else styles.body2
                val labelWidth = rememberTextMeasurer().measure(CUSTOM_LABEL, style).size.width
                val labelHalfWidth = with(LocalDensity.current) { labelWidth.toDp() / 2 }
                Row(
                    Modifier.matchParentSize().padding(horizontal = GlassSegmentedTabRowDefaults.TrackPadding),
                    horizontalArrangement = Arrangement.spacedBy(GlassSegmentedTabRowDefaults.TabGap),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(model.customIndex) { Box(Modifier.weight(1f)) }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        IconButton(
                            modifier = Modifier.offset(x = -labelHalfWidth - 12.dp).size(32.dp),
                            onClick = {
                                runCatching { model.editCustom(view.context) }.onFailure {
                                    showSaveFailure(view.context, model.option.name, it)
                                }
                            },
                        ) {
                            Icon(
                                MiuixIcons.SettingsIcon,
                                contentDescription = "编辑${model.option.title}的自定义值",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
