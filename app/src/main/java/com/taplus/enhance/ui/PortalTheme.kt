package com.taplus.enhance.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.taplus.enhance.config.Config
import com.taplus.enhance.xposed.Runtime
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.ThemeController

/** Compose's accessibility delegate resolves state strings using IDs from the module APK. */
internal fun Context.forModuleCompose(): Context {
    // The framework already knows the module APK, even when the host cannot query its package.
    val module = runCatching {
        Runtime.api?.moduleApplicationInfo?.let { packageManager.getResourcesForApplication(it) }
    }.getOrNull() ?: runCatching {
        packageManager.getResourcesForApplication(Config.MODULE)
    }.getOrNull() ?: return this
    return object : ContextWrapper(this) {
        override fun getResources(): Resources = module
    }
}

/** Both the settings content and floating cards must follow the host's night configuration. */
@Composable
internal fun PortalTheme(content: @Composable () -> Unit) {
    val controller = remember { ThemeController(ColorSchemeMode.System) }
    MiuixTheme(controller = controller, content = content)
}
