package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.ResultReceiver
import android.os.SystemClock
import android.provider.Settings
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.CompletableFuture

/** Send the system hold through the host's existing empty-text pick path. */
internal object ScreenHoldReceiver {
    const val DRAG_SCREEN = "taplus_enh_drag_screen"
    const val DIRECT_DRAG = "taplus_enh_direct_drag"
    const val FORCE_LOCAL = "taplus_enh_force_local"
    const val BALL_FALLBACK = "taplus_enh_ball_fallback"

    private val invisibleChars = Regex("[\u200B-\u200F\u202A-\u202E\u2060\uFEFF]")

    private class PressCapture(val target: ComponentName, val point: PointF, val drag: CompletableFuture<Bundle?>? = null,
                               val tapPick: String? = null) {
        val until = SystemClock.uptimeMillis() + 3500L
        val completed = java.util.concurrent.atomic.AtomicBoolean()

        fun matchesPoint(props: Map<*, *>, data: Any?): Boolean {
            val points = (data as? Bundle)?.getParcelableArray("touch_points")
            val second = points?.getOrNull(1) as? PointF
            if (drag != null && second != null && (second.x != 0f || second.y != 0f)) return false
            val hit = if (props.containsKey("coordinate")) {
                val parts = (props["coordinate"] as? String)?.split('-', limit = 2) ?: return false
                PointF(parts[0].toFloatOrNull() ?: return false, parts.getOrNull(1)?.toFloatOrNull() ?: return false)
            } else {
                // Cached WebView content carries the press only in the job's touch_points.
                points?.firstOrNull() as? PointF ?: return false
            }
            return kotlin.math.abs(hit.x - point.x) < 1f && kotlin.math.abs(hit.y - point.y) < 1f
        }
    }

    private fun pickTextValue(data: Any?): String? {
        val raw = when (data) {
            is CharSequence -> data
            is Bundle -> data.getCharSequence("viewContent")
            else -> null
        } ?: return null
        return raw.toString().replace('\u00A0', ' ').replace(invisibleChars, "").trim { it <= ' ' }
            .takeUnless { it.isBlank() || it == "图片" }
    }

    /** AES may report the launch Activity while MIUI appends an instance suffix such as -New1. */
    private fun sameActivity(source: String?, target: String): Boolean =
        source != null && (source == target || source.startsWith("$target-") || target.startsWith("$source-"))

    // The resumed proxy can initialize AES before the first touch in the app.
    internal fun requestShortcutLayout(ctx: Context, target: ComponentName, pick: String) {
        ctx.sendBroadcast(Intent("com.taplus.enhance.BALL_TOUCH").setPackage(target.packageName)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra(MediaCaptureHook.PICK_ID, pick).putExtra("activity", target.className)
            .putExtra("taplus_card_layout", true).putExtra("at", SystemClock.uptimeMillis()))
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val service = cl.cls(ScreenHoldHook.SERVICE) ?: return
        val start = service.method("onStartCommand", Intent::class.java, INT, INT) ?: return
        val callback = cl.cls("${ScreenHoldHook.SERVICE}\$1")?.methodAny("onContentReceived") ?: return
        val token = cl.cls("miui.contentcatcher.sdk.Token") ?: return
        val result = callback.parameterTypes.single()
        val tokenCtor = token.getConstructor(String::class.java, String::class.java, INT)
        val setToken = result.getMethod("setInjectorToken", token)
        val addContent = result.getMethod("addContent", String::class.java, String::class.java, Any::class.java)
        val addProperty = result.getMethod("addProperty", String::class.java, Any::class.java)
        val current = service.field("mCatcherResult") ?: return
        val finished = service.field("sIsTaskFinished") ?: return
        val pickText = service.method("onPickText", result) ?: return
        val parseToken = service.method("parseInjectorToken", result) ?: return
        val textMode = service.field("sIsTextMode") ?: return
        val otherMode = service.field("sIsOtherMode") ?: return
        val testing = service.field("mIsTesting") ?: return
        val keyboard = service.field("sKeyboardIsShowing") ?: return
        fun contextMethod(owner: String, name: String) =
            cl.cls("com.miui.contentextension.$owner")?.method(name, Context::class.java)
        val enabled = contextMethod("utils.TaplusSettingUtils", "isTaplusEnable") ?: return
        val privacy = contextMethod("utils.CtaAndPrivacyUpdateUtil", "shouldShowPrivacyPage") ?: return
        val clipboard = contextMethod("clipboard.utils.ClipboardUtils", "isShowPrivacyDialog") ?: return
        val pcMode = contextMethod("utils.MiuiPadUtils", "isPcMode") ?: return
        val top = contextMethod("utils.Utilities", "getTopActivity") ?: return

        val main = Handler(Looper.getMainLooper())
        var pendingCapture: String? = null
        var captureSession: String? = null
        val pressCapture = java.util.concurrent.atomic.AtomicReference<PressCapture?>()
        fun requestPress(ctx: Context, task: PressCapture, request: String, window: android.os.IBinder? = null) {
            pressCapture.set(task)
            // Keep consuming duplicate callbacks, including a late result after cancellation.
            main.postAtTime({ pressCapture.compareAndSet(task, null) }, task.until)
            val press = Intent("com.taplus.enhance.BALL_TOUCH").setPackage(task.target.packageName)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(MediaCaptureHook.PICK_ID, request)
                .putExtra("activity", task.target.className).putExtra("at", SystemClock.uptimeMillis())
                .putExtra("x", task.point.x).putExtra("y", task.point.y)
            if (window != null) press.putExtras(Bundle().apply { putBinder(ScreenHoldHook.WINDOW, window) })
            ctx.sendBroadcast(press)
        }
        val addon = Config.addonAvailable()
        val lastNativeAt = java.util.concurrent.atomic.AtomicLong(-1L)
        val params = result.getMethod("getParams", String::class.java)
        // Binder can deliver a cold-start pick before the main thread enters startPickText/ImageTask.
        api.hook(callback).setPriority(XposedInterface.PRIORITY_DEFAULT + 1).intercept { chain ->
            val pick = chain.getArg(0) ?: return@intercept chain.proceed()
            val props = pick.callNoArgs("getPropertyMap") as? Map<*, *> ?: return@intercept chain.proceed()
            if (props.containsKey("observe_control_event")) return@intercept chain.proceed()
            // onStartPick always selects text_pick when that job is present.
            val text = params.invoke(pick, "text_pick") as? Map<*, *>
            val data = if (text != null) text["pick_mode"] else
                (params.invoke(pick, "image_pick") as? Map<*, *>)?.get("image_pick_mode")
            val value = if (text != null) pickTextValue(data) else null
            val hasContent = value != null || (text == null && data is Bundle &&
                (data.containsKey(MediaCaptureHook.X_MEDIA) || !data.getString("imgUrl").isNullOrBlank() ||
                    data.getParcelable("viewBitmap", android.graphics.Bitmap::class.java)?.isRecycled == false))
            val task = pressCapture.get()
            if (task != null && SystemClock.uptimeMillis() <= task.until) {
                val source = pick.callNoArgs("getInjectorToken")
                if (source.callNoArgs("getPkgName") == task.target.packageName &&
                    sameActivity(source.callNoArgs("getActivityName") as? String, task.target.className) &&
                    task.matchesPoint(props, data)) {
                    // A drag owns the result until drop; do not also open the ordinary bubble.
                    if (task.drag != null) {
                        if (hasContent && !task.drag.isDone) {
                            val hit = if (data is Bundle) Bundle(data) else Bundle()
                            if (value != null) hit.putString("viewContent", value)
                            else hit.remove("viewContent")
                            task.drag.complete(hit)
                        }
                        return@intercept null
                    }
                    if (task.completed.get()) return@intercept null
                    if (!hasContent) {
                        // A screenshot placeholder can precede the real view content.
                        L.i("IntentBall", "AES result empty; waiting for native content")
                        return@intercept null
                    }
                    if (task.completed.getAndSet(true)) return@intercept null
                    // Plain text callbacks have no Bundle to carry the tap's layout ID.
                    if (task.tapPick != null && (data as? Bundle)?.getString(MediaCaptureHook.PICK_ID) == null) {
                        main.post { PopupHook.bindCardPick(pick, task.tapPick) }
                    }
                    pendingCapture = null
                    captureSession = null
                    L.i("IntentBall", "ordinary AES result received text=${text != null} coordinate=${props.containsKey("coordinate")}")
                }
            }
            if (hasContent) lastNativeAt.set(SystemClock.uptimeMillis())
            // The initial layout broadcast can precede the portal process on a cold start.
            val layoutPick = (data as? Bundle)?.getString(MediaCaptureHook.PICK_ID)
            if (addon && layoutPick != null) {
                val pkg = pick.callNoArgs("getInjectorToken").callNoArgs("getPkgName") as? String
                val ctx = com.taplus.enhance.runtime.Runtime.ctx()
                val missingVideo = data.getString(MediaCaptureHook.X_MEDIA) == "video" &&
                    !MediaCaptureHook.pendingFor(layoutPick) && MediaCaptureHook.forPick(layoutPick) == null
                if (missingVideo) {
                    // A cold portal can miss both the start hint and the single-use transfer.
                    MediaCaptureHook.markCapturing(layoutPick)
                    main.postDelayed({ PopupHook.onCaptureStarted(layoutPick) }, 30_001L)
                }
                if (ctx != null && !pkg.isNullOrBlank() && (missingVideo ||
                    (MediaCaptureHook.layoutFor(layoutPick) == null && Config.layoutCaptureEnabled(ctx)))) runCatching {
                    ctx.sendBroadcast(Intent("com.taplus.enhance.LAYOUT_REPLAY").setPackage(pkg)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra(MediaCaptureHook.PICK_ID, layoutPick))
                }.onFailure { L.w("ScreenHold", "layout replay unavailable: $it") }
            }
            chain.proceed()
        }
        api.hook(start).intercept { chain ->
            val reply = chain.proceed()
            val intent = chain.getArg(0) as? Intent
            val backTap = intent?.action == BackTapHook.ACTION
            if (intent == null || (!backTap && intent.action != ScreenHoldHook.ACTION)) return@intercept reply
            val self = chain.getThisObject() as? Context ?: return@intercept reply
            val terminal = intent.getStringExtra(HomeGestureHook.END)
            if (backTap && terminal != null) {
                if (SystemClock.uptimeMillis() - intent.getLongExtra("at", 0L) in 0..1000) {
                    val session = intent.getStringExtra(HomeGestureHook.SESSION)
                    if (terminal == "cancel" && captureSession == session) {
                        pendingCapture = null
                        pressCapture.get()?.completed?.set(true)
                    }
                    PortalIntentBall.finishSession(session, terminal == "cancel")
                }
                return@intercept reply
            }
            L.d("ScreenHold", "system hold received")
            runCatching {
                fun skipped(reason: String) = L.d("ScreenHold", "system hold skipped: $reason")
                val pointer = if (backTap) null else intent.getParcelableExtra(DragPointer.EXTRA, ResultReceiver::class.java)
                if (pointer != null && !Config.dragEnabled(self)) return@runCatching skipped("drag disabled")
                val tap = intent.getBooleanExtra(ScreenHoldHook.TAP, false)
                if (tap && Config.captureModes(self) and Config.TAPS == 0) return@runCatching skipped("tap disabled")
                val directPress = !backTap && pointer == null && (tap || intent.getBooleanExtra(ScreenHoldHook.MOUSE, false))
                val force = Config.globalString(self, Config.SCREEN_HOLD) == "true"
                if (!backTap && !directPress && pointer == null && !force) return@runCatching skipped("feature disabled")
                if (PortalIntentBall.isVisible() || pendingCapture != null) return@runCatching skipped("intent ball already active")
                if (!finished.getBoolean(null)) return@runCatching skipped("portal already active")
                if (!backTap && Settings.System.getInt(self.contentResolver, ScreenHoldHook.K_ENABLED, 0) != 1) {
                    return@runCatching skipped("system long press disabled")
                }
                if (self.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
                    self.getSystemService(PowerManager::class.java)?.isInteractive != true) {
                    return@runCatching skipped("screen locked or off")
                }
                val pm = self.packageManager
                val serviceInfo = pm.getServiceInfo(ComponentName(Config.HOST, ScreenHoldHook.SERVICE), 0)
                if (serviceInfo.permission != "hyperos.permission.START_TAPLUS_EXTENSION_SERVICE" ||
                    pm.getPermissionInfo(serviceInfo.permission, 0).protection != PermissionInfo.PROTECTION_SIGNATURE) {
                    return@runCatching skipped("native service permission mismatch")
                }
                val requestedAt = intent.getLongExtra("at", 0L)
                val age = SystemClock.uptimeMillis() - requestedAt
                val downTime = intent.getLongExtra("downTime", requestedAt)
                if (age !in 0..1000) return@runCatching skipped("request expired ($age ms)")
                val target = intent.getParcelableExtra("target", ComponentName::class.java)
                    ?: return@runCatching skipped("missing target")
                if (top.invoke(null, self) != target) return@runCatching skipped("foreground unavailable or changed")
                if (pm.getActivityInfo(target, PackageManager.GET_META_DATA).metaData?.getBoolean("catcher_not_fetch") == true) {
                    return@runCatching skipped("activity opted out")
                }
                fun touch(xKey: String, yKey: String): PointF? {
                    val x = intent.getFloatExtra(xKey, Float.NaN)
                    val y = intent.getFloatExtra(yKey, Float.NaN)
                    return if (x.isFinite() && y.isFinite() && x >= 0 && y >= 0) PointF(x, y) else null
                }
                val first = if (backTap) {
                    val dm = self.resources.displayMetrics
                    PointF(dm.widthPixels / 2f, dm.heightPixels / 2f)
                } else touch("x", "y") ?: return@runCatching skipped("invalid touch point")
                val second = if (intent.hasExtra("x2") || intent.hasExtra("y2")) {
                    touch("x2", "y2") ?: return@runCatching skipped("invalid second touch point")
                } else null
                if (enabled.invoke(null, self) != true || privacy.invoke(null, self) != false ||
                    clipboard.invoke(null, self.applicationContext) != false) {
                    return@runCatching skipped("native consent or master switch")
                }
                if (testing.getBoolean(self) || pcMode.invoke(null, self) != false ||
                    (keyboard.getBoolean(null) && !Config.get(self, Config.KEYBOARD_GUARD))) {
                    return@runCatching skipped("native presentation guard")
                }
                fun requestLayout(request: String) {
                    self.sendBroadcast(Intent("com.taplus.enhance.LAYOUT_SHORTCUT").setPackage(target.packageName)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra(MediaCaptureHook.PICK_ID, request).putExtra("activity", target.className)
                        .putExtras(Bundle().apply {
                            putBinder(ScreenHoldHook.WINDOW, intent.extras?.getBinder(ScreenHoldHook.WINDOW))
                        })
                        .putExtra("at", SystemClock.uptimeMillis()))
                }
                if (pointer != null) {
                    if (second != null) return@runCatching skipped("drag requires one finger")
                    val request = java.util.UUID.randomUUID().toString()
                    // Synthetic BALL_TOUCH always starts at the Activity decor. Use the exact layout for popups.
                    val native = if (addon && !intent.getBooleanExtra(ScreenHoldHook.SUBWINDOW, false))
                        CompletableFuture<Bundle?>() else null
                    if (native != null) {
                        runCatching { requestPress(self, PressCapture(target, first, native), request) }
                            .onFailure { native.complete(null) }
                    }
                    LongPressDrag.begin(self, cl, target, first, pointer, native, fallbackLayout = {
                        request.also { requestLayout(it) }
                    }, valid = {
                        finished.getBoolean(null) && top.invoke(null, self) == target &&
                            enabled.invoke(null, self) == true && Config.dragEnabled(self) &&
                            Settings.System.getInt(self.contentResolver, ScreenHoldHook.K_ENABLED, 0) == 1 &&
                            self.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false &&
                            self.getSystemService(PowerManager::class.java)?.isInteractive == true
                    }) { text, image, bounds, screen, layoutPick ->
                        L.i("Drag", "portal drop: image=${image != null}")
                        val startPick = checkNotNull(service.method("onStartPick")) { "Missing onStartPick()" }
                        val pick = result.getConstructor().newInstance()
                        setToken.invoke(pick, tokenCtor.newInstance(target.packageName, target.className, 0))
                        val data = Bundle().apply {
                            putParcelableArray("touch_points", arrayOf(first))
                            putParcelable("view_rect", Rect(bounds))
                            putParcelable(DRAG_SCREEN, screen)
                            putBoolean(DIRECT_DRAG, true)
                            putParcelable(MediaCaptureHook.PICK_BOUNDS, Rect(bounds))
                            if (layoutPick != null) putString(MediaCaptureHook.PICK_ID, layoutPick)
                        }
                        if (image != null) {
                            data.putParcelable("viewBitmap", image)
                            addContent.invoke(pick, "image_pick", "image_pick_mode", data)
                        } else {
                            data.putString("viewContent", text)
                            addContent.invoke(pick, "text_pick", "pick_mode", data)
                        }
                        addProperty.invoke(pick, "coordinate", "${first.x}-${first.y}")
                        val previous = current.get(null)
                        current.set(null, pick)
                        try {
                            startPick.invoke(self)
                        } catch (e: Exception) {
                            if (current.get(null) === pick) current.set(null, previous)
                            throw e
                        }
                        L.i("Drag", "portal onStartPick returned: finished=${finished.getBoolean(null)}")
                    }
                    return@runCatching
                }
                val ball = backTap && intent.getBooleanExtra(HomeGestureHook.BALL, false)
                val alias = if (backTap || tap) intent.getParcelableExtra(BackTapHook.BALL_ALIAS, ComponentName::class.java)
                    ?.takeIf { it.packageName == target.packageName } else null
                val tapWindow = if (tap) intent.extras?.getBinder(ScreenHoldHook.WINDOW)
                    ?: return@runCatching skipped("missing tap window") else null
                val launch: (String?, PointF?, Boolean) -> Unit = launch@{ shortcut, released, forcedOcr ->
                    if (backTap && forcedOcr) runCatching {
                        service.method("cancelTask")?.invoke(self)
                        service.method("cancelStopSelfJob")?.invoke(self)
                    }.onFailure { L.w("IntentBall", "could not reset empty AES task: $it") }
                    if (backTap && ((!forcedOcr && !finished.getBoolean(null)) || top.invoke(null, self) != target ||
                        self.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
                        self.getSystemService(PowerManager::class.java)?.isInteractive != true)) return@launch
                    val pick = result.getConstructor().newInstance()
                    setToken.invoke(pick, tokenCtor.newInstance(target.packageName, target.className, 0))
                    val bundle = Bundle().apply {
                        putString("viewContent", "")
                        if (!directPress || force) putBoolean(FORCE_LOCAL, true)
                        if (backTap && !ball) {
                            putBoolean(BackTapHook.PICK, true)
                            putBoolean(BackTapHook.MANUAL_PICK, shortcut == null)
                            putBoolean(BackTapHook.OPEN_SELECTION, intent.getBooleanExtra(BackTapHook.OPEN_SELECTION, false))
                            if (intent.getBooleanExtra(BackTapHook.BYPASS_GESTURE_BLACKLIST, false)) {
                                putBoolean(BackTapHook.BYPASS_GESTURE_BLACKLIST, true)
                            }
                        }
                        if (alias != null) putParcelable(BackTapHook.BALL_ALIAS, alias)
                        if (forcedOcr) putBoolean(BALL_FALLBACK, true)
                        if (shortcut != null) putString(MediaCaptureHook.PICK_ID, shortcut)
                        putParcelableArray("touch_points", listOfNotNull(released ?: first, second).toTypedArray())
                    }
                    addContent.invoke(pick, "text_pick", "pick_mode", bundle)
                    val point = released ?: first
                    addProperty.invoke(pick, "coordinate", "${point.x}-${point.y}")
                    // A native result may already own this gesture.
                    if (!backTap && (!finished.getBoolean(null) || lastNativeAt.get() >= downTime)) return@launch
                    val oldPick = current.get(null)
                    val oldTextMode = textMode.getBoolean(null)
                    val oldOtherMode = otherMode.getBoolean(null)
                    current.set(null, pick)
                    try {
                        parseToken.invoke(self, pick)
                        textMode.setBoolean(null, true)
                        otherMode.setBoolean(null, false)
                        pickText.invoke(self, pick)
                    } catch (e: Exception) {
                        if (current.get(null) === pick) {
                            current.set(null, oldPick)
                            textMode.setBoolean(null, oldTextMode)
                            otherMode.setBoolean(null, oldOtherMode)
                        }
                        throw e
                    }
                    L.i("ScreenHold", "local pick dispatched")
                }
                fun pressAt(app: ComponentName, point: PointF, request: String) {
                    pendingCapture = request
                    val task = PressCapture(app, point, tapPick = if (tap) request else null)
                    fun fallback() {
                        if (pendingCapture != request || !task.completed.compareAndSet(false, true)) return
                        pendingCapture = null
                        captureSession = null
                        if (!com.taplus.enhance.runtime.Runtime.retired) runCatching {
                            if (!directPress || top.invoke(null, self) == target) launch(request, point, ball)
                        }.onFailure { L.w("ScreenHold", "capture dispatch failed: $it") }
                    }
                    runCatching { requestPress(self, task, request, tapWindow) }.onFailure { fallback() }
                    main.postDelayed({ fallback() }, 1500L)
                }
                if (directPress && addon && (tap || !intent.getBooleanExtra(ScreenHoldHook.SUBWINDOW, false))) {
                    if (lastNativeAt.get() < downTime) pressAt(alias ?: target, first, java.util.UUID.randomUUID().toString())
                } else if (ball) {
                    // AES checks Activity.getComponentName() and uses it in the callback token.
                    // Foreground checks and local OCR still use the resolved Activity.
                    val ballTarget = alias ?: target
                    val request = java.util.UUID.randomUUID().toString()
                    val session = intent.getStringExtra(HomeGestureHook.SESSION)
                    captureSession = session
                    service.method("cancelStopSelfJob")?.invoke(self)
                    PortalIntentBall.show(self, emptyList(), session, request, drop = drop@{ point ->
                        if (!addon) {
                            captureSession = null
                            if (!com.taplus.enhance.runtime.Runtime.retired) runCatching {
                                launch(null, point, true)
                            }.onFailure { L.w("IntentBall", "local capture failed: $it") }
                            return@drop
                        }
                        pressAt(ballTarget, point, request)
                    }, cancel = {
                        captureSession = null; pendingCapture = null; pressCapture.set(null)
                        service.method("cancelTask")?.invoke(self)
                    })
                    if (addon && Config.layoutCaptureEnabled(self)) {
                        self.sendBroadcast(Intent("com.taplus.enhance.LAYOUT_SHORTCUT").setPackage(ballTarget.packageName)
                            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                            .putExtra(MediaCaptureHook.PICK_ID, request).putExtra("activity", ballTarget.className)
                            .putExtra(HomeGestureHook.BALL, true).putExtra("at", SystemClock.uptimeMillis()))
                    }
                } else if (!addon || (backTap && intent.getBooleanExtra(BackTapHook.MANUAL_PICK, false)) ||
                    !Config.layoutCaptureEnabled(self)) {
                    launch(null, null, false)
                } else if (!backTap) {
                    // Do not hold up the screenshot while the app walks its window.
                    val request = java.util.UUID.randomUUID().toString()
                    launch(request, null, false)
                    if (lastNativeAt.get() < downTime) requestLayout(request)
                } else {
                    val request = java.util.UUID.randomUUID().toString()
                    MediaCaptureHook.awaitShortcutLayout(request, target.packageName) {
                        val layout = MediaCaptureHook.layoutFor(request)
                        val usable = layout != null && layout.first == target.packageName &&
                            PopupHook.layoutNodes(layout.second).isNotEmpty()
                        runCatching { launch(if (usable) request else null, null, false) }
                            .onFailure { L.w("ScreenHold", "shortcut pick unavailable: $it") }
                    }
                    runCatching { requestShortcutLayout(self, alias ?: target, request) }.onFailure {
                        MediaCaptureHook.finishShortcutLayout(request)
                        return@runCatching
                    }
                    // Keep the source window focused until its snapshot arrives or the bounded fallback opens.
                    main.postDelayed({ MediaCaptureHook.finishShortcutLayout(request) }, 650L)
                }
            }.onFailure { L.w("ScreenHold", "local pick unavailable: ${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}") }
            reply
        }
    }
}