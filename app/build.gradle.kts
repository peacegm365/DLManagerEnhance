plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.dlmanager.enhance.module"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.peacegm365.dlmanagerenhance"
        minSdk = 26
        targetSdk = 37
        versionCode = 21
        versionName = "1.0.19"
    }

    signingConfigs {
        create("release") {
            storeFile = file("/root/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            // 不开混淆：模块代码大量反射 + Xposed 入口类名由 java_init.list 声明
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    lint {
        // 反射目标是宿主混淆类名（T0/D 等），lint 解析不了会崩，禁用 release lint
        checkReleaseBuilds = false
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE*"
            excludes += "META-INF/NOTICE*"
            excludes += "META-INF/*.kotlin_module"
        }
    }
}

dependencies {
    // Miuix（HyperOS 风格 Compose 组件库）——与 miuix 官方仓库同版本对齐
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.4")
    // 液态玻璃效果（底栏），要求 API 33+，低版本运行时自动回退
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.4")
    implementation("androidx.activity:activity-compose:1.13.0")
    // 与 miuix 0.9.4 构建时相同的 Compose Multiplatform 版本，保证编译期 API 一致
    implementation("org.jetbrains.compose.runtime:runtime:1.12.2")
    implementation("org.jetbrains.compose.foundation:foundation:1.12.2")
    implementation("org.jetbrains.compose.ui:ui:1.12.2")

    // 现代 Xposed API（仅编译期）
    compileOnly("io.github.libxposed:api:102.0.0")

    // DexKit：宿主混淆类/方法运行时解析（native .so 随 AAR 打进模块 jni/ 目录）
    implementation("org.luckypray:dexkit:2.0.6")

    // ===== AB Download Manager 下载引擎（内嵌移植）=====
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    implementation("com.squareup.okio:okio:3.18.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
    implementation("io.arrow-kt:arrow-core:2.2.3")
    implementation("io.arrow-kt:arrow-optics:2.2.3")
    implementation("com.squareup.okhttp3:okhttp-coroutines:5.5.0")
    implementation("co.touchlab:kermit:2.2.0")
    implementation("io.lindstrom:m3u8-parser:0.29")
}