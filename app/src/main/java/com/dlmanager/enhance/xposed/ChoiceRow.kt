package com.dlmanager.enhance.xposed

import android.view.View
import android.content.Context
import android.widget.RelativeLayout
import android.widget.FrameLayout
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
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

internal object ChoiceRow {
    private const val CUSTOM_LABEL = "自定义"
    private const val CUSTOM_PREVIEW_MS = 250L

    private class Model(
        val option: Options.Option, val choices: List<Pair<String, String>>, current: String,
        val customKey: String?, savedCustom: String,
    ) {
        private val presetIndex = choices.indexOfFirst { it.first == current }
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
                        runCatching { editCustom(view.context, cl, activate = true) }.onFailure {
                            previewCustom = false
                            showSaveFailure(view.context, option.name, it)
                        }
                    }
                }, CUSTOM_PREVIEW_MS)
            } else {
                saveSelection(index)
            }
        }

        fun editCustom(context: Context, cl: ClassLoader, activate: Boolean = false) {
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
    private const val MARKER = "dlmen.inline.choice"

    fun bind(pref: Any, option: Options.Option, current: String, choices: List<Pair<String, String>>, customKey: String?, custom: String) {
        models[pref] = Model(option, choices, current, customKey, custom)
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val method = HostResolvers.preferenceClass(cl).getDeclaredMethod("onBindViewHolder", HostResolvers.preferenceViewHolderClass(cl))
        api.hook(method).intercept { chain ->
            val row = runCatching {
                val holder = chain.getArg(0)
                holder?.javaClass?.getField("itemView")?.get(holder) as? View
            }.onFailure { Trace.log("inline choice holder lookup failed", it) }.getOrNull()
            runCatching {
                val previous = row?.findViewWithTag<FrameLayout>(MARKER)
                if (previous != null) {
                    try {
                        (previous.getChildAt(0) as? ComposeView)?.disposeComposition()
                    } finally {
                        (previous.parent as? android.view.ViewGroup)?.removeView(previous)
                        arrow(row)?.visibility = View.VISIBLE
                    }
                }
            }.onFailure { Trace.log("inline choice cleanup failed", it) }
            val result = chain.proceed()
            runCatching {
                val model = models[chain.getThisObject()] ?: return@runCatching
                if (row != null) render(row, model, cl)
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

    private fun render(row: View, model: Model, cl: ClassLoader) {
        val title = row.findViewById<View>(android.R.id.title) ?: return
        val parent = title.parent as? RelativeLayout ?: error("Native title container missing")
        val owner = object : SavedStateRegistryOwner {
            override val lifecycle = LifecycleRegistry(this)
            private val controller = SavedStateRegistryController.create(this)
            override val savedStateRegistry get() = controller.savedStateRegistry
            init {
                controller.performAttach()
                controller.performRestore(null)
                lifecycle.currentState = Lifecycle.State.CREATED
            }
        }
        val view = ComposeView(row.context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                val dark = isSystemInDarkTheme()
                MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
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
                                runCatching { model.select(index, this@apply, cl) }.onFailure {
                                    showSaveFailure(row.context, model.option.name, it)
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
                                            runCatching { model.editCustom(row.context, cl) }.onFailure {
                                                showSaveFailure(row.context, model.option.name, it)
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
        }
        // The host window has no lifecycle owner from the module classloader.
        // Supply an explicit recomposer before the child attaches to that window.
        val wrapper = object : FrameLayout(row.context) {
            private var scope: CoroutineScope? = null
            private var recomposer: Recomposer? = null
            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                val context = AndroidUiDispatcher.CurrentThread
                val runner = CoroutineScope(context)
                val composition = Recomposer(context)
                scope = runner
                recomposer = composition
                view.setParentCompositionContext(composition)
                owner.lifecycle.currentState = Lifecycle.State.RESUMED
                runner.launch { composition.runRecomposeAndApplyChanges() }
            }
            override fun onDetachedFromWindow() {
                view.disposeComposition()
                recomposer?.cancel()
                scope?.cancel()
                recomposer = null
                scope = null
                owner.lifecycle.currentState = Lifecycle.State.CREATED
                super.onDetachedFromWindow()
            }
        }.apply {
            tag = MARKER
            addView(view, FrameLayout.LayoutParams(-1, -2))
        }
        val params = RelativeLayout.LayoutParams(-1, -2).apply {
            addRule(RelativeLayout.BELOW, android.R.id.title)
            addRule(RelativeLayout.ALIGN_START, android.R.id.title)
            topMargin = (8 * row.resources.displayMetrics.density).toInt()
        }
        arrow(row)?.visibility = View.GONE
        parent.addView(wrapper, params)
        row.isClickable = false
    }
}
