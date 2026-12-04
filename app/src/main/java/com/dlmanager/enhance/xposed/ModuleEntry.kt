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
            // 种子入队失败诊断（不改行为，只补日志）
            try {
                BtEnqueueDiag.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "BtEnqueueDiag failed", t)
            }
            // 已下载的 .torrent 直接进「选择子文件下载」页，不弹第三方应用选择器
            try {
                BtOpenHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "BtOpenHooks failed", t)
            }
            // 任务详情页：去掉「下载详情 / 文件列表」两个页签，只留子文件列表
            try {
                DetailTabHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "DetailTabHooks failed", t)
            }
            // BT 子文件分组：已停用。
            // 原因：子文件是 bt_detail 的行，不是独立下载任务，没有 downloads._id。
            // 强行把它们做成主列表卡片会导致点击后查不到任务（提示“任务已删除”），
            // 且无法区分“已勾选下载”与“未勾选”的子文件。宿主原生的详情页选择方式才是正确的。
            // 如需该视觉，需要先为每个子文件创建真实的下载任务，属于产品级改动。
        }

        // provider 进程：把迅雷下载引擎换成 AB Download Manager
        if (pkg == ModuleRuntime.PROVIDER_PKG) {
            try {
                com.dlmanager.enhance.abdm.XunleiHooks.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "XunleiHooks(ABDM) failed", t)
            }
            // BT 入队被 provider 列白名单拒绝（UI/provider 版本不匹配时必现）
            try {
                BtEnqueueFix.install(this, cl)
            } catch (t: Throwable) {
                Log.e(ModuleRuntime.TAG, "BtEnqueueFix failed", t)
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