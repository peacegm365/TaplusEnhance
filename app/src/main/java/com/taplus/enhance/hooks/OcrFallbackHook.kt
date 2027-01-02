package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import com.taplus.enhance.runtime.HostWorkers
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import androidx.core.view.doOnPreDraw
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.taplus.enhance.accessibility.CaptureRequest
import com.taplus.enhance.accessibility.LabelRows
import com.taplus.enhance.config.Config
import com.taplus.enhance.text.repairOcrShareUrl
import com.taplus.enhance.ocr.OcrEngines
import com.taplus.enhance.ocr.OcrRegistry
import com.taplus.enhance.ocr.PPOcrEngine
import com.taplus.enhance.util.L
import com.taplus.enhance.runtime.Runtime
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Local selection for host picks without native content. */
object OcrFallbackHook {
    private const val SVC =
        "com.miui.contentextension.services.TextContentExtensionService"
    private const val OCR_UTIL =
        "com.xiaomi.taiyi.api.ocr.OcrAbility"
    private const val OCR_WRAPPER = "com.miui.contentextension.utils.ContentExtentionOcrUtils"

    // Only limit extra OCR attempts. The host spinner stays up until the active pass finishes.
    private const val FORCE_RETRY_MS = 2_000L
    private const val TOUCH_REACH_DP = 12
    private const val OCR_SEARCH_DP = 32
    private val main = Handler(Looper.getMainLooper())

    /**
     * 本地 OCR 引擎偶尔卡死：native 能力单例（ContentExtentionOcrUtils.INSTANCE$delegate）
     * 持有的 OcrAbility binder 失效，getOcrResult 同步阻塞，宿主的分词回调永远不来 → 一直「识别中」。
     * 重启进程之所以能恢复，本质是重建了这个单例。这里直接重建它（不杀进程），并清掉 TaiYi 的
     * ability 实例缓存，让下一次识别重新 bind 引擎 —— 等价于「重启传送门」的效果。
     */
    private var resetDelegate: Any? = null

    internal fun hasPendingReset(): Boolean = resetDelegate?.let { it.callNoArgs("isInitialized") != true } ?: false

    internal fun retire() {
        PortalIntentBall.dismiss()
        main.removeCallbacksAndMessages(null)
        resetDelegate = null
        originalWindow = null
        ready = null
    }

    fun resetLocalOcr(cl: ClassLoader) {
        runCatching {
            val wrapper = cl.cls(OCR_WRAPPER) ?: return
            // Kotlin `object` 的单例装在 static final INSTANCE$delegate : Lazy；清掉它的已初始化值
            // 最简单可靠的方式：把 Lazy 实例整个换成新的未初始化 Lazy（用一次性的 Function0 工厂）。
            val delegateField = wrapper.declaredFields.firstOrNull {
                it.name.contains("INSTANCE") && it.name.contains("delegate")
            }
            if (delegateField == null) {
                L.w("Ocr", "INSTANCE\$delegate field missing")
                return
            }
            delegateField.isAccessible = true
            val oldLazy = delegateField.get(null)
            // LazyKt.lazy(Function0) -> 新的未初始化 Lazy
            val lazyKt = cl.cls("kotlin.LazyKt") ?: return
            val factoryInterface = cl.cls("kotlin.jvm.functions.Function0") ?: return
            val newFactory = Proxy.newProxyInstance(
                factoryInterface.classLoader, arrayOf(factoryInterface),
            ) { _, method, _ ->
                if (method.name == "invoke") {
                    // 重建 wrapper：调用私有无参构造
                    val ctor = wrapper.getDeclaredConstructor()
                    ctor.isAccessible = true
                    ctor.newInstance()
                } else null
            }
            val lazyMethod = lazyKt.methods.firstOrNull {
                it.name == "lazy" && it.parameterTypes.size == 1 && it.parameterTypes[0] == factoryInterface
            } ?: return
            val newLazy = lazyMethod.invoke(null, newFactory)
            delegateField.set(null, newLazy)
            resetDelegate = newLazy
            // 清掉 TaiYi AIAbility 的静态 ability 引用缓存（HashMap api -> count 保留，只清实例）
            val abilityCls = cl.cls("com.xiaomi.taiyi.sdk.core.AIManager") ?: return
            abilityCls.declaredFields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                .forEach { f ->
                    runCatching {
                        f.isAccessible = true
                        val v = f.get(null)
                        if (v is MutableMap<*, *>) v.clear()
                    }
                }
            L.i("Ocr", "local OCR engine reset (old=${oldLazy.javaClass.simpleName})")
        }.onFailure { L.w("Ocr", "resetLocalOcr failed: $it") }
    }

    private val ocrWorker = HostWorkers.Worker()
    private val forceFrameWorker = HostWorkers.Worker()
    private data class Selection(val text: String?, val rect: Rect, val web: Boolean = false)
    private class Fallback(val pick: Any, val target: ComponentName, val points: List<PointF>) {
        // Produced and consumed on the same serial worker.
        var hit: CaptureRequest.Hit? = null
    }

    private var originalWindow: Any? = null
    internal fun isOriginal(window: Any) = originalWindow === window
    private var ready: Pair<Any, Selection>? = null // Main thread only
    internal fun stageWebSelection(window: Any, text: String?, bounds: Rect) {
        originalWindow = if (text != null) window else null
        stageSelection(window, Selection(text, bounds, web = true))
    }

    private fun stageSelection(window: Any, selection: Selection) {
        // The host reads mPickedRect in its posted showMainFloat runnable. Set it
        // before expansion, even when the host skips the service's show hook.
        window.fieldDeep("mPickedRect")?.set(window, Rect(selection.rect))
        ready = window to selection
    }

    internal fun applyFrame(cl: ClassLoader, window: Any, card: Any, initial: Rect, bounds: Rect): Boolean =
        runCatching {
            val field = window.fieldDeep("mPickedRect") ?: return false
            if (field.get(window) != initial) return false
            val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return false
            val shape = window.fieldDeep("mShapeFactory")?.get(window) ?: return false
            val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap ?: return false
            if (shot.isRecycled) return false
            val change = shape.javaClass.methodAny("notifyShapeChanged") ?: return false
            val crop = shape.javaClass.method("getPartialBitmap", Bitmap::class.java) ?: return false
            val setBitmap = cl.cls(SVC)?.method("setBitmap", Bitmap::class.java) ?: return false
            val refresh = card.javaClass.method("doRefreshImage", BOOL, BOOL) ?: return false
            val rect = Rect(bounds)
            change.invoke(shape, rect, view)
            val bitmap = crop.invoke(shape, shot) as? Bitmap
            if (bitmap == null) {
                change.invoke(shape, initial, view)
                return false
            }
            field.set(window, rect)
            setBitmap.invoke(null, bitmap)
            refresh.invoke(card, false, false)
            view.invalidate()
            true
        }.onFailure { L.w("Ocr", "frame update unavailable: ${it.javaClass.simpleName}") }.getOrDefault(false)


    fun install(api: XposedInterface, cl: ClassLoader) {
        val svc = cl.cls(SVC) ?: return
        val onText = svc.methodAny("onPickText") ?: return
        val startImage = svc.methodAny("startPickImageTask") ?: return
        val parsePoints = svc.method("parseTouchPointsAndViewRect", Bundle::class.java) ?: return
        val allowText = svc.method("initPresentationType", onText.parameterTypes[0]) ?: return
        val topActivity = cl.cls("com.miui.contentextension.utils.Utilities")
            ?.method("getTopActivity", Context::class.java) ?: return
        val segment = cl.cls("com.miui.contentextension.data.recognition.TextRecommendationUtils")
            ?.method("getTextSegmentResponse", Context::class.java, String::class.java, BOOL) ?: return
        val catcherResult = svc.field("mCatcherResult") ?: return
        val content = svc.field("sContent") ?: return
        val mainFloat = svc.field("mMainFloatView") ?: return
        val splashFloat = svc.field("mSplashFloatView")
        val finished = svc.field("sIsTaskFinished") ?: return
        val showing = svc.field("sIsMainFloatViewShowing") ?: return
        val show = svc.method("showMainFloatView", BOOL) ?: return

        cl.cls("$SVC\$AppStateWatcher")?.method("onForegroundActivitiesChanged", INT, INT, BOOL)?.let { watcher ->
            api.hook(watcher).intercept { chain ->
                val ballFallback = catcherResult.get(null)?.pickBundle("text_pick", "pick_mode")
                    ?.getBoolean(ScreenHoldReceiver.BALL_FALLBACK) == true
                if (ballFallback && !finished.getBoolean(null)) {
                    L.i("IntentBall", "keeping OCR task alive across foreground change")
                    null
                } else chain.proceed()
            }
        } ?: L.w("IntentBall", "app watcher hook unavailable")

        // Load the same nets while the portal initializes its service and captures the first frame.
        svc.method("onCreate")?.let { create ->
            api.hook(create).intercept { chain ->
                val app = (chain.getThisObject() as? Context)?.applicationContext
                if (app != null) ocrWorker.execute {
                    if (!Runtime.retired && screenFallbackEnabled(app) &&
                        android.provider.Settings.System.getInt(app.contentResolver, ScreenHoldHook.K_ENABLED, 0) == 1 &&
                        activeEngine(app) === PPOcrEngine) {
                        PPOcrEngine.preload(app)
                    }
                }
                chain.proceed()
            }
        }

        val startText = svc.method("startPickTextTask") ?: return
        cl.cls(OCR_WRAPPER)?.method("getOcrResult", Bitmap::class.java)?.let { read ->
            val pair = cl.cls("kotlin.Pair")?.getConstructor(Any::class.java, Any::class.java)
            if (pair != null) api.hook(read).intercept { chain ->
                val image = chain.getArg(0) as? Bitmap
                val ctx = Runtime.ctx()
                val text = if (image != null && ctx != null) engineText(image, ctx) else null
                if (text != null) pair.newInstance(true, text) else chain.proceed()
            }
        }
        val isText = svc.field("sIsTextMode") ?: return
        val textMode = svc.method("isTextMode") ?: return
        fun isTextMode() = textMode.invoke(null) == true
        val splashClass = cl.cls("com.miui.contentextension.text.floatview.TaplusSplashFloatView")
        val showBubble = splashClass?.methodAny("showRecognizeFloatView")
        var classifying: Any? = null
        var deferred = false
        var backTapBubble: Any? = null
        var backTapText: String? = null
        var backTapVisible = false
        fun showBackTapRules(splash: Any) {
            val text = backTapText ?: return
            if (Runtime.retired || splash !== backTapBubble || !backTapVisible ||
                finished.getBoolean(null) || showing.getBoolean(null)) return
            backTapText = null
            CopyDirectBubbleHook.onOcrText(splash, text, searchText = null)
        }
        if (showBubble != null) api.hook(showBubble).intercept { chain ->
            val self = chain.getThisObject()
            if (classifying != null && self === classifying) {
                deferred = true
                return@intercept null
            }
            val result = chain.proceed()
            if (self != null && self === backTapBubble) {
                val card = self.fieldDeep("mRecognitionCard")?.get(self) as? View
                fun afterEntrance(view: View) {
                    view.doOnPreDraw {
                        if (Runtime.retired || self !== backTapBubble || finished.getBoolean(null) ||
                            showing.getBoolean(null) || self.fieldDeep("mIsFinishing")?.getBoolean(self) == true) return@doOnPreDraw
                        if (view.isShown) {
                            backTapVisible = true
                            showBackTapRules(self)
                        } else afterEntrance(view)
                    }
                    view.invalidate()
                }
                if (card != null) afterEntrance(card)
            }
            result
        }

        fun Bundle.hasImage() = containsKey("viewBitmap") || !getString("imgUrl").isNullOrBlank() || containsKey(MediaCaptureHook.X_MEDIA)

        // Check the touch before TaplusSplashFloatView covers the right side of the app.
        // The portal can prepare its screenshot while we wait for the reply on the worker.
        fun begin(self: Any, pick: Any, bundle: Bundle, onHit: ((Fallback) -> Unit)? = null): Fallback? {
            if (Runtime.retired || bundle.getBoolean(BackTapHook.PICK) || bundle.getBoolean(ScreenHoldReceiver.BALL_FALLBACK) ||
                bundle.hasImage() || !bundle.getCharSequence("viewContent").isNullOrBlank() ||
                !(content.get(null) as? CharSequence).isNullOrBlank() ||
                pick.pickBundle("image_pick", "image_pick_mode")?.hasImage() == true) return null
            val points = touchPoints(pick, bundle).map { PointF(it.x, it.y) }
            if (points.isEmpty()) return null
            val ctx = self.selfCtx() ?: Runtime.ctx() ?: return null
            val top = topActivity.invoke(null, ctx) as? ComponentName ?: return null
            if (top.packageName != pick.callNoArgs("getInjectorToken")?.callNoArgs("getPkgName")) return null
            val fallback = Fallback(pick, top, points)
            val until = SystemClock.uptimeMillis() + CaptureRequest.TIMEOUT_MS
            ocrWorker.execute {
                if (catcherResult.get(null) !== pick) return@execute
                fallback.hit = runCatching {
                    CaptureRequest.query(ctx, top, points, until)?.takeUnless { isDouyinPlaybackLabel(top.packageName, it.text) }
                }.onFailure { L.w("Capture", "fallback: ${it.javaClass.simpleName}") }.getOrNull()
                if (onHit != null && fallback.hit != null) main.post { onHit(fallback) }
            }
            return fallback
        }

        fun submit(self: Any, pick: Any, bundle: Bundle, imageWindow: Any, fallback: Fallback?) {
            if (Runtime.retired) return
            val forced = bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)
            val backTap = bundle.getBoolean(BackTapHook.PICK)
            // Native (ordinary) capture has the highest priority. When it already produced
            // text for this gesture, our forced capture must stand down entirely — otherwise
            // both paths fight over the bubble and it flickers. Native text is in sContent
            // before showMainFloat runs, while a forced pick is submitted with empty content.
            if (forced && !bundle.getBoolean(ScreenHoldReceiver.BALL_FALLBACK) && !(content.get(null) as? CharSequence).isNullOrBlank()) {
                L.d("ScreenHold", "forced pick yielded to native text capture")
                return
            }
            val hasImage = bundle.hasImage()
            val ballFallback = bundle.getBoolean(ScreenHoldReceiver.BALL_FALLBACK)
            val shot = imageWindow.fieldDeep("mScreenShot")?.get(imageWindow) as? Bitmap
            val ctx = self.selfCtx() ?: Runtime.ctx() ?: return
            val screenPick = !hasImage && !backTap && !ballFallback
            val allowOcr = screenPick && screenFallbackEnabled(ctx)
            if (screenPick && !allowOcr && (forced || fallback == null)) return
            val source = pick.callNoArgs("getInjectorToken")?.callNoArgs("getPkgName") as? String ?: return
            val top = topActivity.invoke(null, ctx) as? ComponentName
            if (!ballFallback && (top == null || top.packageName != source)) return
            val points = touchPoints(pick, bundle)
            fun hasNativeText() = isTextMode() && !(content.get(null) as? CharSequence).isNullOrBlank()
            // Keep real image picks and native single-finger text unchanged.
            if (allowOcr && !forced && !hasNativeText() && shot != null && points.isNotEmpty()) {
                touchFrame(ctx, shot, points)?.let { ready = imageWindow to Selection(null, it) }
            }

            if (forced && !bundle.getBoolean(ScreenHoldReceiver.BALL_FALLBACK) && !hasImage && points.isEmpty()) return
            fun enqueuePictureText(image: Bitmap, crop: Rect? = null) {
                ocrWorker.execute {
                    if (catcherResult.get(null) !== pick || image.isRecycled) return@execute
                    var owned: Bitmap? = null
                    val text = try {
                        val area = crop?.let { Rect(it) }
                        val bitmap = if (area == null) image else {
                            if (!area.intersect(0, 0, image.width, image.height)) return@execute
                            Bitmap.createBitmap(image, area.left, area.top, area.width(), area.height()).also {
                                if (it !== image) owned = it
                            }
                        }
                        readDisplayedImage(bitmap, ctx, cl)
                    } catch (e: Exception) {
                        L.w("Ocr", "picture bubble OCR: ${e.javaClass.simpleName}")
                        return@execute
                    } finally { owned?.recycle() }
                    if (text.isNotBlank()) main.post {
                        if (catcherResult.get(null) === pick && mainFloat.get(self) === imageWindow &&
                            !(hasImage && hasNativeText()) && !finished.getBoolean(null) &&
                            !showing.getBoolean(null) && topActivity.invoke(null, ctx) == top) {
                            splashFloat?.get(self)?.let { CopyDirectBubbleHook.onOcrText(it, text, null) }
                        }
                    }
                }
            }
            val pending = if (forced && (ballFallback || (!hasImage && !backTap))) splashFloat?.get(self) else null
            if (pending != null && classifying !== pending) {
                classifying = pending
                deferred = false
            }
            // showRecognizeFloatView replaces the native spinner and binds the click target from sIsTextMode.
            // Release it once, after the final type and crop are both staged for this pick.
            fun finishBubble(success: Boolean) {
                if (pending == null || classifying !== pending) return
                val requested = deferred
                classifying = null
                deferred = false
                if (Runtime.retired || catcherResult.get(null) !== pick || splashFloat?.get(self) !== pending ||
                    mainFloat.get(self) !== imageWindow || finished.getBoolean(null) || showing.getBoolean(null) ||
                    pending.fieldDeep("mIsFinishing")?.getBoolean(pending) == true) return
                if (!success) svc.method("cancelTask")?.invoke(self)
                else if (requested) showBubble?.invoke(pending)
            }
            if (ballFallback) {
                val screen = shot?.takeUnless { it.isRecycled } ?: run {
                    val recaptured = runCatching {
                        imageWindow.javaClass.methodAny("captureScreenshot")?.invoke(imageWindow)
                        val bitmap = imageWindow.fieldDeep("mScreenShot")?.get(imageWindow) as? Bitmap
                        if (bitmap != null && !bitmap.isRecycled) {
                            (imageWindow.fieldDeep("mScreenshotView")?.get(imageWindow) as? View)?.background =
                                android.graphics.drawable.BitmapDrawable(ctx.resources, bitmap)
                            bitmap
                        } else null
                    }.onFailure { L.w("IntentBall", "ordinary screenshot retry failed: $it") }.getOrNull()
                    if (recaptured != null) recaptured else {
                        L.w("IntentBall", "screenshot not ready; waiting before OCR")
                        val deadline = android.os.SystemClock.uptimeMillis() + 1200L
                        fun waitForScreenshot() {
                            if (Runtime.retired || catcherResult.get(null) !== pick) return
                            val readyShot = imageWindow.fieldDeep("mScreenShot")?.get(imageWindow) as? Bitmap
                            if (readyShot != null && !readyShot.isRecycled) {
                                submit(self, pick, bundle, imageWindow, null)
                            } else if (android.os.SystemClock.uptimeMillis() < deadline) {
                                main.postDelayed({ waitForScreenshot() }, 50L)
                            } else {
                                L.w("IntentBall", "ordinary screenshot unavailable after retry")
                                svc.method("cancelTask")?.invoke(self)
                            }
                        }
                        main.postDelayed({ waitForScreenshot() }, 50L)
                        return
                    }
                }
                val point = points.firstOrNull() ?: PointF(screen.width / 2f, screen.height / 2f).also {
                    L.w("IntentBall", "touch coordinate missing; using screenshot center")
                }
                ocrWorker.execute {
                    if (catcherResult.get(null) !== pick) return@execute
                    if (screen.isRecycled) {
                        main.post { finishBubble(false) }
                        return@execute
                    }
                    val density = ctx.resources.displayMetrics.density
                    val hit = runCatching {
                        scanPress(screen, point, ctx, cl)
                }.onFailure { L.w("IntentBall", "forced touch scan unavailable: $it") }
                        .getOrElse {
                            val half = (45 * density).roundToInt()
                            val safe = PointF(point.x.coerceIn(0f, (screen.width - 1).toFloat()),
                                point.y.coerceIn(0f, (screen.height - 1).toFloat()))
                            ForcedCaptureEngine.Match(null, Rect((safe.x-half).toInt(), (safe.y-half).toInt(),
                                (safe.x+half).toInt(), (safe.y+half).toInt()).apply { intersect(0, 0, screen.width, screen.height) })
                        }
                    val text = hit.text?.takeIf { it.isNotBlank() }
                    main.post {
                        runCatching {
                            if (Runtime.retired || catcherResult.get(null) !== pick || mainFloat.get(self) !== imageWindow ||
                                finished.getBoolean(null)) return@runCatching
                            if (showing.getBoolean(null)) return@runCatching
                            isText.setBoolean(null, text != null)
                            stageSelection(imageWindow, Selection(text, Rect(hit.bounds)))
                            finishBubble(true)
                            if (text != null) {
                                content.set(null, text)
                                segment.invoke(null, ctx, text, true)
                                splashFloat?.get(self)?.let { CopyDirectBubbleHook.onOcrText(it, text, text) }
                            }
                            L.i("IntentBall", "forced selection ready; OCR text=${text?.length ?: 0}")
                        }.onFailure {
                            finishBubble(false)
                            L.w("IntentBall", "fallback selection failed: $it")
                        }
                    }
                }
                return
            }
            if (hasNativeText()) return
            if (hasImage) {
                if (bundle.containsKey(MediaCaptureHook.X_MEDIA) || source == "com.twitter.android") return
                val original = bundle.getParcelable("viewBitmap") as? Bitmap ?: svc.method("getBitmap")?.invoke(null) as? Bitmap
                if (original != null && !original.isRecycled) enqueuePictureText(original)
                else if (shot != null) (bundle.getParcelable("view_rect") as? Rect)?.let { enqueuePictureText(shot, Rect(it)) }
                return
            }
            if (backTap) {
                val splash = splashFloat?.get(self) ?: return
                val screen = shot?.takeUnless { it.isRecycled } ?: run {
                    svc.method("cancelTask")?.invoke(self)
                    return
                }
                PopupHook.prepareBackTap(imageWindow)
                if (bundle.getBoolean(BackTapHook.OPEN_SELECTION)) {
                    main.post {
                        if (Runtime.retired || catcherResult.get(null) !== pick || mainFloat.get(self) !== imageWindow ||
                            finished.getBoolean(null) || showing.getBoolean(null)) return@post
                        runCatching {
                            if (topActivity.invoke(null, ctx) != top) {
                                svc.method("cancelTask")?.invoke(self)
                                return@runCatching
                            }
                            splash.javaClass.method("hideSplashFloatView", BOOL)?.invoke(splash, false)
                            show.invoke(self, false)
                        }.onFailure { L.w("ScreenHold", "open selection failed: $it") }
                    }
                    return
                }
                backTapBubble = splash
                backTapText = null
                backTapVisible = false
                fun deliver(text: String) {
                    if (Runtime.retired || catcherResult.get(null) !== pick || splashFloat.get(self) !== splash ||
                        finished.getBoolean(null) || showing.getBoolean(null) || backTapBubble !== splash ||
                        topActivity.invoke(null, ctx) != top) return
                    backTapText = text.takeIf { it.isNotBlank() }
                    showBackTapRules(splash)
                }
                ocrWorker.execute {
                    if (catcherResult.get(null) !== pick || screen.isRecycled) return@execute
                    val text = runCatching { readDisplayedImage(screen, ctx, cl) }.getOrDefault("")
                    main.post { deliver(text) }
                }
                return
            }
            val input = shot ?: return finishBubble(false)
            val deadline = if (forced) android.os.SystemClock.uptimeMillis() + FORCE_RETRY_MS else Long.MAX_VALUE
            ocrWorker.execute {
                var outline: java.util.concurrent.FutureTask<Unit>? = null
                var cropped: Bitmap? = null
                try {
                    if (catcherResult.get(null) !== pick || input.isRecycled) return@execute
                    val screen = Rect(0, 0, input.width, input.height)
                    val density = ctx.resources.displayMetrics.density
                    val semantic = fallback?.takeIf { it.target == top && it.points == points }?.hit?.let {
                        if (!it.bounds.intersect(screen)) return@let null
                        if (it.row) {
                            val pad = (3 * density).roundToInt()
                            if (!runCatching { LabelRows.tighten(input, it.bounds, points, pad) }.getOrDefault(false)) return@let null
                        }
                        Selection(it.text, it.bounds)
                    }
                    var result: Any? = null
                    val selection = semantic ?: run {
                        if (!allowOcr) return@execute
                        // A semantic hit needs neither the screenshot scan nor its edge buffers.
                        var frame: Rect? = null
                        if (forced) outline = forceFrameWorker.submit {
                            if (!Runtime.retired && catcherResult.get(null) === pick) {
                                frame = findImageFrame(input, points, forced = true)
                            }
                        }
                        val radius = (96 * density).roundToInt()
                        val vertical = forced && verticalTextGesture(points, TOUCH_REACH_DP * density)
                        // A single native miss only selects one nearby line. Keep the full
                        // screen for multi-line native grouping and as a fallback on a miss.
                        val probe = if (forced || points.size == 1) {
                            ForcedCaptureEngine.textBand(input, points, density).takeUnless { it.isEmpty } ?: screen
                        } else screen
                        val useLocated = forced && activeEngine(ctx) === PPOcrEngine
                        fun located(local: Bitmap, area: Rect): Selection? =
                            if (useLocated) locatedText(local, ctx, area, points) else null
                        fun systemHit(result: Any?, area: Rect): Selection? = result
                            ?.takeIf { points.isNotEmpty() }
                            ?.let { recognizeNear(it, ctx, area, points, strict = forced) }

                        val local = if (probe != screen) Bitmap.createBitmap(input, probe.left, probe.top, probe.width(), probe.height()) else input
                        if (local !== input) cropped = local
                        val localHit = located(local, probe)
                        result = if (localHit == null && (!useLocated || android.os.SystemClock.uptimeMillis() < deadline))
                            systemOcr(local, ctx, cl) else null
                        var hit = localHit ?: systemHit(result, probe)
                        if (catcherResult.get(null) !== pick || input.isRecycled) return@execute
                        if (!forced && hit == null && probe != screen) {
                            result = systemOcr(input, ctx, cl)
                            hit = systemHit(result, screen)
                        }
                        // If the full-width band missed, retry around the finger column.
                        if (hit == null && vertical && catcherResult.get(null) === pick && android.os.SystemClock.uptimeMillis() < deadline) {
                            val column = Rect(probe).apply {
                                left = maxOf(0, floor(points.minOf { it.x }).toInt() - radius)
                                right = minOf(input.width, ceil(points.maxOf { it.x }).toInt() + radius)
                            }
                            if (!column.isEmpty && column.width() < probe.width()) {
                                val focused = Bitmap.createBitmap(input, column.left, column.top, column.width(), column.height())
                                try {
                                    hit = located(focused, column) ?: if (android.os.SystemClock.uptimeMillis() < deadline) {
                                        systemHit(systemOcr(focused, ctx, cl), column)
                                    } else null
                                } finally { focused.recycle() }
                            }
                        }
                        val applied = if (forced) hit?.refine(input, density) else hit
                        if (forced && applied == null) {
                            outline?.get()
                            val bounds = frame ?: touchFrame(ctx, input, points, compact = true) ?: return@execute
                            Selection(null, bounds)
                        } else applied
                    }
                    val recognized = selection?.text ?: if (forced) "" else parseOcrText(result)
                    main.post {
                        runCatching {
                            if (Runtime.retired || (pending != null && classifying !== pending)) return@runCatching
                            if ((forced || semantic == null) && !screenFallbackEnabled(ctx)) return@runCatching
                            if (catcherResult.get(null) !== pick || topActivity.invoke(null, ctx) != top ||
                                mainFloat.get(self) !== imageWindow || finished.getBoolean(null)) return@runCatching
                            if (ready?.let { it.first === imageWindow && it.second.web } == true) return@runCatching
                            if (semantic != null && (!(content.get(null) as? CharSequence).isNullOrBlank() ||
                                pick.pickBundle("image_pick", "image_pick_mode")?.hasImage() == true)) return@runCatching
                            if (selection != null) {
                                if (showing.getBoolean(null)) {
                                    if (!forced) PopupHook.applyInitialText(cl, imageWindow, selection.rect, recognized, semantic != null)
                                    return@runCatching
                                }
                                originalWindow = if (semantic != null) imageWindow else null
                                if (forced || semantic != null) isText.setBoolean(null, selection.text != null)
                                stageSelection(imageWindow, selection)
                                finishBubble(true)
                                if (selection.text == null) enqueuePictureText(input, selection.rect)
                            }
                            if (recognized.isNotBlank()) splashFloat?.get(self)?.let { splash ->
                                CopyDirectBubbleHook.onOcrText(splash, recognized, recognized)
                            }
                        }.onFailure { L.w("Ocr", "local selection expired: ${it.javaClass.simpleName}") }
                    }
                } catch (e: Exception) {
                    L.w("Ocr", "local selection failed: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
                } finally {
                    outline?.cancel(false)
                    cropped?.recycle()
                    // Posted after delivery. An aborted task must never offer a guessed picture.
                    if (pending != null) main.post { finishBubble(false) }
                }
            }
        }

        api.hook(show).intercept { chain ->
            val self = chain.getThisObject()
            if (classifying != null && splashFloat?.get(self) === classifying) return@intercept null
            val task = ready
            ready = null
            runCatching {
                val window = mainFloat.get(self) ?: return@runCatching
                val selection = task?.takeIf { it.first === window }?.second
                    ?: return@runCatching
                window.fieldDeep("mPickedRect")?.set(window, Rect(selection.rect))
                if (selection.text != null && chain.getArg(0) == true) {
                    val ctx = self.selfCtx() ?: Runtime.ctx() ?: return@runCatching
                    content.set(null, selection.text)
                    // The sheet segments verbatim text locally, without the host recommendation API.
                    if (!isOriginal(window)) segment.invoke(null, ctx, selection.text, true)
                }
            }.onFailure { L.w("Ocr", "apply local selection failed: ${it.javaClass.simpleName}") }
            chain.proceed()
        }
        svc.methodAny("destroyFloatView")?.let { method ->
            api.hook(method).intercept { chain ->
                PortalIntentBall.dismiss()
                originalWindow = null
                classifying = null; deferred = false
                backTapBubble = null; backTapText = null; backTapVisible = false
                ready = null
                chain.proceed()
            }
        }
        // Only set during the synchronous startImage call for a confirmed node-only pick.
        var prepared: Fallback? = null
        api.hook(onText).intercept { chain ->
            val self = chain.getThisObject()
            val pick = chain.arg(0)
            val ctx = self?.selfCtx() ?: Runtime.ctx()
            val discardedLabel = runCatching {
                screenFallbackEnabled(ctx) && pick?.discardDouyinPlaybackLabel() == true
            }
                .onFailure { L.w("Ocr", "playback label filter unavailable: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            val result = chain.proceed()
            runCatching {
                if (self == null || pick == null) return@runCatching
                val bundle = pick.pickBundle("text_pick", "pick_mode") ?: return@runCatching
                if (bundle.containsKey(MediaCaptureHook.X_MEDIA)) return@runCatching
                val backTap = bundle.getBoolean(BackTapHook.PICK) || bundle.getBoolean(ScreenHoldReceiver.BALL_FALLBACK)
                // Do not take over native text or bypass presentation policy.
                if (!bundle.getCharSequence("viewContent").isNullOrBlank() ||
                    (!discardedLabel && bundle.getParcelableArray("touch_points").isNullOrEmpty()) ||
                    !(content.get(null) as? CharSequence).isNullOrBlank()) return@runCatching
                if (!backTap && !screenFallbackEnabled(ctx) && (ctx == null || !CaptureRequest.enabled(ctx))) return@runCatching
                fun showEmpty(fallback: Fallback?) {
                    runCatching present@{
                        if (Runtime.retired || catcherResult.get(null) !== pick || !finished.getBoolean(null) ||
                            !(content.get(null) as? CharSequence).isNullOrBlank() ||
                            pick.pickBundle("image_pick", "image_pick_mode")?.hasImage() == true ||
                            allowText.invoke(self, pick) != true) return@present
                        if (fallback != null && (topActivity.invoke(null, ctx) != fallback.target ||
                            touchPoints(pick, bundle) != fallback.points)) return@present
                        // With forced capture off, a miss must not start a screenshot or an empty bubble.
                        if (!backTap && !screenFallbackEnabled(ctx) && fallback == null) {
                            if (!bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)) begin(self, pick, bundle, ::showEmpty)
                            return@present
                        }
                        parsePoints.invoke(self, bundle)
                        if (bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)) {
                            // A screen pick has no source bitmap. Let initImageCard crop this task's
                            // screenshot instead of reusing either of the previous task's images.
                            svc.method("setBitmap", Bitmap::class.java)?.invoke(null, null)
                            svc.method("setBackupBitmap", Bitmap::class.java)?.invoke(null, null)
                        }
                        // Create the host loading view. Forced picks bind the result after classification.
                        prepared = fallback
                        try { startImage.invoke(self) } finally { prepared = null }
                    }.onFailure { L.w("Ocr", "empty text bubble unavailable: ${it.javaClass.simpleName}") }
                }
                main.post { showEmpty(null) }
            }.onFailure { L.w("Ocr", "text pick unavailable: ${it.javaClass.simpleName}") }
            result
        }
        for ((method, job, key) in listOf(
            Triple(startImage, "image_pick", "image_pick_mode"),
            Triple(startText, "text_pick", "pick_mode"),
        )) {
            api.hook(method).intercept { chain ->
                val pick = catcherResult.get(null)
                val self = chain.getThisObject()
                if (pick == null || self == null) return@intercept chain.proceed()
                if (method == startText && !(content.get(null) as? CharSequence).isNullOrBlank()) return@intercept chain.proceed()
                val bundle = runCatching {
                    val primary = pick.pickBundle(job, key)
                    if (method == startImage && isTextMode() && primary?.hasImage() != true) {
                        pick.pickBundle("text_pick", "pick_mode") ?: primary
                    } else primary
                }.getOrNull() ?: Bundle()
                if (bundle.getBoolean(MediaCaptureHook.WEB_PREVIEW)) return@intercept chain.proceed()
                val fallback = prepared?.takeIf { it.pick === pick && method == startImage }
                    ?: runCatching { begin(self, pick, bundle) }.getOrNull()
                val result = chain.proceed()
                runCatching {
                    if (catcherResult.get(null) !== pick) return@runCatching
                    if (method == startText && !(content.get(null) as? CharSequence).isNullOrBlank()) return@runCatching
                    val window = mainFloat.get(self) ?: return@runCatching
                    submit(self, pick, bundle, window, fallback)
                }.onFailure { L.w("Ocr", "pick OCR unavailable: ${it.javaClass.simpleName}") }
                result
            }
        }
        L.i("Ocr", "bubble-first local OCR hooks installed")
    }

    internal fun nativeImageBounds(window: Any, pick: Any, bundle: Bundle, ctx: Context): Rect? {
        val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap ?: return null
        if (shot.isRecycled) return null
        val screen = Rect(0, 0, shot.width, shot.height)
        (bundle.getParcelable("view_rect") as? Rect)?.let { supplied ->
            Rect(supplied).takeIf { it.intersect(screen) }?.let { return it }
        }
        val points = touchPoints(pick, bundle).filter { it.x >= 0 && it.x < shot.width && it.y >= 0 && it.y < shot.height }
        if (points.isEmpty()) return null
        return nativePressFrame(ctx, shot, points, bundle.containsKey("viewBitmap"))
    }

    // Native picks can carry only content and a coordinate, without a control rectangle.
    internal fun nativePressFrame(ctx: Context, shot: Bitmap, points: List<PointF>, bitmap: Boolean): Rect? =
        findImageFrame(shot, points, irregular = bitmap) ?: touchFrame(ctx, shot, points, compact = true)

    internal fun ballFrame(shot: Bitmap, point: PointF): Rect? = findImageFrame(shot, listOf(point), forced = true)

    private fun findImageFrame(shot: Bitmap, points: List<PointF>, irregular: Boolean = false, forced: Boolean = false): Rect? {
        if (shot.isRecycled || points.any { it.x < 0 || it.y < 0 || it.x >= shot.width || it.y >= shot.height }) return null
        // Subsample without filtering so a sharp border stays sharp; bound the work on large displays.
        val step = ((maxOf(shot.width, shot.height) + 479) / 480).coerceAtLeast(1)
        val width = if (forced) (shot.width + step - 1) / step else shot.width / step
        val height = if (forced) (shot.height + step - 1) / step else shot.height / step
        if (width < 16 || height < 16) return null
        val pixels = IntArray(width * height)
        val row = IntArray(shot.width)
        for (y in 0 until height) {
            shot.getPixels(row, 0, shot.width, 0, y * step, shot.width, 1)
            for (x in 0 until width) pixels[y * width + x] = row[x * step]
        }
        val touches = points.map { it.x.toInt() / step to it.y.toInt() / step }
        val outline = if (forced) ForceImageBounds.find(pixels, width, height, touches) else null
        val frame = outline ?: ImageBounds.find(pixels, width, height, touches, irregular) ?: return null
        val bottom = minOf(shot.height, frame.bottom * step)
        val left = frame.left * step
        val right = minOf(shot.width, frame.right * step)
        val top = frame.top * step
        val refinedBottom = if (forced && step > 1 && bottom < shot.height) {
            // The first sampled background row can be several pixels below the actual edge.
            val first = maxOf(top + 1, points.maxOf { it.y.toInt() } + 1, bottom - step + 1)
            if (first < bottom) {
                val rows = IntArray((bottom - first + 2) * shot.width)
                shot.getPixels(rows, 0, shot.width, 0, first - 1, shot.width, bottom - first + 2)
                val offset = ForceImageBounds.refineBottom(rows, shot.width, left, right, bottom - first + 1)
                first - 1 + offset
            } else bottom
        } else bottom
        return Rect(left, top, right, refinedBottom)
    }

    private fun screenFallbackEnabled(ctx: Context?) = Config.globalString(ctx, Config.SCREEN_HOLD) == "true"

    private fun Any.discardDouyinPlaybackLabel(): Boolean {
        val source = callNoArgs("getInjectorToken")?.callNoArgs("getPkgName") as? String
        val params = javaClass.getMethod("getParams", String::class.java).invoke(this, "text_pick") as? Map<*, *>
        val raw = params?.get("pick_mode")
        val label = if (raw is Bundle) raw.getCharSequence("viewContent") else raw as? CharSequence
        if (!isDouyinPlaybackLabel(source, label)) return false
        val fallback = (raw as? Bundle)?.let { Bundle(it) } ?: Bundle()
        fallback.putString("viewContent", "")
        fallback.remove("view_rect") // The supplied bounds belong to the playback control, not the text.
        fallback.putBoolean(ScreenHoldReceiver.FORCE_LOCAL, true)
        javaClass.getMethod("addContent", String::class.java, String::class.java, Any::class.java)
            .invoke(this, "text_pick", "pick_mode", fallback)
        L.d("Ocr", "discarded Douyin playback control label")
        return true
    }

    internal fun isDouyinPlaybackLabel(pkg: String?, label: CharSequence?): Boolean {
        if (pkg != "com.ss.android.ugc.aweme" && pkg != "com.ss.android.ugc.aweme.yyds") return false
        return when (label?.toString()?.filterNot { it.isWhitespace() }?.replace('，', ',')) {
            "暂停视频,按钮", "播放视频,按钮", "暂停播放,按钮", "继续播放,按钮" -> true
            else -> false
        }
    }

    private fun Any.pickBundle(job: String, key: String): Bundle? =
        (javaClass.getMethod("getParams", String::class.java).invoke(this, job) as? Map<*, *>)?.get(key) as? Bundle

    /**
     * The only engine-specific text source. Swapping engines means changing only this
     * function; every downstream path (selection, bubbles, copy-direct) stays untouched.
     */
    private fun activeEngine(ctx: Context): com.taplus.enhance.ocr.OcrEngine? {
        if (!Config.get(ctx, Config.PP_OCR)) return null
        OcrRegistry.install()
        return OcrEngines.active(ctx, Config.globalString(ctx, Config.OCR_ENGINE))
    }

    private fun engineText(bitmap: Bitmap, ctx: Context): String? {
        val engine = activeEngine(ctx) ?: return null
        return runCatching { engine.read(bitmap, ctx) }.getOrNull()
            ?.map { it.trim() }?.filter { it.isNotBlank() }
            ?.joinToString("\n")?.let(::repairOcrShareUrl)?.takeIf { it.isNotBlank() }
    }

    /** Turn any system OCR result into plain text; shared by every path and engine. */
    private fun parseOcrText(result: Any?): String =
        (result?.value("total_text") as? String).orEmpty().ifBlank {
            (result?.value("paragraphs") as? Array<*>)?.flatMap { paragraph ->
                (paragraph?.value("lines") as? Array<*>)?.mapNotNull { it?.value("line_text") as? String }.orEmpty()
            }?.joinToString("\n").orEmpty()
        }.let(::repairOcrShareUrl)

    internal fun scanPress(screen: Bitmap, point: PointF, ctx: Context, cl: ClassLoader): ForcedCaptureEngine.Match {
        val density = ctx.resources.displayMetrics.density
        return ForcedCaptureEngine.scan(screen, point, density) { local, area ->
            val located = if (activeEngine(ctx) === PPOcrEngine) {
                locatedText(local, ctx, area, listOf(point))
            } else null
            val match = located ?: systemOcr(local, ctx, cl)?.let {
                recognizeNear(it, ctx, area, listOf(point), strict = true)
            }
            match?.refine(screen, density)?.let { ForcedCaptureEngine.Match(it.text, it.rect) }
        }
    }

    internal fun readDisplayedImage(bitmap: Bitmap, ctx: Context, cl: ClassLoader): String =
        engineText(bitmap, ctx) ?: parseOcrText(systemOcr(bitmap, ctx, cl))

    private fun systemOcr(bitmap: Bitmap, ctx: Context, cl: ClassLoader): Any? = runCatching {
        val type = cl.cls(OCR_UTIL) ?: return@runCatching null
        val ability = type.getConstructor(Context::class.java).newInstance(ctx)
        type.getMethod("doOCR", Bitmap::class.java).invoke(ability, bitmap)
    }.getOrNull()

    private fun touchFrame(ctx: Context, shot: Bitmap, points: List<PointF>, compact: Boolean = false): Rect? {
        if (shot.isRecycled) return null
        val density = ctx.resources.displayMetrics.density
        val rx = ((if (compact) 76 else 120) * density).roundToInt()
        val ry = ((if (compact) 48 else 72) * density).roundToInt()
        return Rect(
            points.minOf { it.x }.toInt() - rx, points.minOf { it.y }.toInt() - ry,
            points.maxOf { it.x }.toInt() + rx, points.maxOf { it.y }.toInt() + ry,
        ).takeIf { it.intersect(0, 0, shot.width, shot.height) }
    }

    internal fun touchPoints(pick: Any, bundle: Bundle): List<PointF> {
        val points = bundle.getParcelableArray("touch_points")?.take(2).orEmpty().mapIndexedNotNull { i, value ->
            (value as? PointF)?.takeIf { it.x.isFinite() && it.y.isFinite() && (i == 0 || it.x != 0f || it.y != 0f) }
        }
        if (points.isNotEmpty()) return points
        val props = pick.callNoArgs("getPropertyMap") as? Map<*, *> ?: return emptyList()
        val coordinate = (props["coordinate"] as? String)?.split('-', limit = 2) ?: return emptyList()
        val x = coordinate.getOrNull(0)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: return emptyList()
        val y = coordinate.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: return emptyList()
        return listOf(PointF(x, y))
    }

    private fun Any.value(name: String) = javaClass.getField(name).get(this)

    private fun locatedText(bitmap: Bitmap, ctx: Context, area: Rect, points: List<PointF>): Selection? {
        val density = ctx.resources.displayMetrics.density
        val point = points.singleOrNull()?.let { PointF(it.x - area.left, it.y - area.top) }
        val lines = PPOcrEngine.readLocated(bitmap, ctx, point, OCR_SEARCH_DP * density).map { (text, bounds) ->
            Selection(text, Rect(bounds).apply { offset(area.left, area.top) })
        }
        return selectTextBlock(lines, points, density, strict = true)
    }

    private fun recognizeNear(result: Any, ctx: Context, crop: Rect, points: List<PointF>, strict: Boolean): Selection? {
        return selectTextBlock(systemLines(result, crop), points, ctx.resources.displayMetrics.density, strict)
    }

    internal fun browserLines(bitmap: Bitmap, ctx: Context, cl: ClassLoader): List<Pair<String, Rect>> {
        if (activeEngine(ctx) === PPOcrEngine) {
            val lines = PPOcrEngine.readLocated(bitmap, ctx, null, 0f)
            if (lines.isNotEmpty()) return lines
        }
        val result = systemOcr(bitmap, ctx, cl) ?: return emptyList()
        return systemLines(result, Rect(0, 0, bitmap.width, bitmap.height)).mapNotNull { line ->
            line.text?.let { it to line.rect }
        }
    }

    private fun systemLines(result: Any, crop: Rect): List<Selection> {
        val lines = mutableListOf<Selection>()
        for (paragraph in result.value("paragraphs") as? Array<*> ?: return emptyList()) {
            for (line in paragraph?.value("lines") as? Array<*> ?: continue) {
                if (line == null) continue
                val text = (line.value("line_text") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val poly = line.value("location")?.value("poly") as? FloatArray ?: continue
                if (poly.size < 6 || poly.size % 2 != 0) continue
                var left = poly[0]; var right = left
                var top = poly[1]; var bottom = top
                for (i in 2 until poly.size step 2) {
                    left = minOf(left, poly[i]); right = maxOf(right, poly[i])
                    top = minOf(top, poly[i + 1]); bottom = maxOf(bottom, poly[i + 1])
                }
                if (!left.isFinite() || !right.isFinite() || !top.isFinite() || !bottom.isFinite()) continue
                // Some TaiYi builds return normalized polygon coordinates instead of crop pixels.
                val normalized = left >= 0f && top >= 0f && right <= 1f && bottom <= 1f
                val sx = if (normalized) crop.width() else 1
                val sy = if (normalized) crop.height() else 1
                val rect = Rect(
                    crop.left + floor(left * sx).toInt(), crop.top + floor(top * sy).toInt(),
                    crop.left + ceil(right * sx).toInt(), crop.top + ceil(bottom * sy).toInt(),
                )
                if (rect.isEmpty || !rect.intersect(crop)) continue
                lines += Selection(text, rect)
            }
        }
        return lines
    }

    private fun verticalTextGesture(points: List<PointF>, reach: Float): Boolean {
        if (points.size != 2) return false
        val dx = kotlin.math.abs(points[0].x - points[1].x)
        val dy = kotlin.math.abs(points[0].y - points[1].y)
        return dy > maxOf(dx, reach * 4 / 3)
    }

    private fun selectVerticalText(lines: List<Selection>, points: List<PointF>, reach: Float): Selection? {
        val (upper, lower) = points.sortedBy { it.y }
        val span = lower.y - upper.y
        val rows = lines.filter { line ->
            val r = line.rect
            if (r.isEmpty || !line.text.orEmpty().any(Char::isLetterOrDigit)) return@filter false
            if (r.bottom < upper.y || r.top > lower.y) return@filter false
            val t = ((r.exactCenterY() - upper.y) / span).coerceIn(0f, 1f)
            val x = upper.x + (lower.x - upper.x) * t
            x >= r.left - reach && x <= r.right + reach
        }.sortedBy { it.rect.top }
        // One line is ambiguous in a picture (e.g. subtitles); let the normal hit test decide.
        if (rows.size < 2 || rows.last().rect.exactCenterY() - rows.first().rect.exactCenterY() <= reach) return null
        return combineRows(rows)
    }

    private fun distance(rect: Rect, point: PointF): Float {
        val dx = maxOf(rect.left - point.x, 0f, point.x - rect.right)
        val dy = maxOf(rect.top - point.y, 0f, point.y - rect.bottom)
        return dx * dx + dy * dy
    }

    private fun Selection.refine(bitmap: Bitmap, density: Float): Selection {
        val tight = PPOcrEngine.tightenLine(bitmap, rect)
        val margin = (2 * density).roundToInt()
        return copy(rect = Rect(tight).apply {
            inset(-margin, -margin)
            intersect(0, 0, bitmap.width, bitmap.height)
        })
    }

    private val wrappedLink = Regex("""(https?://[^\s]+/)\n([A-Za-z0-9._~%?=&+-]+)(?=\n|$)""", RegexOption.IGNORE_CASE)

    private fun combineRows(rows: List<Selection>): Selection {
        val bounds = Rect(rows.first().rect)
        rows.forEach { bounds.union(it.rect) }
        val text = rows.joinToString("\n") { it.text.orEmpty() }
        return Selection(repairOcrShareUrl(wrappedLink.replace(text, "$1$2")), bounds)
    }

    /** Keep a fixed column anchor. Compare the line pitch inside this column with
     * the white space between entries, so a short last line still belongs to its title. */
    private fun blockAt(seed: Selection, lines: List<Selection>, reach: Float): Selection {
        val anchor = seed.rect
        val rows = lines.filter { line ->
            val r = line.rect
            val h = minOf(anchor.height(), r.height())
            val overlap = minOf(anchor.right, r.right) - maxOf(anchor.left, r.left)
            val aligned = kotlin.math.abs(anchor.left - r.left) <= maxOf(reach, h * 0.85f) ||
                kotlin.math.abs((anchor.left + anchor.right) - (r.left + r.right)) <= h
            aligned && overlap >= minOf(anchor.width(), r.width()) * 0.55f &&
                maxOf(anchor.height(), r.height()) <= h * 1.9f
        }.sortedBy { it.rect.exactCenterY() }
        val at = rows.indexOf(seed)
        if (at < 0 || rows.size == 1) return seed
        fun pitch(i: Int) = rows[i + 1].rect.exactCenterY() - rows[i].rect.exactCenterY()
        fun sameEntry(i: Int): Boolean {
            val a = rows[i].rect
            val b = rows[i + 1].rect
            val height = (a.height() + b.height()) / 2f
            val step = pitch(i)
            if (step < height * 0.65f || step > maxOf(height * 1.95f, reach * 2)) return false
            // A larger gap than either neighbouring line spacing starts a new entry.
            val before = if (i > 0) pitch(i - 1) else Float.MAX_VALUE
            val after = if (i + 2 < rows.size) pitch(i + 1) else Float.MAX_VALUE
            return step <= maxOf(height * 1.35f, minOf(before, after) * 1.50f)
        }
        var first = at
        var last = at
        while (first > 0 && sameEntry(first - 1)) first--
        while (last < rows.lastIndex && sameEntry(last)) last++
        return if (first == last) seed else combineRows(rows.subList(first, last + 1))
    }

    private fun selectTextBlock(lines: List<Selection>, points: List<PointF>, density: Float, strict: Boolean): Selection? {
        if (points.isEmpty()) return null
        val search = OCR_SEARCH_DP * density
        val center = PointF(points.map { it.x }.average().toFloat(), points.map { it.y }.average().toFloat())
        if (strict) {
            val candidates = lines.filter { !it.rect.isEmpty && it.text.orEmpty().any(Char::isLetterOrDigit) }
            // Search the padding around a tap and the whole area between two fingers.
            // Keep the tighter line spacing for grouping so nearby labels stay separate.
            val reach = TOUCH_REACH_DP * density
            val left = points.minOf { it.x }
            val right = points.maxOf { it.x }
            val top = points.minOf { it.y }
            val bottom = points.maxOf { it.y }
            fun distanceToGesture(line: Selection): Float {
                val r = line.rect
                val dx = maxOf(r.left - right, 0f, left - r.right)
                val dy = maxOf(r.top - bottom, 0f, top - r.bottom)
                return dx * dx + dy * dy
            }
            val seed = candidates.filter { distanceToGesture(it) <= search * search }
                .minWithOrNull(compareBy({ distanceToGesture(it) }, { distance(it.rect, center) },
                    { it.rect.width() * it.rect.height() }))
            val block = seed?.let { blockAt(it, candidates, reach) }
            if (verticalTextGesture(points, reach)) {
                val range = selectVerticalText(candidates, points, reach)
                if (range != null && (block == null || !block.rect.contains(range.rect))) return range
            }
            return block
        }
        val seed = lines.filter { line -> points.any { distance(line.rect, it) <= search * search } }
            .minWithOrNull(compareBy({ line -> points.minOf { distance(line.rect, it) } }, { distance(it.rect, center) }))
            ?: lines.minByOrNull { distance(it.rect, center) }
                ?.takeIf { points.size == 2 && distance(it.rect, center) <= search * search } ?: return null
        if (points.size == 1) return seed

        fun adjacent(a: Rect, b: Rect): Boolean {
            val height = minOf(a.height(), b.height())
            val overlap = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val gap = maxOf(a.top, b.top) - minOf(a.bottom, b.bottom)
            return overlap >= minOf(a.width(), b.width()) * 0.5f &&
                gap >= -height * 0.3f && gap <= height * 0.8f
        }

        val remaining = lines.toMutableList().apply { remove(seed) }
        val block = mutableListOf(seed)
        var index = 0
        while (index < block.size) {
            val line = block[index++]
            val next = remaining.iterator()
            while (next.hasNext()) {
                val candidate = next.next()
                if (adjacent(line.rect, candidate.rect)) {
                    block += candidate
                    next.remove()
                }
            }
        }
        val bounds = Rect(seed.rect)
        block.forEach { bounds.union(it.rect) }
        val text = block.sortedWith(compareBy({ it.rect.top }, { it.rect.left })).joinToString("\n") { it.text.orEmpty() }
        return Selection(repairOcrShareUrl(text), bounds)
    }
}
