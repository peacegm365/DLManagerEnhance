package com.dlmanager.enhance.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface

/** 模块静态上下文：保存框架接口，供 Hook 使用。 */
object ModuleRuntime {
    const val TAG = "DLManagerEnhance"
    const val UI_PKG = "com.android.providers.downloads.ui"
    const val PROVIDER_PKG = "com.android.providers.downloads"
    /** 模块自身包名（用于 createPackageContext 加载模块资源） */
    const val MODULE_PKG = "io.github.peacegm365.dlmanagerenhance"

    @Volatile
    lateinit var api: XposedInterface

    fun init(api: XposedInterface) {
        this.api = api
    }
}