package com.dlmanager.enhance.xposed

import android.content.Context
import com.dlmanager.enhance.engine.Settings
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Modifier

/** Optionally suppresses the host Xiaomi Market update reminder. */
object UpdateReminderHooks {
    private const val AGENT = "com.market.sdk.XiaomiUpdateAgent"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val agent = runCatching { Class.forName(AGENT, false, cl) }.getOrElse {
            Trace.log("update reminder: XiaomiUpdateAgent unavailable: $it")
            return
        }
        val methods = agent.declaredMethods.filter { method ->
            method.name == "update" && Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.any { Context::class.java.isAssignableFrom(it) }
        }
        if (methods.isEmpty()) {
            Trace.log("update reminder: update method unavailable")
            return
        }
        methods.forEach { method ->
            method.isAccessible = true
            api.hook(method).intercept { chain ->
                if (runCatching { Settings.load().blockUpdateReminder }.getOrDefault(true)) {
                    Trace.log("blocked host update reminder (${method.parameterTypes.joinToString { it.simpleName }})")
                    null
                } else {
                    chain.proceed()
                }
            }
        }
        Trace.log("update reminder hook installed (${methods.size} methods)")
    }
}
