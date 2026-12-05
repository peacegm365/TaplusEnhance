plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 版本基线：编译脚本读这一行来拼 AlphaN / RCN
val moduleBaseVersion = "1.0.0"

// 由 编译.sh 通过 -P 注入；本地直接 assemble 时回落到基线
val injectedVersionCode = providers.gradleProperty("moduleVersionCode").orNull?.toIntOrNull()
val injectedVersionName = providers.gradleProperty("moduleVersionName").orNull

android {
    namespace = "com.taplus.enhance"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.peacegm365.TaplusEnhance"
        minSdk = 26
        targetSdk = 35
        versionCode = injectedVersionCode ?: 1
        versionName = injectedVersionName ?: "$moduleBaseVersion-alpha"
        // PP-OCRv5 ships an arm64-only native library; other ABIs use the system engine.
        ndk {
            abiFilters += "arm64-v8a"
        }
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
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    lint {
        checkReleaseBuilds = false
    }

    // PP-OCRv5 recognition; the native library ships inside the module APK.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    ndkVersion = "30.0.16138531"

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
    // Xposed/LSPosed 现代 API，仅编译期，不打包进 APK
    compileOnly("io.github.libxposed:api:102.0.0")

    // Compose + MIUIX（自建弹窗 UI）—— 只用 miuix 自带的缓存完整依赖链
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-rc02")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc02")
    // ComponentActivity 作为 ComposeView 的 LifecycleOwner / SavedStateRegistryOwner
    implementation("androidx.activity:activity-compose:1.13.0")
}