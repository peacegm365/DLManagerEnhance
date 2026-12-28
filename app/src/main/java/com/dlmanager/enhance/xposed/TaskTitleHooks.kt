package com.dlmanager.enhance.xposed

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field

/** Make the actual download-list filename views wrap without touching detail-page titles. */
object TaskTitleHooks {
    private const val RECYCLER_VIEW = "androidx.recyclerview.widget.RecyclerView"
    private const val ADAPTER = "$RECYCLER_VIEW\$h"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val ids = listOf("downloading_title", "downloaded_title")
            .mapNotNull { name -> HostResolvers.resId(cl, name, "id").takeIf { it != 0 } }
            .toSet()
        if (ids.isEmpty()) {
            Trace.log("task title: download title resources unavailable")
            return
        }
        val llTitleId = HostResolvers.resId(cl, "ll_title", "id")
        val sizeStatusId = HostResolvers.resId(cl, "ll_size_status", "id")

        fun configure(view: View?) {
            val title = view as? TextView ?: return
            if (title.id !in ids) return
            title.setSingleLine(false)
            title.maxLines = 3
            title.ellipsize = TextUtils.TruncateAt.END
            title.setHorizontallyScrolling(false)
            adjustVerticalLayout(title, llTitleId, sizeStatusId)
        }

        // The host layouts declare these TextViews as singleLine=true. Binding code may
        // also skip setText when the value did not change, so cover both paths.
        val textViewSetters = TextView::class.java.declaredMethods.filter { method ->
            method.name == "setText" && method.parameterTypes.isNotEmpty()
        }
        textViewSetters.forEach { method ->
            method.isAccessible = true
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                configure(chain.getThisObject() as? View)
                result
            }
        }

        // Re-apply after every RecyclerView bind, including the completed-download
        // screen, where setText can be short-circuited by the host adapter.
        runCatching {
            val adapter = Class.forName(ADAPTER, false, cl)
            val holder = Class.forName("$RECYCLER_VIEW\$E", false, cl)
            val bind = adapter.getDeclaredMethod("bindViewHolder", holder, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val itemView = holder.getDeclaredField("itemView").apply { isAccessible = true }
            api.hook(bind).intercept { chain ->
                val result = chain.proceed()
                val view = runCatching { itemView.get(chain.getArg(0)) as? View }.getOrNull()
                ids.forEach { id -> configure(view?.findViewById(id)) }
                result
            }
            Trace.log("task title wrapping installed (${textViewSetters.size} TextView setters + RecyclerView bind)")
        }.onFailure {
            Trace.log("task title RecyclerView bind hook unavailable: $it")
            Trace.log("task title wrapping installed (${textViewSetters.size} TextView setters)")
        }
    }

    private fun adjustVerticalLayout(title: TextView, llTitleId: Int, sizeStatusId: Int) {
        val parent = title.parent as? ViewGroup ?: return
        if (llTitleId != 0 && parent.id == llTitleId) {
            // download_list_item_vertical: the title row itself is constrained to the icon.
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
            // downloaded_list_item_vertical: title itself is constrained to the icon.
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
