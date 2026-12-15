package com.taplus.enhance.hooks

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.PointF
import android.os.UserManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.taplus.enhance.accessibility.CaptureRequest
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Default-display observer; can cancel an app's qualified long-press stream. */
internal object ScreenHoldHook {
    const val ACTION = "com.taplus.enhance.SCREEN_HOLD"
    const val SERVICE = "com.miui.contentextension.services.TextContentExtensionService"
    const val K_ENABLED = "content_catcher_network_enabled_content_extension"
    private var hooked = false
    @Volatile private var retired = false
    @Volatile private var windowManager: Any? = null
    private var detach: (() -> Unit)? = null

    fun currentWindowManager(): Any? = windowManager

    fun contextOf(wms: Any): Context? = wms.fieldDeep("mContext")?.get(wms) as? Context

    // Stop callbacks before unregistering; reset runs on the pointer dispatcher's looper.
    fun retire() {
        retired = true
        detach?.invoke()
        detach = null
        windowManager = null
    }

    @Synchronized
    fun install(api: XposedInterface, cl: ClassLoader, existingWms: Any? = null) {
        if (hooked) return
        val wms = cl.cls("com.android.server.wm.WindowManagerService") ?: return
        val display = cl.cls("com.android.server.wm.DisplayContent") ?: return
        val window = cl.cls("com.android.server.wm.WindowState") ?: return
        val activity = cl.cls("com.android.server.wm.ActivityRecord") ?: return
        val listener = cl.cls("android.view.WindowManagerPolicyConstants\$PointerEventListener") ?: return
        val register = wms.method("registerPointerEventListener", listener, INT) ?: return
        val unregister = wms.method("unregisterPointerEventListener", listener, INT) ?: return
        val ready = wms.method("systemReady") ?: return
        val focus = wms.method("updateFocusedWindowLocked", INT, BOOL) ?: return
        val lock = wms.field("mGlobalLock") ?: return
        val context = wms.field("mContext") ?: return
        val user = wms.field("mCurrentUserId") ?: return
        val getDisplay = wms.method("getDefaultDisplayContentLocked") ?: return
        val hit = display.method("getTouchableWinAtPointLocked", Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!) ?: return
        val secure = window.method("isSecureLocked") ?: return
        val record = window.field("mActivityRecord") ?: return
        val component = activity.field("mActivityComponent") ?: return
        val uid = window.field("mOwnerUid") ?: return
        val userOf = UserHandle::class.java.getMethod("of", INT)
        val userId = UserHandle::class.java.getMethod("getUserId", INT)
        val start = Context::class.java.getMethod("startServiceAsUser", Intent::class.java, UserHandle::class.java)
        val main = Handler(Looper.getMainLooper())
        val inputHandler = cl.cls("com.android.server.UiThread")?.method("getHandler")?.invoke(null) as? Handler ?: return
        val bootProperty = cl.cls("android.os.SystemProperties")?.method("getBoolean", String::class.java, BOOL) ?: return
        val triedFocus = AtomicBoolean()
        var installed = false

        fun attach(self: Any) {
            if (installed || retired) return
            runCatching {
                val ctx = context.get(self) as Context
                val keys = requireNotNull(ctx.getSystemService(KeyguardManager::class.java))
                val power = requireNotNull(ctx.getSystemService(PowerManager::class.java))
                val users = requireNotNull(ctx.getSystemService(UserManager::class.java))
                fun usable() = !retired && bootProperty.invoke(null, "sys.boot_completed", false) == true &&
                    users.isUserUnlocked && power.isInteractive && !keys.isKeyguardLocked
                val globalLock = requireNotNull(lock.get(self))
                fun canCapture(app: ComponentName): Boolean {
                    val info = ctx.packageManager.getActivityInfo(app, PackageManager.GET_META_DATA)
                    return info.metaData?.getBoolean("catcher_not_fetch") != true
                }
                var monitor: GestureMonitor? = null // Access only on inputHandler.
                fun targetAt(x: Float, y: Float): Target? =
                    if (!usable()) null else synchronized(globalLock) {
                        val dc = getDisplay.invoke(self) ?: return@synchronized null
                        val win = hit.invoke(dc, x, y) ?: return@synchronized null
                        if (secure.invoke(win) != false) return@synchronized null
                        val app = record.get(win)?.let { component.get(it) } as? ComponentName ?: return@synchronized null
                        val currentUser = user.getInt(self)
                        if (currentUser != 0 || userId.invoke(null, uid.getInt(win)) != currentUser) return@synchronized null
                        val inputToken = win.fieldDeep("mInputChannelToken")?.get(win) as? IBinder ?: return@synchronized null
                        Target(win, app, currentUser, inputToken)
                    }
                val observer = Observer(ctx, inputHandler, ::usable, target = ::targetAt, canSuppress = { monitor != null }, suppress = { hold ->
                    if (canCapture(hold.target.app) && usable() && monitor != null) {
                        monitor!!.takeOver()
                        true
                    } else false
                }, resume = { hold ->
                    if (!usable()) false else synchronized(globalLock) {
                        val token = hold.target.window.fieldDeep("mInputChannelToken")?.get(hold.target.window) as? IBinder
                        token != null && token === hold.target.inputToken && monitor?.transferTo?.invoke(token) == true
                    }
                }, send = { hold ->
                    if (canCapture(hold.target.app)) {
                        val intent = Intent(ACTION).setClassName(Config.HOST, SERVICE)
                            .putExtra("target", hold.target.app).putExtra("at", SystemClock.uptimeMillis())
                            .putExtra("x", hold.x).putExtra("y", hold.y)
                        hold.second?.let { intent.putExtra("x2", it.x).putExtra("y2", it.y) }
                        start.invoke(ctx, intent, userOf.invoke(null, hold.target.user)) == ComponentName(Config.HOST, SERVICE)
                    } else false
                })
                val proxy = Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { selfProxy, method, args ->
                    when (method.name) {
                        "onPointerEvent" -> { if (!retired) (args?.firstOrNull() as? MotionEvent)?.let(observer::event); null }
                        "equals" -> selfProxy === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(selfProxy)
                        "toString" -> "TaplusEnhance screen hold observer"
                        else -> null
                    }
                }
                register.invoke(self, proxy, 0)
                val resolver = ctx.contentResolver
                // Native empty picks do not necessarily pass through the hold observer.
                // Recheck both touch points against the same non-secure app window.
                val gate = if (android.os.Build.VERSION.SDK_INT >= 34) CaptureRequest.gate { app, points ->
                    val first = targetAt(points.first().x, points.first().y)
                    first?.app == app && (points.size == 1 || targetAt(points[1].x, points[1].y) == first) &&
                        Settings.System.getInt(resolver, K_ENABLED, 0) == 1 &&
                        observer.allowed(app.packageName) && canCapture(app)
                } else null
                fun refreshMonitor() {
                    if (retired) return
                    observer.reset()
                    val enabled = usable() && Config.globalString(ctx, Config.SUPPRESS_APP_HOLD) == "true"
                    if (enabled && monitor == null) {
                        val candidate = runCatching { attachGestureMonitor(cl, wms, self, listener, proxy) }
                            .onFailure { api.log(Log.WARN, "ScreenHold", "gesture suppression unavailable", it) }.getOrNull()
                        if (candidate != null) {
                            try {
                                unregister.invoke(self, proxy, 0)
                                monitor = candidate
                            } catch (e: Exception) {
                                candidate.dispose()
                                throw e
                            }
                        }
                    } else if (!enabled && monitor != null) {
                        register.invoke(self, proxy, 0)
                        val old = monitor
                        monitor = null
                        old?.dispose?.invoke()
                    }
                }
                val changes = object : ContentObserver(inputHandler) {
                    override fun onChange(selfChange: Boolean) {
                        runCatching { refreshMonitor() }.onFailure { L.w("ScreenHold", "switch input monitor failed: $it") }
                    }
                }
                val screen = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        changes.onChange(false)
                    }
                }
                detach = {
                    inputHandler.post {
                        observer.reset()
                        runCatching { ctx.unregisterReceiver(screen) }
                        if (gate != null) runCatching { ctx.unregisterReceiver(gate) }
                        runCatching { resolver.unregisterContentObserver(changes) }
                        val old = monitor
                        monitor = null
                        runCatching {
                            if (old != null) old.dispose() else unregister.invoke(self, proxy, 0)
                        }.onFailure { L.w("ScreenHold", "detach input observer failed: $it") }
                    }
                }
                if (gate != null) runCatching {
                    ctx.registerReceiver(gate, IntentFilter(CaptureRequest.CHECK),
                        "android.permission.READ_FRAME_BUFFER", main, Context.RECEIVER_EXPORTED)
                }.onFailure { L.w("ScreenHold", "window check unavailable: ${it.javaClass.simpleName}") }
                runCatching {
                    ctx.registerReceiver(screen, IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_USER_PRESENT)
                        addAction(Intent.ACTION_BOOT_COMPLETED)
                    }, null, inputHandler)
                    resolver.registerContentObserver(Settings.Global.getUriFor(Config.SUPPRESS_APP_HOLD), false, changes)
                    inputHandler.post { changes.onChange(false) }
                }.onFailure { L.w("ScreenHold", "switch input monitor unavailable: $it") }
                windowManager = self
                installed = true
                api.log(Log.INFO, "ScreenHold", "system pointer observer installed")
            }.onFailure { api.log(Log.WARN, "ScreenHold", "observer unavailable", it) }
        }
        api.hook(ready).intercept { chain ->
            val result = chain.proceed()
            chain.getThisObject()?.let { main.post { attach(it) } }
            result
        }
        api.hook(focus).intercept { chain ->
            val result = chain.proceed()
            if (triedFocus.compareAndSet(false, true)) chain.getThisObject()?.let { main.post { attach(it) } }
            result
        }
        hooked = true
        if (existingWms != null) attach(existingWms)
    }

    private class GestureMonitor(val takeOver: () -> Unit, val transferTo: (IBinder) -> Boolean, val dispose: () -> Unit)

    private fun attachGestureMonitor(cl: ClassLoader, wms: Class<*>, self: Any, listener: Class<*>, proxy: Any): GestureMonitor {
        val input = requireNotNull(wms.field("mInputManager")).get(self)!!
        val monitorType = requireNotNull(cl.cls("android.view.InputMonitor"))
        val dispatcherType = requireNotNull(cl.cls("com.android.server.wm.PointerEventDispatcher"))
        val ctor = dispatcherType.getDeclaredConstructor(requireNotNull(cl.cls("android.view.InputChannel")))
            .apply { isAccessible = true }
        val register = requireNotNull(dispatcherType.method("registerInputEventListener", listener))
        val unregister = requireNotNull(dispatcherType.method("unregisterInputEventListener", listener))
        val disposeDispatcher = dispatcherType.getMethod("dispose")
        val disposeMonitor = monitorType.getMethod("dispose")
        val pilfer = monitorType.getMethod("pilferPointers")
        val transfer = input.javaClass.getMethod("transferTouchGesture", IBinder::class.java, IBinder::class.java, BOOL)
        val token = Binder()
        val monitor = requireNotNull(input.javaClass.getMethod("monitorGestureInput", IBinder::class.java, String::class.java, INT)
            .invoke(input, token, "TaplusEnhance", 0))
        try {
            val channel = monitorType.getMethod("getInputChannel").invoke(monitor)
            val channelToken = channel.javaClass.getMethod("getToken").invoke(channel) as IBinder
            val dispatcher = ctor.newInstance(channel)
            try {
                register.invoke(dispatcher, proxy)
            } catch (e: Exception) {
                disposeDispatcher.invoke(dispatcher)
                throw e
            }
            return GestureMonitor(
                takeOver = { pilfer.invoke(monitor); Unit },
                transferTo = { destination -> transfer.invoke(input, channelToken, destination, false) == true },
                dispose = {
                    try { unregister.invoke(dispatcher, proxy) }
                    finally {
                        try { disposeDispatcher.invoke(dispatcher) }
                        finally { disposeMonitor.invoke(monitor) }
                    }
                },
            )
        } catch (e: Exception) {
            runCatching { disposeMonitor.invoke(monitor) }
            throw e
        }
    }

    private data class Target(val window: Any, val app: ComponentName, val user: Int, val inputToken: IBinder)
    private data class Hold(val target: Target, val down: Long, val x: Float, val y: Float, val second: PointF? = null)

    private class Observer(
        private val ctx: Context,
        private val handler: Handler,
        private val usable: () -> Boolean,
        private val target: (Float, Float) -> Target?,
        private val canSuppress: () -> Boolean,
        private val suppress: (Hold) -> Boolean,
        private val resume: (Hold) -> Boolean,
        private val send: (Hold) -> Boolean,
    ) {
        private val settings = ctx.contentResolver
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var hold: Hold? = null
        private var mode = 0
        private var firstId = -1
        private var secondId = -1
        private var fired = false
        private var captured = false
        private fun stillHolding(pending: Hold): Boolean = enabled() &&
            Settings.System.getInt(settings, "support_long_press_mode", 1) == mode &&
            target(pending.x, pending.y) == pending.target &&
            (pending.second?.let { target(it.x, it.y) == pending.target } != false) &&
            allowed(pending.target.app.packageName)


        private val fire = Runnable {
            val pending = hold ?: return@Runnable
            val valid = runCatching { stillHolding(pending) }.getOrDefault(false)
            if (!valid) { reset(); return@Runnable }
            fired = true
            // Reclaim the gesture only after the native capture has had its turn. Dispatch
            // in the same callback so the CANCEL from pilfer can't delete the forced pick.
            runCatching {
                if (suppressEnabled()) captured = suppress(pending)
            }.onFailure { L.w("ScreenHold", "gesture suppression failed: ${it.javaClass.simpleName}") }
            runCatching {
                if (forceEnabled()) send(pending)
            }.onFailure { L.w("ScreenHold", "request failed: ${it.javaClass.simpleName}") }
        }

        fun event(event: MotionEvent) {
            runCatching { handle(event) }.onFailure { reset() }
        }

        private fun handle(e: MotionEvent) {
            check(Looper.myLooper() === handler.looper)
            if (!e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || !usable() ||
                e.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0) {
                reset()
                return
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    reset()
                    if (!enabled()) return
                    mode = Settings.System.getInt(settings, "support_long_press_mode", 1)
                    if (mode !in 1..2) return
                    val app = target(e.x, e.y) ?: return
                    if (!allowed(app.app.packageName)) return
                    hold = Hold(app, e.downTime, e.x, e.y)
                    firstId = e.getPointerId(0)
                    if (mode == 1) schedule(e.eventTime)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    val pending = hold ?: return
                    if (fired) return
                    val index = e.actionIndex
                    val second = PointF(e.getX(index), e.getY(index))
                    if (mode != 2 || e.pointerCount != 2 || secondId != -1 || e.eventTime - pending.down > Config.doublePressInterval(ctx) ||
                        target(second.x, second.y) != pending.target || moved(e, firstId, pending.x, pending.y)) {
                        reset()
                        return
                    }
                    secondId = e.getPointerId(index)
                    hold = pending.copy(second = second)
                    schedule(e.eventTime)
                }
                MotionEvent.ACTION_MOVE -> {
                    val pending = hold ?: return
                    if (moved(e, firstId, pending.x, pending.y) ||
                        pending.second?.let { moved(e, secondId, it.x, it.y) } == true) {
                        if (captured) {
                            // InputDispatcher restores DOWN/POINTER_DOWN in the original window;
                            // subsequent physical MOVE/UP events follow that same channel.
                            val restored = runCatching { resume(pending) }.getOrDefault(false)
                            L.i("ScreenHold", "slide return to ${pending.target.app.packageName}: $restored")
                        }
                        reset()
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (captured) {
                        // Keep observing the remaining finger after a two-finger hold.
                        val lifted = e.getPointerId(e.actionIndex)
                        if (lifted == firstId) firstId = -1
                        if (lifted == secondId) secondId = -1
                    } else reset()
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> reset()
            }
        }

        private fun moved(e: MotionEvent, pointer: Int, x: Float, y: Float): Boolean {
            if (pointer == -1) return false
            val index = e.findPointerIndex(pointer)
            if (index < 0) return true
            val dx = e.getX(index) - x
            val dy = e.getY(index) - y
            return dx * dx + dy * dy > slop * slop
        }

        private fun schedule(eventTime: Long) {
            val nativeDelay = Settings.System.getInt(settings, "support_long_press_time_out", Config.nativeHoldDelay(ctx))
                .takeIf { it > 0 } ?: Config.nativeHoldDelay(ctx)
            if (suppressEnabled() || forceEnabled()) {
                handler.postAtTime(fire, eventTime + nativeDelay + Config.forceHoldExtra(ctx))
            }
        }

        fun reset() {
            handler.removeCallbacks(fire)
            hold = null
            firstId = -1
            secondId = -1
            fired = false
            captured = false
        }


        private fun forceEnabled() = Config.globalString(ctx, Config.SCREEN_HOLD) == "true"

        private fun suppressEnabled() = canSuppress() && Config.globalString(ctx, Config.SUPPRESS_APP_HOLD) == "true"

        private fun enabled() = usable() && (forceEnabled() || suppressEnabled()) && Settings.System.getInt(settings, K_ENABLED, 0) == 1

        fun allowed(pkg: String): Boolean {
            if (pkg == "com.miui.personalassistant" || pkg == "com.android.systemui" || pkg == "com.miui.home") return false
            val raw = Settings.Global.getString(settings, "taplus_blacklist").orEmpty()
            if (raw.isBlank()) return true
            val blacklist = JSONObject(raw).getJSONArray("taplus_blacklist")
            return (0 until blacklist.length()).none { blacklist.optString(it) == pkg }
        }
    }
}
