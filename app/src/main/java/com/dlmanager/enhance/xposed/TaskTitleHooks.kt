package com.dlmanager.enhance.xposed

import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.dlmanager.enhance.engine.Settings
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Make the actual download-list filename views wrap without touching detail-page titles. */
object TaskTitleHooks {
    private var titleLines: Int? = null
    private val titles = WeakHashMap<TextView, Unit>()

    internal fun updateLines(lines: Int) {
        titleLines = lines
        titles.keys.toList().forEach { configure(it, lines) }
    }

    private fun configure(title: TextView, lines: Int) {
        val single = lines == 1
        title.setSingleLine(single)
        title.maxLines = lines
        title.ellipsize = if (single) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
        if (!single) {
            val cl = title.context.classLoader
            adjustVerticalLayout(title, HostResolvers.resId(cl, "ll_title", "id"),
                HostResolvers.resId(cl, "ll_size_status", "id"))
        }
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        // Application is not ready at hook installation. Resolve IDs on the first list bind.
        val titleIds by lazy {
            listOf("downloading_title", "downloaded_title")
                .map { HostResolvers.resId(cl, it, "id") }.filter { it != 0 }
        }
        fun hookBind(method: Method) {
            val itemView = method.parameterTypes[0].getField("itemView")
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                val view = itemView.get(chain.getArg(0)) as View
                for (id in titleIds) {
                    val title = view.findViewById<View>(id) as? TextView ?: continue
                    val lines = titleLines ?: Settings.load().multilineTaskTitleLines.also { titleLines = it }
                    if (titles.put(title, Unit) == null || title.maxLines != lines) configure(title, lines)
                }
                result
            }
        }

        val pkg = ModuleRuntime.UI_PKG
        runCatching {
            val adapter = Class.forName("$pkg.activity.CompletedDownloadActivity\$e", false, cl)
            val holder = Class.forName("$pkg.activity.CompletedDownloadActivity\$f", false, cl)
            // JADX merges the typed method (w) with the erased onBindViewHolder bridge.
            hookBind(adapter.declaredMethods.single {
                it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(holder, Integer.TYPE))
            })
        }.onFailure { Log.w(ModuleRuntime.TAG, "task title completed bind unavailable", it) }
        runCatching {
            val holder = Class.forName("$pkg.adapter.home.viewholder.j", false, cl)
            hookBind(holder.getDeclaredMethod("c", holder.superclass, Integer.TYPE, Class.forName("O0.b", false, cl)))
        }.onFailure { Log.w(ModuleRuntime.TAG, "task title home bind unavailable", it) }
    }

    private fun adjustVerticalLayout(title: TextView, llTitleId: Int, sizeStatusId: Int) {
        val parent = title.parent as? ViewGroup ?: return
        if (llTitleId != 0 && parent.id == llTitleId) {
            if (hasConstraint(parent.layoutParams)) {
                unsetConstraint(parent.layoutParams, "bottomToBottom")
                parent.requestLayout()
            }
            if (sizeStatusId != 0) {
                parent.parent?.let { (it as? View)?.findViewById<View>(sizeStatusId) }
                    ?.layoutParams?.let { lp ->
                        setConstraint(lp, "topToBottom", parent.id)
                        unsetConstraint(lp, "topToTop")
                    }
            }
        } else if (hasConstraint(parent.layoutParams)) {
            unsetConstraint(parent.layoutParams, "bottomToBottom")
            if (sizeStatusId != 0) {
                parent.parent?.let { (it as? View)?.findViewById<View>(sizeStatusId) }
                    ?.layoutParams?.let { lp ->
                        setConstraint(lp, "topToBottom", title.id)
                        unsetConstraint(lp, "topToTop")
                    }
            }
            parent.requestLayout()
        }
    }

    private fun hasConstraint(layoutParams: Any): Boolean =
        layoutParams.javaClass.name == "androidx.constraintlayout.widget.ConstraintLayout\$LayoutParams" ||
            runCatching { layoutParams.javaClass.getField("bottomToBottom") }.isSuccess

    private fun field(layoutParams: Any, name: String): Field? =
        runCatching { layoutParams.javaClass.getField(name) }
            .recoverCatching { layoutParams.javaClass.getDeclaredField(name).apply { isAccessible = true } }
            .getOrNull()

    private fun setConstraint(layoutParams: Any, name: String, value: Int) {
        runCatching { field(layoutParams, name)?.setInt(layoutParams, value) }
    }

    private fun unsetConstraint(layoutParams: Any, name: String) = setConstraint(layoutParams, name, -1)
}
