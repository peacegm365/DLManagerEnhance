plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.dlmanager.enhance.module"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "io.github.peacegm365.dlmanagerenhance"
        minSdk = 26
        targetSdk = 37
        versionCode = 37
        versionName = "2.0.12"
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
        // 反射目标是宿主混淆类名，lint 解析不了会崩，禁用 release lint
        checkReleaseBuilds = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The JNI script builds the upstream library outside Gradle. Package that
    // directory explicitly for native releases; plain builds retain the fallback.
    providers.gradleProperty("aria2JniLibs").orNull?.let {
        val libs = file(it)
        check(libs.resolve("arm64-v8a/libdlmen_aria2.so").isFile) { "Missing built aria2-next JNI library: $libs" }
        sourceSets.getByName("main").jniLibs.srcDir(libs)
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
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
    // Miuix（HyperOS 风格 Compose 组件库）
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-rc02")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.compose.runtime:runtime:1.12.2")
    implementation("org.jetbrains.compose.foundation:foundation:1.12.2")
    implementation("org.jetbrains.compose.ui:ui:1.12.2")

    // 现代 Xposed API（仅编译期）
    compileOnly("io.github.libxposed:api:102.0.0")

    // DexKit：宿主混淆类/方法运行时解析
    implementation("org.luckypray:dexkit:2.0.6")

    // 下载引擎：HTTP 分段并发 + 协程调度
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    implementation("com.squareup.okio:okio:3.18.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}