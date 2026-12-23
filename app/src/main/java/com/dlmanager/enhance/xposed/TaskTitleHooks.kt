package com.dlmanager.enhance.xposed

import android.text.TextUtils
import android.view.View
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier

/** Make task-card titles wrap without changing detail-page titles or task data. */
object TaskTitleHooks {
    private const val RECYCLER_VIEW = "androidx.recyclerview.widget.RecyclerView"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val recyclerViewClass = runCatching { Class.forName(RECYCLER_VIEW, false, cl) }
            .getOrElse {
                Trace.log("task title: RecyclerView unavailable: $it")
                return
            }
        val nestedClasses = recyclerViewClass.declaredClasses
        val holderClass = nestedClasses.firstOrNull { candidate ->
            candidate.declaredConstructors.any {
                it.parameterTypes.contentEquals(arrayOf(View::class.java))
            } && candidate.declaredFields.any { View::class.java.isAssignableFrom(it.type) }
        } ?: run {
            Trace.log("task title: RecyclerView holder unavailable")
            return
        }
        val itemViewField = holderClass.declaredFields.firstOrNull { View::class.java.isAssignableFrom(it.type) }
            ?.apply { isAccessible = true } ?: run {
            Trace.log("task title: holder item view unavailable")
            return
        }
        val titleId = HostResolvers.resId(cl, "title", "id")
        if (titleId == 0) {
            Trace.log("task title: title resource unavailable")
            return
        }

        // Resolve bind methods from their holder/int/(payloads) shape instead of nested class names;
        // the host obfuscates RecyclerView's nested Adapter and ViewHolder names.
        val bindMethods = nestedClasses.flatMap { it.declaredMethods.asIterable() }.filter { method ->
            val params = method.parameterTypes
            !Modifier.isAbstract(method.modifiers) && method.returnType == Void.TYPE &&
                params.size in 2..3 && params[0] == holderClass && params[1] == Int::class.javaPrimitiveType &&
                (params.size == 2 || List::class.java.isAssignableFrom(params[2]))
        }.distinctBy { it.toGenericString() }
        if (bindMethods.isEmpty()) {
            Trace.log("task title: RecyclerView bind method unavailable")
            return
        }

        bindMethods.forEach { method ->
            method.isAccessible = true
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                val holder = chain.getArg(0) ?: return@intercept result
                if (!holder.javaClass.name.startsWith("${ModuleRuntime.UI_PKG}.adapter.home.viewholder.")) {
                    return@intercept result
                }
                val itemView = runCatching { itemViewField.get(holder) as? View }.getOrNull()
                    ?: return@intercept result
                val title = itemView.findViewById<View>(titleId) as? TextView ?: return@intercept result
                title.setSingleLine(false)
                title.maxLines = 3
                title.ellipsize = TextUtils.TruncateAt.END
                result
            }
        }
        Trace.log("task title wrapping installed (${bindMethods.size} RecyclerView bind methods)")
    }
}
