package com.taplus.enhance.hooks

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PointF
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Passive default-display observer; never intercepts or rewrites input. */
internal object ScreenHoldHook {
    const val ACTION = "com.taplus.enhance.SCREEN_HOLD"
    const val SERVICE = "com.miui.contentextension.services.TextContentExtensionService"
    const val K_ENABLED = "content_catcher_network_enabled_content_extension"
    private var hooked = false

    @Synchronized
    fun install(api: XposedInterface, cl: ClassLoader) {
        if (hooked) return
        val wms = cl.cls("com.android.server.wm.WindowManagerService") ?: return
        val display = cl.cls("com.android.server.wm.DisplayContent") ?: return
        val window = cl.cls("com.android.server.wm.WindowState") ?: return
        val activity = cl.cls("com.android.server.wm.ActivityRecord") ?: return
        val listener = cl.cls("android.view.WindowManagerPolicyConstants\$PointerEventListener") ?: return
        val register = wms.method("registerPointerEventListener", listener, INT) ?: return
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
        val triedFocus = AtomicBoolean()
        var installed = false

        fun attach(self: Any) {
            if (installed) return
            runCatching {
                val ctx = context.get(self) as Context
                val keys = requireNotNull(ctx.getSystemService(KeyguardManager::class.java))
                val power = requireNotNull(ctx.getSystemService(PowerManager::class.java))
                val globalLock = requireNotNull(lock.get(self))
                val observer = Observer(ctx, target = { x, y ->
                    if (!power.isInteractive || keys.isKeyguardLocked) null else synchronized(globalLock) {
                        val dc = getDisplay.invoke(self) ?: return@synchronized null
                        val win = hit.invoke(dc, x, y) ?: return@synchronized null
                        if (secure.invoke(win) != false) return@synchronized null
                        val app = record.get(win)?.let { component.get(it) } as? ComponentName ?: return@synchronized null
                        val currentUser = user.getInt(self)
                        if (currentUser != 0 || userId.invoke(null, uid.getInt(win)) != currentUser) return@synchronized null
                        Target(win, app, currentUser)
                    }
                }, send = { hold ->
                    val info = ctx.packageManager.getActivityInfo(hold.target.app, PackageManager.GET_META_DATA)
                    if (info.metaData?.getBoolean("catcher_not_fetch") != true) {
                        val intent = Intent(ACTION).setClassName(Config.HOST, SERVICE)
                            .putExtra("target", hold.target.app).putExtra("at", SystemClock.uptimeMillis())
                            .putExtra("x", hold.x).putExtra("y", hold.y)
                        hold.second?.let { intent.putExtra("x2", it.x).putExtra("y2", it.y) }
                        start.invoke(ctx, intent, userOf.invoke(null, hold.target.user))
                    }
                })
                val proxy = Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { selfProxy, method, args ->
                    when (method.name) {
                        "onPointerEvent" -> { (args?.firstOrNull() as? MotionEvent)?.let(observer::event); null }
                        "equals" -> selfProxy === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(selfProxy)
                        "toString" -> "TaplusEnhance screen hold observer"
                        else -> null
                    }
                }
                register.invoke(self, proxy, 0)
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
    }

    private data class Target(val window: Any, val app: ComponentName, val user: Int)
    private data class Hold(val target: Target, val down: Long, val x: Float, val y: Float, val second: PointF? = null)

    private class Observer(private val ctx: Context, private val target: (Float, Float) -> Target?, private val send: (Hold) -> Unit) {
        private val settings = ctx.contentResolver
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var handler: Handler? = null
        private var hold: Hold? = null
        private var mode = 0
        private var firstId = -1
        private var secondId = -1
        private val fire = Runnable {
            val pending = hold ?: return@Runnable
            reset()
            runCatching {
                if (enabled() && target(pending.x, pending.y) == pending.target &&
                    (pending.second?.let { target(it.x, it.y) == pending.target } != false) &&
                    allowed(pending.target.app.packageName)) send(pending)
            }.onFailure { L.w("ScreenHold", "request failed: ${it.javaClass.simpleName}") }
        }

        fun event(event: MotionEvent) {
            runCatching { handle(event) }.onFailure { reset() }
        }

        private fun handle(e: MotionEvent) {
            if (!e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return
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
                    val index = e.actionIndex
                    val second = PointF(e.getX(index), e.getY(index))
                    if (mode != 2 || e.pointerCount != 2 || secondId != -1 || e.eventTime - pending.down > 200 ||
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
                        pending.second?.let { moved(e, secondId, it.x, it.y) } == true) reset()
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> reset()
            }
        }

        private fun moved(e: MotionEvent, pointer: Int, x: Float, y: Float): Boolean {
            val index = e.findPointerIndex(pointer)
            if (index < 0) return true
            val dx = e.getX(index) - x
            val dy = e.getY(index) - y
            return dx * dx + dy * dy > slop * slop
        }

        private fun schedule(eventTime: Long) {
            val h = handler ?: Handler(Looper.myLooper() ?: return).also { handler = it }
            val minimum = ViewConfiguration.getLongPressTimeout()
            val timeout = Settings.System.getInt(settings, "support_long_press_time_out", minimum + 50)
            h.postAtTime(fire, eventTime + timeout.coerceAtLeast(minimum))
        }

        private fun reset() {
            handler?.removeCallbacks(fire)
            hold = null
            firstId = -1
            secondId = -1
        }

        private fun enabled() = Config.get(ctx, Config.SCREEN_HOLD) && Settings.System.getInt(settings, K_ENABLED, 0) == 1

        private fun allowed(pkg: String): Boolean {
            if (pkg == "com.miui.personalassistant" || pkg == "com.android.systemui" || pkg == "com.miui.home") return false
            val raw = Settings.Global.getString(settings, "taplus_blacklist").orEmpty()
            if (raw.isBlank()) return true
            val blacklist = JSONObject(raw).getJSONArray("taplus_blacklist")
            return (0 until blacklist.length()).none { blacklist.optString(it) == pkg }
        }
    }
}
