# R8 rules for the module APK.
# Keep the Xposed/LSPosed entry named in META-INF/xposed/java_init.list. Its
# callback methods and the hook registration lambdas are the composition root.
-keep class com.taplus.enhance.xposed.ModuleEntry { *; }
-dontwarn io.github.libxposed.**

# Manifest components are resolved by Android from AndroidManifest.xml.
-keep class com.taplus.enhance.storage.HomeGestureProvider { *; }
-keep class com.taplus.enhance.storage.ShareCacheProvider { *; }
-keep class com.taplus.enhance.storage.SharedFileProvider { *; }
-keep class com.taplus.enhance.accessibility.TextCaptureService { *; }
-keep class com.taplus.enhance.ui.ScreenSelectionActivity { *; }
-keep class com.taplus.enhance.ui.MediaShareActivity { *; }

# libtaplus_ocr.so exports Java_com_taplus_enhance_ocr_PPOcrEngine_* JNI symbols.
# Keep the class name and native method names; other members may still shrink.
-keep class com.taplus.enhance.ocr.PPOcrEngine {
    native <methods>;
}

# Classes copied into the re-packed AES client and also invoked there by name
# (Entry, ClientHealth, PickedMedia, LayoutCapture, BallTouch, ...). Keep the
# complete package so reflection and direct calls from the external DEX agree.
-keep class com.taplus.inject.** { *; }
-dontwarn com.taplus.inject.**

# Host classes are looked up by name at runtime. They are intentionally absent
# from the APK, so do not turn those dynamic probes into build failures.
-dontwarn com.miui.**
-dontwarn miui.**
-dontwarn com.xiaomi.**
-dontwarn com.airbnb.**
-dontwarn androidx.media3.**
