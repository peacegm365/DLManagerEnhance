package com.dlmanager.enhance.xposed

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.Bundle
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

/** 原样保留 Miuix 分段控件；预加载和组合的生命周期限定在设置页。 */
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

        fun select(index: Int, view: View, dialogContext: Context) {
            if (previewCustom || index == selected) return
            if (index == customIndex && custom.isBlank()) {
                // Let the Miuix indicator move before showing the dialog, without saving the selection.
                previewCustom = true
                view.postDelayed({
                    if (!view.isAttachedToWindow) {
                        previewCustom = false
                    } else {
                        runCatching { editCustom(dialogContext, activate = true) }.onFailure {
                            previewCustom = false
                            showSaveFailure(dialogContext, option.name, it)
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

    private val pages = mutableMapOf<Activity, Page>()
    private val holders = WeakHashMap<Any, Holder>()

    private class Page(private val activity: Activity) : Application.ActivityLifecycleCallbacks {
        private val dispatcher = AndroidUiDispatcher.CurrentThread
        val recomposer = Recomposer(dispatcher)
        private val runner = CoroutineScope(dispatcher).launch { recomposer.runRecomposeAndApplyChanges() }
        val preferences = mutableSetOf<Any>()
        private val host = FrameLayout(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        init {
            activity.application.registerActivityLifecycleCallbacks(this)
        }

        fun prewarm(view: ComposeView) {
            val root = activity.findViewById<View>(android.R.id.content) as? FrameLayout ?: return
            if (host.parent == null) root.addView(host, FrameLayout.LayoutParams(0, 0))
            host.addView(view, FrameLayout.LayoutParams(-1, -2))
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (activity !== this.activity) return
            activity.application.unregisterActivityLifecycleCallbacks(this)
            pages.remove(activity)
            preferences.forEach { holders.remove(it)?.dispose() }
            preferences.clear()
            (host.parent as? ViewGroup)?.removeView(host)
            recomposer.cancel()
            runner.cancel()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    }

    fun bind(
        pref: Any, option: Options.Option, current: String, choices: List<Pair<String, String>>,
        customKey: String?, custom: String, context: Context, cl: ClassLoader, activity: Activity,
    ) {
        val model = Model(option, choices, current, customKey, custom, cl)
        // onCreatePreferences 与 onStart 都会重建设置项，同一个 preference 不再创建第二个控件。
        holders[pref]?.let {
            it.model = model
            return
        }
        val page = pages.getOrPut(activity) { Page(activity) }
        val holder = Holder(context, model, page.recomposer)
        holders[pref] = holder
        page.preferences.add(pref)
        page.prewarm(holder.compose)
    }

    private class Holder(context: Context, model: Model, recomposer: Recomposer) {
        // Compose's accessibility delegate reads its generated IDs through View.resources.
        // Give only the Compose subtree module resources; keep the host's window/theme for dialogs.
        private val composeContext = object : ContextWrapper(context) {
            private val moduleResources = context.packageManager
                .getResourcesForApplication(ModuleRuntime.api.moduleApplicationInfo)

            override fun getResources(): Resources = moduleResources
        }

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

        private val owner = ChoiceOwner()
        var model by mutableStateOf(model)

        val compose = ComposeView(composeContext).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            // RecyclerView 回收或换绑不销毁组合，设置页退出时统一释放。
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner.registry))
            setParentCompositionContext(recomposer)
            setContent {
                val dark = isSystemInDarkTheme()
                MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
                    SegmentedRowContent(this@Holder.model, this@apply, context)
                }
            }
        }

        fun dispose() {
            owner.registry.currentState = Lifecycle.State.DESTROYED
            compose.disposeComposition()
            (compose.parent as? ViewGroup)?.removeView(compose)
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
                val holder = holders[chain.getThisObject()]
                val wrapper = row.findViewWithTag<FrameLayout>(MARKER)
                if (holder == null) {
                    if (wrapper != null) {
                        wrapper.removeAllViews()
                        (wrapper.parent as? ViewGroup)?.removeView(wrapper)
                        arrow(row)?.visibility = View.VISIBLE
                    }
                    return@runCatching
                }
                val title = row.findViewById<View>(android.R.id.title) ?: return@runCatching
                val parent = title.parent as? RelativeLayout ?: error("Native title container missing")
                val w = wrapper ?: FrameLayout(row.context).apply { tag = MARKER }
                if (w.parent !== parent) {
                    (w.parent as? ViewGroup)?.removeView(w)
                    val params = RelativeLayout.LayoutParams(-1, -2).apply {
                        addRule(RelativeLayout.BELOW, android.R.id.title)
                        addRule(RelativeLayout.ALIGN_START, android.R.id.title)
                        topMargin = (8 * row.resources.displayMetrics.density).toInt()
                    }
                    parent.addView(w, params)
                }
                if (holder.compose.parent !== w) {
                    w.removeAllViews()
                    (holder.compose.parent as? ViewGroup)?.removeView(holder.compose)
                    w.addView(holder.compose, FrameLayout.LayoutParams(-1, -2))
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

    @Composable
    private fun SegmentedRowContent(model: Model, view: ComposeView, dialogContext: Context) {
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
                    runCatching { model.select(index, view, dialogContext) }.onFailure {
                        showSaveFailure(dialogContext, model.option.name, it)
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
                                runCatching { model.editCustom(dialogContext) }.onFailure {
                                    showSaveFailure(dialogContext, model.option.name, it)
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
