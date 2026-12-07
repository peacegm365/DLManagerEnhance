package com.dlmanager.enhance.xposed

import android.os.Process
import android.util.Log
import com.dlmanager.enhance.engine.Bridge
import com.dlmanager.enhance.engine.Settings
import com.dlmanager.enhance.engine.XunleiHooks
import com.dlmanager.enhance.module.BuildConfig
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/** LSPosed Modern API 102；仅安装在下载管理 UI 和 provider。 */
class ModuleEntry : XposedModule() {
    private val hosts = linkedMapOf<String, Pair<ClassLoader, List<String>>>()

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log("loaded process=${param.processName}")
    }

    @Synchronized
    override fun onPackageReady(param: PackageReadyParam) {
        val pkg = param.packageName
        if (pkg != ModuleRuntime.UI_PKG && pkg != ModuleRuntime.PROVIDER_PKG) return
        val info = param.applicationInfo
        register(pkg, param.classLoader, listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty())
    }

    @Synchronized
    override fun onHotReloading(param: HotReloadingParam): Boolean {
        if (hosts.isEmpty()) return false
        // Keep only platform containers and host objects across module class loaders.
        param.setSavedInstanceState(hosts.map { (pkg, host) ->
            arrayOf<Any>(pkg, host.first, host.second.toTypedArray())
        }.toTypedArray())
        if (ModuleRuntime.PROVIDER_PKG in hosts && !Bridge.stopForReload()) {
            log("reload deferred: restart DownloadProvider if the native engine has been loaded, or retry after tasks stop")
            return false
        }
        return true
    }

    @Synchronized
    override fun onHotReloaded(param: HotReloadedParam) {
        super.onHotReloaded(param)
        when (val saved = param.savedInstanceState) {
            is Array<*> -> for (item in saved) {
                val host = item as? Array<*> ?: continue
                val pkg = host.getOrNull(0) as? String ?: continue
                val cl = host.getOrNull(1) as? ClassLoader ?: continue
                val paths = (host.getOrNull(2) as? Array<*>)?.filterIsInstance<String>().orEmpty()
                register(pkg, cl, paths)
            }
        }
        // Older builds handed over Kotlin Pair objects from an incompatible loader.
        if (hosts.isEmpty()) {
            val pkg = when (param.processName) {
                "android.process.media" -> ModuleRuntime.PROVIDER_PKG
                "android.process.mediaUI" -> ModuleRuntime.UI_PKG
                else -> return
            }
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? android.app.Application ?: return
            if (app.packageName != pkg) return
            val info = app.applicationInfo
            register(pkg, app.classLoader, listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty())
        }
        log("reloaded process=${param.processName} scopes=${hosts.keys}")
    }

    private fun register(pkg: String, cl: ClassLoader, apkPaths: List<String>) {
        if (hosts.putIfAbsent(pkg, cl to apkPaths) != null) return
        ModuleRuntime.init(this)
        log("register scope=$pkg")
        when (pkg) {
            ModuleRuntime.PROVIDER_PKG -> {
                install("settings bridge") { Settings.installProviderBridge(this, cl) }
                install("engine hooks") { XunleiHooks.install(this, cl) }
                install("BtEnqueueFix") { BtEnqueueFix.install(this, cl) }
            }
            ModuleRuntime.UI_PKG -> {
                HostResolvers.init(apkPaths)
                install("SettingsHooks") { SettingsHooks.install(this, cl) }
                install("SplitPageHooks") { SplitPageHooks.install(this, cl) }
                install("TaskDetailHooks") { TaskDetailHooks.install(this, cl) }
                install("NewDownloadHooks") { NewDownloadHooks.install(this, cl) }
                install("LocalNameHooks") { LocalNameHooks.install(this, cl) }
                install("BtEnqueueDiag") { BtEnqueueDiag.install(this, cl) }
                install("BtOpenHooks") { BtOpenHooks.install(this, cl) }
                install("DetailTabHooks") { DetailTabHooks.install(this, cl) }
            }
        }
    }

    private inline fun install(name: String, body: () -> Unit) {
        try {
            body()
        } catch (t: Throwable) {
            Log.e(ModuleRuntime.TAG, "$name failed", t)
        }
    }

    private fun log(message: String) {
        Log.i(ModuleRuntime.TAG, "v${BuildConfig.VERSION_NAME} pid=${Process.myPid()} loader=$classLoaderId $message")
    }

    private val classLoaderId get() = javaClass.classLoader?.toString()
}
