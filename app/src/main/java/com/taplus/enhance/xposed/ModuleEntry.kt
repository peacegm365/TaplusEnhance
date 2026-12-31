package com.taplus.enhance.xposed

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.taplus.enhance.ocr.PPOcrEngine
import com.taplus.enhance.copydirect.RuleRepository
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import com.taplus.enhance.config.Config
import com.taplus.enhance.hooks.HomeGestureHook
import com.taplus.enhance.hooks.BackTapHook
import com.taplus.enhance.hooks.AnalyticsHook
import com.taplus.enhance.hooks.BlacklistHook
import com.taplus.enhance.hooks.BubbleIcon
import com.taplus.enhance.hooks.BubbleGlassHook
import com.taplus.enhance.hooks.CopyDirectBubbleHook
import com.taplus.enhance.hooks.NerReplayHook
import com.taplus.enhance.hooks.CatcherHook
import com.taplus.enhance.hooks.CtaHook
import com.taplus.enhance.hooks.InvokeHook
import com.taplus.enhance.hooks.MediaCaptureHook
import com.taplus.enhance.hooks.OcrFallbackHook
import com.taplus.enhance.hooks.PortalStorageHook
import com.taplus.enhance.hooks.PopupHook
import com.taplus.enhance.hooks.PowerLayoutHook
import com.taplus.enhance.hooks.PresentationHook
import com.taplus.enhance.hooks.ServiceGuardHook
import com.taplus.enhance.hooks.SettingsHook
import com.taplus.enhance.hooks.ScreenHoldHook
import com.taplus.enhance.hooks.ScreenHoldReceiver
import com.taplus.enhance.hooks.ViewGifCapture
import com.taplus.enhance.util.L
import com.taplus.enhance.runtime.Runtime
import com.taplus.enhance.runtime.HostWorkers
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam

/** 静态作用域：传送门、抓取服务、系统功能组件与系统框架；不加载到第三方应用。 */
class ModuleEntry : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        ownFingerprints // Capture the running generation before its APK is replaced.
        Log.i(Config.TAG, "module loaded, process=${param.processName}")
        if (param.isSystemServer) {
            Thread.currentThread().contextClassLoader?.let(::installSystemHooks)
        }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        installSystemHooks(param.classLoader)
    }

    @Volatile private var hostLoader: ClassLoader? = null
    @Volatile private var catcherLoader: ClassLoader? = null

    private val ownFingerprints by lazy {
        javaClass.getResourceAsStream("/taplus-reload.properties")?.use { stream ->
            java.util.Properties().apply { load(stream) }
        }
    }

    private fun unchanged(ctx: android.content.Context?, keys: List<String>): Boolean = runCatching {
        val current = ownFingerprints ?: return false
        val path = ctx?.packageManager?.getApplicationInfo(Config.MODULE, 0)?.sourceDir
            ?: return false
        java.util.zip.ZipFile(path).use { apk ->
            val entry = apk.getEntry("taplus-reload.properties") ?: return false
            val installed = java.util.Properties().apply { apk.getInputStream(entry).use { load(it) } }
            keys.all { key -> current.getProperty(key)?.let { it == installed.getProperty(key) } == true }
        }
    }.getOrDefault(false)

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val wms = ScreenHoldHook.currentWindowManager()
        val host = hostLoader
        val catcher = catcherLoader
        if (wms == null && host == null && catcher == null) return false
        val groups = listOfNotNull(wms?.let { "system" }, host?.let { "portal" }, catcher?.let { "catcher" })
        // The fingerprint check only reads the installed APK, so it must not wait for the
        // target's main thread: a busy main thread would time out and be reported as failure.
        if (unchanged(Runtime.ctx() ?: wms?.let(ScreenHoldHook::contextOf), groups)) {
            // API 102 treats a declined reload as failed; do not replace unchanged hooks.
            log(Log.INFO, Config.TAG, "unchanged reload groups: $groups; skipping hot reload")
            return false
        }
        return onMainThread { reloadModified(wms, host, catcher, param) }
    }

    private fun reloadModified(
        wms: Any?, host: ClassLoader?, catcher: ClassLoader?, param: HotReloadingParam,
    ): Boolean {
        var restartPortal = false
        if (host != null) {
            // A live sheet, a settings page, or running host work cannot be handed over.
            // Restart the portal instead of leaving this generation half retired.
            if (com.taplus.enhance.hooks.PortalEntry.hasLivePage()) return false
            val reason = PopupHook.reloadBlockReason(host)
                ?: when {
                    OcrFallbackHook.hasPendingReset() -> "OCR reset is still pending"
                    !PPOcrEngine.freezeNativeLoad() -> "PP-OCR JNI is loaded"
                    !HostWorkers.retireIfIdle() -> "portal background work is still running"
                    else -> null
                }
            if (reason != null) {
                Log.i(Config.TAG, "hot reload will restart the portal: $reason")
                restartPortal = true
            } else {
                PPOcrEngine.resumeNativeLoad()
            }
            Runtime.retired = true
            PopupHook.retire()
            OcrFallbackHook.retire()
            CopyDirectBubbleHook.retire()
            RuleRepository.retire()
            com.taplus.enhance.update.UpdateMonitor.retire()
            MediaCaptureHook.unregister()
        }
        Config.retireObservers()
        if (wms != null) ScreenHoldHook.retire()
        param.setSavedInstanceState(arrayOf(wms, host, catcher, false, restartPortal))
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        val saved = param.savedInstanceState
        // Alpha242 handed over the WMS object directly.
        val state = saved as? Array<*>
        val wms = if (state != null) state.getOrNull(0) else saved.takeIf { param.isSystemServer }
        val host = state?.getOrNull(1) as? ClassLoader
        val catcher = state?.getOrNull(2) as? ClassLoader
        val restartPortal = state?.getOrNull(4) == true
        ownFingerprints
        val install: () -> Unit = {
            check(wms != null || host != null || catcher != null) { "missing reload target" }
            super.onHotReloaded(param)
            if (wms != null) {
                ScreenHoldHook.install(this, requireNotNull(wms.javaClass.classLoader), wms)
                BackTapHook.installSystem(this, requireNotNull(wms.javaClass.classLoader))
                PowerLayoutHook.installSystem(this, requireNotNull(wms.javaClass.classLoader))
                HomeGestureHook.installSystem(this, requireNotNull(wms.javaClass.classLoader))
                check(ScreenHoldHook.currentWindowManager() === wms) { "system pointer observer was not restored" }
            }
            host?.let { installPackage(Config.HOST, it, reloading = true) }
            catcher?.let {
                installPackage(Config.CATCHER, it, reloading = true)
                CatcherHook.refreshInjectedPages(it)
            }
            if (host != null) Runtime.app?.let(InvokeHook::restoreAfterReload)
            log(Log.INFO, Config.TAG, "hot reloaded ${param.processName}, removed ${param.oldHookHandles.size} old hooks")
            if (host != null && restartPortal) restartPortal()
        }
        check(onMainThread(install)) { "main thread unavailable for hot reload" }
    }

    /**
     * The portal process keeps the PP-OCR JNI of the old generation, so the new hooks
     * cannot use OCR there. Ending the process lets the system start it again with the
     * newly installed code; the next long press brings it back.
     */
    private fun restartPortal() {
        Log.i(Config.TAG, "restarting the portal process to load the new module code")
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
        }, 500)
    }

    private fun onMainThread(action: () -> Unit): Boolean {
        val main = Handler(Looper.getMainLooper())
        if (Looper.myLooper() === main.looper) {
            action()
            return true
        }
        val started = CountDownLatch(1)
        val admission = java.util.concurrent.atomic.AtomicBoolean()
        val task = FutureTask(action)
        if (!main.post {
                if (admission.compareAndSet(false, true)) {
                    started.countDown()
                    task.run()
                }
            }) return false
        // Time out only before mutation begins; never report rejection while cleanup runs.
        if (!started.await(2, TimeUnit.SECONDS) && admission.compareAndSet(false, true)) return false
        task.get()
        return true
    }

    private fun installSystemHooks(loader: ClassLoader) {
        runCatching { ScreenHoldHook.install(this, loader) }
            .onFailure { Log.e(Config.TAG, "system screen hold unavailable", it) }
        runCatching { BackTapHook.installSystem(this, loader) }
            .onFailure { Log.e(Config.TAG, "system back tap unavailable", it) }
        runCatching { HomeGestureHook.installSystem(this, loader) }
            .onFailure { Log.e(Config.TAG, "home gesture dispatch unavailable", it) }
        runCatching { PowerLayoutHook.installSystem(this, loader) }
            .onFailure { Log.e(Config.TAG, "power shortcut unavailable", it) }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (param.packageName != Config.HOST) return
        Runtime.api = this
        Runtime.app = Runtime.currentApplication()
        Runtime.app?.let {
            L.bind(it)
            if (Config.addonAvailable()) MediaCaptureHook.register(it)
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.packageName == BackTapHook.SETTINGS_PACKAGE) {
            Runtime.api = this
            runCatching { BackTapHook.installSettings(this, param.classLoader) }
                .onFailure { Log.e(Config.TAG, "back tap settings unavailable", it) }
            runCatching { PowerLayoutHook.installSettings(this, param.classLoader) }
                .onFailure { Log.e(Config.TAG, "power shortcut settings unavailable", it) }
            return
        }
        if (param.packageName != Config.HOST && param.packageName != Config.CATCHER) return
        installPackage(param.packageName, param.classLoader)
    }

    private fun installPackage(packageName: String, cl: ClassLoader, reloading: Boolean = false) {
        Runtime.api = this
        Runtime.app = Runtime.currentApplication() ?: Runtime.app
        if (packageName == Config.HOST) {
            if (reloading) checkNotNull(Runtime.app) { "portal application is unavailable" }
            if (Config.addonAvailable()) Runtime.app?.let { MediaCaptureHook.register(it, strict = reloading) }
        }
        Runtime.app?.let { L.bind(it) }
        if (packageName == Config.HOST) Runtime.app?.let(Config::syncNativeHold)
        val install: List<Pair<String, (XposedInterface, ClassLoader) -> Unit>> =
            if (packageName == Config.CATCHER) {
                listOf("Catcher" to { a, l -> CatcherHook.install(a, l) })
            } else {
                listOf(
                    "Presentation" to { a, l -> PresentationHook.install(a, l) },
                    "Invoke" to { a, l -> InvokeHook.install(a, l) },
                    "Blacklist" to { a, l -> BlacklistHook.install(a, l) },
                    "ServiceGuard" to { a, l -> ServiceGuardHook.install(a, l) },
                    "Cta" to { a, l -> CtaHook.install(a, l) },
                    "Analytics" to { a, l -> AnalyticsHook.install(a, l) },
                    "PortalEntry" to { a, l -> com.taplus.enhance.hooks.PortalEntry.install(a, l) },
                    "Clipboard" to { a, l -> SettingsHook.installClipboardEditor(a, l) },
                    "OcrFallback" to { a, l -> OcrFallbackHook.install(a, l) },
                    "ScreenHold" to { a, l -> ScreenHoldReceiver.install(a, l) },
                    "PortalStorage" to { a, l -> PortalStorageHook.install(a, l) },
                    "MediaCapture" to { a, l -> if (Config.addonAvailable()) MediaCaptureHook.install(a, l) },
                    "Popup" to { a, l -> PopupHook.install(a, l) },
                    "ViewGif" to { a, l -> ViewGifCapture.install(a, l) },
                    "NerReplay" to { a, l -> NerReplayHook.install(a, l) },
                    "BubbleIcon" to { a, l -> BubbleIcon.install(a, l) },
                    "BubbleGlass" to { a, l -> BubbleGlassHook.install(a, l) },
                    "CopyDirectBubble" to { a, l -> CopyDirectBubbleHook.install(a, l) },
                )
            }
        var failure: Throwable? = null
        for ((name, fn) in install) {
            runCatching { fn(this, cl) }.onFailure {
                Log.e(Config.TAG, "hook $name failed", it)
                if (failure == null) failure = it
            }
        }
        if (packageName == Config.HOST) hostLoader = cl else catcherLoader = cl
        Log.i(Config.TAG, "hooks dispatched for $packageName")
        if (reloading) failure?.let { throw IllegalStateException("hook installation failed for $packageName", it) }
    }
}
