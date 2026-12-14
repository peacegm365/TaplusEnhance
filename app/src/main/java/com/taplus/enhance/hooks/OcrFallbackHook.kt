package com.taplus.enhance.hooks

import com.taplus.enhance.xposed.HostWorkers
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.taplus.enhance.accessibility.CaptureRequest
import com.taplus.enhance.accessibility.LabelRows
import com.taplus.enhance.config.Config
import com.taplus.enhance.copydirect.repairOcrShareUrl
import com.taplus.enhance.ocr.OcrEngines
import com.taplus.enhance.ocr.OcrRegistry
import com.taplus.enhance.ocr.PPOcrEngine
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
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
        main.removeCallbacksAndMessages(null)
        resetDelegate = null
        originalWindow = null
        ready = null
        imageFrame = null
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
    private data class Selection(val text: String?, val rect: Rect)
    private class Fallback(val target: ComponentName, val points: List<PointF>) {
        // Produced and consumed on the same serial worker.
        var hit: CaptureRequest.Hit? = null
    }

    private var originalWindow: Any? = null
    internal fun isOriginal(window: Any) = originalWindow === window
    private var ready: Pair<Any, Selection>? = null // Main thread only
    private data class ImageFrame(val window: Any, val rect: Rect, var initial: Rect? = null)
    private var imageFrame: ImageFrame? = null // Main thread only

    /** Apply once when switching to the image tab; a hand-adjusted frame always wins. */
    fun applyImageFrame(cl: ClassLoader, window: Any, card: Any) {
        val candidate = imageFrame?.takeIf { it.window === window } ?: return
        val initial = candidate.initial ?: return
        imageFrame = null
        applyFrame(cl, window, card, initial, candidate.rect)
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
        val showBubble = cl.cls("com.miui.contentextension.text.floatview.TaplusSplashFloatView")?.methodAny("showRecognizeFloatView")
        var classifying: Any? = null
        var deferred = false
        if (showBubble != null) api.hook(showBubble).intercept { chain ->
            if (classifying != null && chain.getThisObject() === classifying) {
                deferred = true
                null
            } else chain.proceed()
        }

        fun Bundle.hasImage() = containsKey("viewBitmap") || !getString("imgUrl").isNullOrBlank()

        // Check the touch before TaplusSplashFloatView covers the right side of the app.
        // The portal can prepare its screenshot while we wait for the reply on the worker.
        fun begin(self: Any, pick: Any, bundle: Bundle): Fallback? {
            if (Runtime.retired || bundle.hasImage() || !(content.get(null) as? CharSequence).isNullOrBlank()) return null
            val points = touchPoints(pick, bundle)
            if (points.isEmpty()) return null
            val ctx = self.selfCtx() ?: Runtime.ctx() ?: return null
            val top = topActivity.invoke(null, ctx) as? ComponentName ?: return null
            if (top.packageName != pick.callNoArgs("getInjectorToken")?.callNoArgs("getPkgName")) return null
            val fallback = Fallback(top, points)
            val until = SystemClock.uptimeMillis() + CaptureRequest.TIMEOUT_MS
            ocrWorker.execute {
                if (catcherResult.get(null) !== pick) return@execute
                fallback.hit = runCatching {
                    CaptureRequest.query(ctx, top, points, until)?.takeUnless { isDouyinPlaybackLabel(top.packageName, it.text) }
                }.onFailure { L.w("Capture", "fallback: ${it.javaClass.simpleName}") }.getOrNull()
            }
            return fallback
        }

        fun submit(self: Any, pick: Any, bundle: Bundle, imageWindow: Any, fallback: Fallback?) {
            if (Runtime.retired) return
            val forced = bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)
            // Native (ordinary) capture has the highest priority. When it already produced
            // text for this gesture, our forced capture must stand down entirely — otherwise
            // both paths fight over the bubble and it flickers. Native text is in sContent
            // before showMainFloat runs, while a forced pick is submitted with empty content.
            if (forced && !(content.get(null) as? String).isNullOrBlank()) {
                L.d("ScreenHold", "forced pick yielded to native text capture")
                return
            }
            val hasImage = bundle.hasImage()
            val shot = imageWindow.fieldDeep("mScreenShot")?.get(imageWindow) as? Bitmap
            val ctx = self.selfCtx() ?: Runtime.ctx() ?: return
            val source = pick.callNoArgs("getInjectorToken")?.callNoArgs("getPkgName") as? String ?: return
            val top = topActivity.invoke(null, ctx) as? ComponentName ?: return
            if (top.packageName != source) return
            val points = touchPoints(pick, bundle)
            val hasNativeText = isTextMode() && !(content.get(null) as? CharSequence).isNullOrBlank()
            if (!hasImage && !hasNativeText && shot != null && points.isNotEmpty()) {
                touchFrame(ctx, shot, points)?.let { ready = imageWindow to Selection(null, it) }
            }

            if (forced && !hasImage && points.isEmpty()) return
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
                            !finished.getBoolean(null) && !showing.getBoolean(null) && topActivity.invoke(null, ctx) == top) {
                            splashFloat?.get(self)?.let { CopyDirectBubbleHook.onOcrText(it, text, null) }
                        }
                    }
                }
            }
            if (hasImage) {
                val original = bundle.getParcelable("viewBitmap") as? Bitmap ?: svc.method("getBitmap")?.invoke(null) as? Bitmap
                if (original != null && !original.isRecycled) enqueuePictureText(original)
                else if (shot != null) (bundle.getParcelable("view_rect") as? Rect)?.let { enqueuePictureText(shot, Rect(it)) }
                return
            }
            if (hasNativeText) return
            val input = shot ?: return
            val pending = if (forced) splashFloat?.get(self) else null
            if (pending != null) { classifying = pending; deferred = false }
            val started = SystemClock.uptimeMillis()
            ocrWorker.execute {
                try {
                    if (catcherResult.get(null) !== pick || input.isRecycled) return@execute
                    val screen = Rect(0, 0, input.width, input.height)
                    val hit = fallback?.takeIf { it.target == top && it.points == points }?.hit
                    val semantic = hit?.let {
                        if (!it.bounds.intersect(screen)) return@let null
                        if (it.row) {
                            val pad = (3 * ctx.resources.displayMetrics.density).roundToInt()
                            if (!runCatching { LabelRows.tighten(input, it.bounds, points, pad) }.getOrDefault(false)) return@let null
                        }
                        Selection(it.text, it.bounds)
                    }
                    val applied = semantic ?: screenText(ctx, cl, input, screen, points, forced)
                    val picture = if (forced && applied == null) {
                        findImageFrame(input, points) ?: touchFrame(ctx, input, points, compact = true)
                    } else null
                    val recognized = applied?.text.orEmpty()
                    val backend = if (semantic != null) "accessibility" else if (picture != null) "picture" else "ocr"
                    L.d("Capture", "$backend after screenshot: ${SystemClock.uptimeMillis() - started} ms")
                    main.post {
                        runCatching {
                            if (catcherResult.get(null) !== pick || topActivity.invoke(null, ctx) != top ||
                                mainFloat.get(self) !== imageWindow || finished.getBoolean(null)) return@runCatching
                            if (picture != null) {
                                if (!showing.getBoolean(null)) {
                                    isText.setBoolean(null, false)
                                    ready = null
                                    imageFrame = ImageFrame(imageWindow, picture)
                                    enqueuePictureText(input, picture)
                                } else {
                                    isText.setBoolean(null, false)
                                    PopupHook.applyInitialPicture(cl, imageWindow, picture)
                                }
                                return@runCatching
                            }
                            if (applied != null && !applied.rect.isEmpty) {
                                originalWindow = if (semantic != null) imageWindow else null
                                if (forced || semantic != null) isText.setBoolean(null, true)
                                if (!showing.getBoolean(null)) ready = imageWindow to applied
                                else PopupHook.applyInitialText(cl, imageWindow, applied.rect, recognized, semantic != null)
                            }
                            if (recognized.isNotBlank()) splashFloat?.get(self)?.let { splash ->
                                CopyDirectBubbleHook.onOcrText(splash, recognized, recognized)
                            }
                        }.onFailure { L.w("Ocr", "local selection expired: ${it.javaClass.simpleName}") }
                    }
                } catch (e: Exception) {
                    L.w("Ocr", "local selection failed: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
                    // Keep the native bubble and its default touch frame on OCR failure.
                } finally {
                    if (pending != null) main.post {
                        if (classifying === pending) {
                            classifying = null
                            if (deferred && catcherResult.get(null) === pick && splashFloat?.get(self) === pending && !finished.getBoolean(null)) showBubble?.invoke(pending)
                            deferred = false
                        }
                    }
                }
            }
        }

        api.hook(show).intercept { chain ->
            val self = chain.getThisObject()
            val task = ready
            ready = null
            runCatching {
                val window = mainFloat.get(self) ?: return@runCatching
                val selection = task?.takeIf { it.first === window }?.second
                val image = imageFrame?.takeIf { it.window === window }
                if (selection == null && image == null) return@runCatching
                val frame = window.fieldDeep("mPickedRect") ?: return@runCatching
                val opensOnImage = chain.arg(0) == false && image != null
                val rect = if (opensOnImage) image?.rect else selection?.rect
                if (rect != null) frame.set(window, Rect(rect))
                if (opensOnImage) imageFrame = null
                else image?.initial = (frame.get(window) as? Rect)?.let { Rect(it) }
                if (chain.arg(0) == true && selection?.text != null) {
                    val ctx = self.selfCtx() ?: Runtime.ctx() ?: return@runCatching
                    content.set(null, selection.text)
                    // The sheet segments verbatim text locally. Keep it out of the host recommendation API.
                    if (!isOriginal(window)) segment.invoke(null, ctx, selection.text, true)
                }
            }.onFailure { L.w("Ocr", "apply local selection failed: ${it.javaClass.simpleName}") }
            chain.proceed()
        }
        svc.methodAny("destroyFloatView")?.let { method ->
            api.hook(method).intercept { chain ->
                originalWindow = null
                classifying = null; deferred = false
                ready = null
                imageFrame = null
                chain.proceed()
            }
        }
        api.hook(onText).intercept { chain ->
            val pick = chain.arg(0)
            val discardedLabel = runCatching { pick?.discardDouyinPlaybackLabel() == true }
                .onFailure { L.w("Ocr", "playback label filter unavailable: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
            val result = chain.proceed()
            runCatching {
                val self = chain.getThisObject() ?: return@runCatching
                if (pick == null) return@runCatching
                val bundle = pick.pickBundle("text_pick", "pick_mode") ?: return@runCatching
                // Do not take over native text or bypass presentation policy.
                if (!bundle.getString("viewContent").isNullOrBlank() ||
                    (!discardedLabel && bundle.getParcelableArray("touch_points").isNullOrEmpty()) ||
                    !(content.get(null) as? String).isNullOrBlank()) return@runCatching
                main.post {
                    runCatching {
                        if (Runtime.retired || catcherResult.get(null) !== pick || !finished.getBoolean(null) ||
                            !(content.get(null) as? String).isNullOrBlank() ||
                            allowText.invoke(self, pick) != true) return@runCatching
                        parsePoints.invoke(self, bundle)
                        if (bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)) {
                            // A screen pick has no source bitmap. Let initImageCard crop this task's
                            // screenshot instead of reusing either of the previous task's images.
                            svc.method("setBitmap", Bitmap::class.java)?.invoke(null, null)
                            svc.method("setBackupBitmap", Bitmap::class.java)?.invoke(null, null)
                        }
                        // Service is already in text mode; create its native text bubble even with no OCR result.
                        startImage.invoke(self)
                    }.onFailure { L.w("Ocr", "empty text bubble unavailable: ${it.javaClass.simpleName}") }
                }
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
                val fallback = runCatching { begin(self, pick, bundle) }.getOrNull()
                val result = chain.proceed()
                runCatching {
                    if (catcherResult.get(null) !== pick) return@runCatching
                    val window = mainFloat.get(self) ?: return@runCatching
                    submit(self, pick, bundle, window, fallback)
                }.onFailure { L.w("Ocr", "pick OCR unavailable: ${it.javaClass.simpleName}") }
                result
            }
        }
        L.i("Ocr", "bubble-first local OCR hooks installed")
    }

    /** An empty rect keeps the ordinary full-text bubble when the engine has no located line. */
    private fun screenText(
        ctx: Context, cl: ClassLoader, input: Bitmap, screen: Rect, points: List<PointF>, forced: Boolean,
    ): Selection? {
        val density = ctx.resources.displayMetrics.density
        val probe = if (forced) {
            // Include both fingers and their surrounding lines, even for a wide gesture.
            val radius = (96 * density).roundToInt()
            Rect(0, floor(points.minOf { it.y }).toInt() - radius, input.width,
                ceil(points.maxOf { it.y }).toInt() + radius).also { if (!it.intersect(screen)) return null }
        } else screen
        val local = if (probe == screen) input else
            Bitmap.createBitmap(input, probe.left, probe.top, probe.width(), probe.height())
        try {
            val lines = if (forced && activeEngine(ctx) === PPOcrEngine) {
                PPOcrEngine.readLocated(local, ctx).map { (text, bounds) ->
                    Selection(text, Rect(bounds).apply { offset(probe.left, probe.top) })
                }
            } else emptyList()
            val localHit = if (lines.isNotEmpty()) selectTextBlock(lines, points, 4 * density, strict = true) else null
            // A detected line elsewhere in the strip does not mean this engine read the target.
            val result = if (localHit == null) systemOcr(local, ctx, cl) else null
            val hit = localHit ?: result?.takeIf { points.isNotEmpty() }
                ?.let { recognizeNear(it, ctx, probe, points, if (forced) 4 else 32, strict = forced) }
            if (!forced) return hit ?: Selection(parseOcrText(result), Rect())
            val pad = (2 * density).roundToInt()
            hit?.rect?.apply {
                inset(-pad, -pad)
                intersect(screen)
            }
            return hit
        } finally {
            if (local !== input) local.recycle()
        }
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
        // The native result may contain only a bitmap and a coordinate in the property map.
        return findImageFrame(shot, points, irregular = bundle.containsKey("viewBitmap")) ?: touchFrame(ctx, shot, points, compact = true)
    }

    private fun findImageFrame(shot: Bitmap, points: List<PointF>, irregular: Boolean = false): Rect? {
        if (shot.isRecycled || points.any { it.x < 0 || it.y < 0 || it.x >= shot.width || it.y >= shot.height }) return null
        // Subsample without filtering so a sharp border stays sharp; bound the work on large displays.
        val step = ((maxOf(shot.width, shot.height) + 479) / 480).coerceAtLeast(1)
        val width = shot.width / step
        val height = shot.height / step
        if (width < 16 || height < 16) return null
        val pixels = IntArray(width * height)
        val row = IntArray(shot.width)
        for (y in 0 until height) {
            shot.getPixels(row, 0, shot.width, 0, y * step, shot.width, 1)
            for (x in 0 until width) pixels[y * width + x] = row[x * step]
        }
        val frame = ImageBounds.find(pixels, width, height, points.map { it.x.toInt() / step to it.y.toInt() / step }, irregular) ?: return null
        return Rect(frame.left * step, frame.top * step, minOf(shot.width, frame.right * step), minOf(shot.height, frame.bottom * step))
    }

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

    private fun isDouyinPlaybackLabel(pkg: String?, label: CharSequence?): Boolean {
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

    private fun touchPoints(pick: Any, bundle: Bundle): List<PointF> {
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

    private fun recognizeNear(result: Any, ctx: Context, crop: Rect, points: List<PointF>, reachDp: Int, strict: Boolean): Selection? {
        val lines = mutableListOf<Selection>()
        for (paragraph in result.value("paragraphs") as? Array<*> ?: return null) {
            for (line in paragraph?.value("lines") as? Array<*> ?: continue) {
                if (line == null) continue
                val text = (line.value("line_text") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val poly = line.value("location")?.value("poly") as? FloatArray ?: continue
                if (poly.size < 6 || poly.size % 2 != 0 || poly.any { !it.isFinite() }) continue
                val xs = poly.filterIndexed { i, _ -> i % 2 == 0 }
                val ys = poly.filterIndexed { i, _ -> i % 2 != 0 }
                // Some TaiYi builds return normalized polygon coordinates instead of crop pixels.
                val normalized = poly.all { it in 0f..1f }
                val sx = if (normalized) crop.width() else 1
                val sy = if (normalized) crop.height() else 1
                val rect = Rect(
                    crop.left + floor(xs.min() * sx).toInt(), crop.top + floor(ys.min() * sy).toInt(),
                    crop.left + ceil(xs.max() * sx).toInt(), crop.top + ceil(ys.max() * sy).toInt(),
                )
                if (rect.isEmpty || !rect.intersect(crop)) continue
                lines += Selection(text, rect)
            }
        }
        return selectTextBlock(lines, points, reachDp * ctx.resources.displayMetrics.density, strict)
    }

    private fun selectTextBlock(lines: List<Selection>, points: List<PointF>, reach: Float, strict: Boolean): Selection? {
        fun distance(rect: Rect, point: PointF): Float {
            val dx = maxOf(rect.left - point.x, 0f, point.x - rect.right)
            val dy = maxOf(rect.top - point.y, 0f, point.y - rect.bottom)
            return dx * dx + dy * dy
        }
        val center = PointF(points.map { it.x }.average().toFloat(), points.map { it.y }.average().toFloat())
        fun adjacent(a: Rect, b: Rect): Boolean {
            val height = minOf(a.height(), b.height())
            val overlap = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val gap = maxOf(a.top, b.top) - minOf(a.bottom, b.bottom)
            val aligned = overlap >= minOf(a.width(), b.width()) * 0.5f ||
                (strict && overlap >= 0 && kotlin.math.abs(a.left - b.left) <= height)
            return aligned &&
                gap >= -height * 0.3f && gap <= height * (if (strict) 1.1f else 0.8f)
        }
        val seed = if (strict) {
            val candidates = lines.filter { !it.rect.isEmpty && it.text.orEmpty().any(Char::isLetterOrDigit) }
            fun at(point: PointF): Selection? {
                val nearest = candidates.minByOrNull { distance(it.rect, point) }
                if (nearest != null && distance(nearest.rect, point) == 0f) return nearest
                return candidates.filter { line ->
                    if (line.text.orEmpty().count(Char::isLetterOrDigit) < 2) return@filter false
                    val r = line.rect
                    val dx = maxOf(r.left - point.x, 0f, point.x - r.right)
                    val dy = maxOf(r.top - point.y, 0f, point.y - r.bottom)
                    // A short UI label can be tapped slightly off its glyphs, not anywhere in its row.
                    dx <= maxOf(reach, minOf(3 * reach, r.height() * 0.6f)) &&
                        dy <= maxOf(reach, minOf(4 * reach, r.height() * 0.8f))
                }.minByOrNull { distance(it.rect, point) }
            }
            at(center) ?: run {
                // Settings/list rows can have more whitespace than OCR lines in a paragraph.
                // Require two aligned text rows around the touch; only select the closer row
                // when the gap is too large to merge as one paragraph.
                val column = candidates.filter { line ->
                    center.x >= line.rect.left - reach && center.x <= line.rect.right + reach &&
                        line.text.orEmpty().count(Char::isLetterOrDigit) >= 2
                }
                val above = column.filter { it.rect.bottom <= center.y }.maxByOrNull { it.rect.bottom }
                val below = column.filter { it.rect.top >= center.y }.minByOrNull { it.rect.top }
                if (above != null && below != null && (adjacent(above.rect, below.rect) ||
                        (kotlin.math.abs(above.rect.left - below.rect.left) <= 2 * reach &&
                            below.rect.top - above.rect.bottom <= minOf(
                                16 * reach, 3f * minOf(above.rect.height(), below.rect.height()),
                            )))) {
                    minOf(above, below, compareBy { distance(it.rect, center) })
                } else null
            } ?: points.takeIf { it.size == 2 }?.mapNotNull(::at)?.minByOrNull { distance(it.rect, center) }
        } else {
            lines.filter { line -> points.any { distance(line.rect, it) <= reach * reach } }
                .minWithOrNull(compareBy({ line -> points.minOf { distance(line.rect, it) } }, { distance(it.rect, center) }))
                ?: lines.minByOrNull { distance(it.rect, center) }
                    ?.takeIf { points.size == 2 && distance(it.rect, center) <= reach * reach }
        } ?: return null
        if (!strict && points.size == 1) return seed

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
