package com.taplus.enhance.xposed

import android.util.Log
import com.taplus.enhance.config.Config
import com.taplus.enhance.hooks.AnalyticsHook
import com.taplus.enhance.hooks.BlacklistHook
import com.taplus.enhance.hooks.BubbleIcon
import com.taplus.enhance.hooks.CopyDirectBubbleHook
import com.taplus.enhance.hooks.NerReplayHook
import com.taplus.enhance.hooks.CatcherHook
import com.taplus.enhance.hooks.CtaHook
import com.taplus.enhance.hooks.DevModeHook
import com.taplus.enhance.hooks.InvokeHook
import com.taplus.enhance.hooks.MediaCaptureHook
import com.taplus.enhance.hooks.OcrFallbackHook
import com.taplus.enhance.hooks.PopupHook
import com.taplus.enhance.hooks.PresentationHook
import com.taplus.enhance.hooks.ServiceGuardHook
import com.taplus.enhance.hooks.SettingsHook
import com.taplus.enhance.hooks.ScreenHoldHook
import com.taplus.enhance.hooks.ScreenHoldReceiver
import com.taplus.enhance.hooks.ShareHook
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

/** 静态作用域：传送门、抓取服务与系统框架；不加载到第三方应用。 */
class ModuleEntry : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        Log.i(Config.TAG, "module loaded, process=${param.processName}")
        if (param.isSystemServer) {
            Thread.currentThread().contextClassLoader?.let(::installScreenHold)
        }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        installScreenHold(param.classLoader)
    }

    private fun installScreenHold(loader: ClassLoader) {
        runCatching { ScreenHoldHook.install(this, loader) }
            .onFailure { Log.e(Config.TAG, "system screen hold unavailable", it) }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (param.packageName != Config.HOST) return
        Runtime.api = this
        Runtime.app = Runtime.currentApplication()
        Runtime.app?.let { L.bind(it); MediaCaptureHook.register(it) }
        runCatching { DevModeHook.install(this, param.defaultClassLoader) }
            .onFailure { Log.e(Config.TAG, "early hook failed", it) }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName != Config.HOST && param.packageName != Config.CATCHER) return
        val cl = param.classLoader
        Runtime.api = this
        Runtime.app = Runtime.currentApplication() ?: Runtime.app
        if (param.packageName == Config.HOST) Runtime.app?.let { MediaCaptureHook.register(it) }
        Runtime.app?.let { L.bind(it) }
        val install: List<Pair<String, (XposedInterface, ClassLoader) -> Unit>> =
            if (param.packageName == Config.CATCHER) {
                listOf("Catcher" to { a, l -> CatcherHook.install(a, l) })
            } else {
                listOf(
                    "Presentation" to { a, l -> PresentationHook.install(a, l) },
                    "Invoke" to { a, l -> InvokeHook.install(a, l) },
                    "Blacklist" to { a, l -> BlacklistHook.install(a, l) },
                    "ServiceGuard" to { a, l -> ServiceGuardHook.install(a, l) },
                    "Cta" to { a, l -> CtaHook.install(a, l) },
                    "Analytics" to { a, l -> AnalyticsHook.install(a, l) },
                    "Share" to { a, l -> ShareHook.install(a, l) },
                    "Settings" to { a, l -> SettingsHook.install(a, l) },
                    "DevMode" to { a, l -> DevModeHook.install(a, l) },
                    "OcrFallback" to { a, l -> OcrFallbackHook.install(a, l) },
                    "ScreenHold" to { a, l -> ScreenHoldReceiver.install(a, l) },
                    "Popup" to { a, l -> PopupHook.install(a, l) },
                    "NerReplay" to { a, l -> NerReplayHook.install(a, l) },
                    "BubbleIcon" to { a, l -> BubbleIcon.install(a, l) },
                    "CopyDirectBubble" to { a, l -> CopyDirectBubbleHook.install(a, l) },
                )
            }
        for ((name, fn) in install) {
            runCatching { fn(this, cl) }.onFailure { Log.e(Config.TAG, "hook $name failed", it) }
        }
        Log.i(Config.TAG, "hooks dispatched for ${param.packageName}")
    }
}