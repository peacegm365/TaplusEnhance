import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// 版本基线：编译脚本读这一行来拼 AlphaN / RCN
val moduleBaseVersion = "1.0.4"

// 由 编译.sh 通过 -P 注入；本地直接 assemble 时回落到基线
val injectedVersionCode = providers.gradleProperty("moduleVersionCode").orNull?.toIntOrNull()
val injectedVersionName = providers.gradleProperty("moduleVersionName").orNull

// Fingerprint the independently reloadable process groups, not APK version/signing metadata.
val reloadSources = fileTree("src/main").matching { exclude("**/taplus-reload.properties") }
val reloadOutput = layout.buildDirectory.dir("generated/reloadResources")
val generateReloadFingerprints = tasks.register("generateReloadFingerprints") {
    inputs.files(reloadSources).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(reloadOutput)
    doLast {
        val base = file("src/main")
        val sources = reloadSources.files.sortedBy { it.relativeTo(base).invariantSeparatorsPath }
        fun fingerprint(include: (String) -> Boolean): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (source in sources) {
                val path = source.relativeTo(base).invariantSeparatorsPath
                if (!include(path)) continue
                digest.update(path.toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                digest.update(MessageDigest.getInstance("SHA-256").digest(source.readBytes()))
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        fun shared(path: String) = path.endsWith("/Config.kt") || path.endsWith("/Reflect.kt") ||
            path.endsWith("/Log.kt") || "/xposed/" in path || "/runtime/" in path ||
            path.startsWith("resources/META-INF/xposed/")
        val meta = reloadOutput.get().file("taplus-reload.properties").asFile
        meta.parentFile.mkdirs()
        meta.writeText(listOf(
            "system=" + fingerprint { shared(it) || it.endsWith("/ScreenHoldHook.kt") ||
                it.endsWith("/CaptureRequest.kt") || it.endsWith("/BackTapHook.kt") || it.endsWith("/HomeGestureHook.kt") },
            "catcher=" + fingerprint { shared(it) || it.endsWith("/CatcherHook.kt") },
            "portal=" + fingerprint { !it.endsWith("/CatcherHook.kt") },
        ).joinToString("\n", postfix = "\n"))
    }
}

tasks.named("preBuild").configure { dependsOn(generateReloadFingerprints) }

android {
    sourceSets.getByName("main").resources.directories.add(reloadOutput.get().asFile.absolutePath)
    namespace = "com.taplus.enhance"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    buildFeatures { buildConfig = true }

    defaultConfig {
        applicationId = "io.github.peacegm365.TaplusEnhance"
        minSdk = 26
        targetSdk = 35
        versionCode = injectedVersionCode ?: 10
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
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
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
        // Miuix's inline navigation APIs are compiled for JVM 21.
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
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
    testImplementation("junit:junit:4.13.2")

    implementation("com.google.zxing:core:3.5.3") // Long-press drag QR decoding

    // Xposed/LSPosed 现代 API，仅编译期，不打包进 APK
    compileOnly("io.github.libxposed:api:102.0.0")

    implementation("com.airbnb.android:lottie:6.6.7")
    val miuixVersion = "0.9.5-rc07"
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-nav-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-material-android:$miuixVersion")
    // APNG needs a frame decoder on hosts where ImageDecoder only exposes the default image.
    implementation("com.github.penfeizhou.android.animation:apng:3.0.5")
    implementation("com.github.penfeizhou.android.animation:awebp:3.0.5")
    // APNGDrawable exposes Animatable2Compat, but frameanimation brings it in only at runtime.
    implementation("androidx.vectordrawable:vectordrawable-animated:1.1.0")
    implementation("io.github.awxkee:avif-coder:3.0.2")
    implementation("io.github.awxkee:jxl-coder:2.6.1")
    implementation("androidx.media3:media3-exoplayer:1.10.1")

    // ComponentActivity 作为 ComposeView 的 LifecycleOwner / SavedStateRegistryOwner
    implementation("androidx.activity:activity-compose:1.13.0")
}
