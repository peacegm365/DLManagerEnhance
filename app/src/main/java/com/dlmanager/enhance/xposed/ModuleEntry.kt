package com.dlmanager.enhance.xposed

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/**
 * LSPosed 现代 API 入口（libxposed API 102）。
 * 静态作用域：com.android.providers.downloads.ui / com.android.providers.downloads
 */
class ModuleEntry : XposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        Log.i(ModuleRuntime.TAG, "onModuleLoaded process=${param.processName} systemServer=${param.isSystemServer}")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val pkg = param.packageName
        if (pkg != ModuleRuntime.UI_PKG && pkg != ModuleRuntime.PROVIDER_PKG) return
        ModuleRuntime.init(this)
        val cl = param.classLoader
        if (pkg == ModuleRuntime.PROVIDER_PKG) {
            try {
                com.dlmanager.enhance.abdm.AbdmSettings.installProviderBridge(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "ABDM settings bridge failed", t)
            }
        }
        Log.i(ModuleRuntime.TAG, "onPackageReady $pkg loader=$cl")

        // 仅 UI 进程安装界面改造 hooks
        if (pkg == ModuleRuntime.UI_PKG) {
            // 混淆类解析（DexKit）：宿主 base APK + split APK
            HostResolvers.init(apkPathsOf(param))
            try {
                SettingsHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "SettingsHooks failed", t)
            }
            try {
                SplitPageHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "SplitPageHooks failed", t)
            }
            try {
                TaskDetailHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "TaskDetailHooks failed", t)
            }
            try {
                NewDownloadHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "NewDownloadHooks failed", t)
            }
            try {
                LocalNameHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "LocalNameHooks failed", t)
            }
        }

        // provider 进程：把迅雷下载引擎换成 AB Download Manager
        if (pkg == ModuleRuntime.PROVIDER_PKG) {
            try {
                com.dlmanager.enhance.abdm.XunleiHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "XunleiHooks(ABDM) failed", t)
            }
        }
    }

    /** base APK + split APK 路径（DexKit 需要全部 dex；任一失败不影响其余解析） */
    private fun apkPathsOf(param: PackageReadyParam): List<String> {
        val info = runCatching { param.applicationInfo }.getOrNull() ?: return emptyList()
        return buildList {
            info.sourceDir?.let { add(it) }
            info.splitSourceDirs?.filterNotNull()?.let { addAll(it) }
        }
    }
}