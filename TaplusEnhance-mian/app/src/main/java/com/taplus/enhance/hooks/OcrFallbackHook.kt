package com.taplus.enhance.hooks

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.os.Handler
import android.os.Looper
import com.taplus.enhance.config.Config
import com.taplus.enhance.ocr.OcrEngines
import com.taplus.enhance.ocr.OcrRegistry
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Local OCR for a host pick with a touch point but no native text. */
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

    private val ocrWorker = Executors.newSingleThreadExecutor()
    private data class Selection(val text: String?, val rect: Rect)
    private var ready: Pair<Any, Selection>? = null // Main thread only
    private data class ImageFrame(val window: Any, val rect: Rect, var initial: Rect? = null)
    private var imageFrame: ImageFrame? = null // Main thread only

    /** Apply once when switching to the image tab; a hand-adjusted frame always wins. */
    fun applyImageFrame(cl: ClassLoader, window: Any, card: Any) {
        val candidate = imageFrame?.takeIf { it.window === window } ?: return
        val initial = candidate.initial ?: return
        imageFrame = null
        runCatching {
            val field = window.fieldDeep("mPickedRect") ?: return
            if (field.get(window) != initial) return
            val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return
            val shape = window.fieldDeep("mShapeFactory")?.get(window) ?: return
            val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap ?: return
            if (shot.isRecycled) return
            val change = shape.javaClass.methodAny("notifyShapeChanged") ?: return
            val crop = shape.javaClass.method("getPartialBitmap", Bitmap::class.java) ?: return
            val setBitmap = cl.cls(SVC)?.method("setBitmap", Bitmap::class.java) ?: return
            val refresh = card.javaClass.method("doRefreshImage", BOOL, BOOL) ?: return
            val rect = Rect(candidate.rect)
            change.invoke(shape, rect, view)
            val bitmap = crop.invoke(shape, shot) as? Bitmap
            if (bitmap == null) {
                change.invoke(shape, initial, view)
                return
            }
            field.set(window, rect)
            setBitmap.invoke(null, bitmap)
            refresh.invoke(card, false, false)
            view.invalidate()
        }.onFailure { L.w("Ocr", "image frame unavailable: ${it.javaClass.simpleName}") }
    }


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

        val bitmap = svc.method("getBitmap") ?: return
        val startText = svc.method("startPickTextTask") ?: return
        val textMode = svc.method("isTextMode") ?: return
        fun isTextMode() = textMode.invoke(null) == true

        fun submit(self: Any, pick: Any, bundle: Bundle, imageWindow: Any) {
            val forced = bundle.getBoolean(ScreenHoldReceiver.FORCE_LOCAL)
            // Native (ordinary) capture has the highest priority. When it already produced
            // text for this gesture, our forced capture must stand down entirely — otherwise
            // both paths fight over the bubble and it flickers. Native text is in sContent
            // before showMainFloat runs, while a forced pick is submitted with empty content.
            if (forced && !(content.get(null) as? String).isNullOrBlank()) {
                L.d("ScreenHold", "forced pick yielded to native text capture")
                return
            }
            val hasImage = bundle.containsKey("viewBitmap") || !bundle.getString("imgUrl").isNullOrBlank()
            val shot = imageWindow.fieldDeep("mScreenShot")?.get(imageWindow) as? Bitmap
            val ctx = self.selfCtx() ?: Runtime.ctx() ?: return
            val source = pick.callNoArgs("getInjectorToken")?.callNoArgs("getPkgName") as? String ?: return
            val top = topActivity.invoke(null, ctx) as? ComponentName ?: return
            if (top.packageName != source) return
            val points = touchPoints(pick, bundle)
            val hasNativeText = isTextMode() && !(content.get(null) as? String).isNullOrBlank()
            // Keep real image picks and native single-finger text unchanged.
            val useTouchFrame = !hasImage && (!hasNativeText || points.size == 2)
            if (hasImage && shot != null && !shot.isRecycled) {
                val frame = (bundle.getParcelable("view_rect") as? Rect)?.let { Rect(it) }
                if (frame != null && !frame.isEmpty && frame.intersect(0, 0, shot.width, shot.height)) {
                    ready = imageWindow to Selection(null, frame)
                }
            } else if (useTouchFrame && !hasNativeText && shot != null && points.isNotEmpty()) {
                touchFrame(ctx, shot, points)?.let { ready = imageWindow to Selection(null, it) }
            }

            val image = if (hasImage) bitmap.invoke(null) as? Bitmap else null
            val input = image?.takeUnless { it.isRecycled } ?: shot ?: return
            ocrWorker.execute {
                // A forced pick may point at either kind of content. Decide first: an image
                // opens the image tab right away, text keeps the text bubble path.
                if (forced && !hasImage && shot != null && points.isNotEmpty() && catcherResult.get(null) === pick) {
                    val bounds = runCatching { findImageFrame(shot, points) }.getOrNull()
                    val crop = touchCrop(shot, points, ctx.resources.displayMetrics.density)
                    val picture = bounds?.takeIf { isPicture(crop) }
                    crop?.recycle()
                    if (picture != null) {
                        // Open the picture first, then read it: the text inside feeds the
                        // copy-direct bubbles, so it arrives as a second wave.
                        main.post {
                            runCatching {
                                if (catcherResult.get(null) !== pick || mainFloat.get(self) !== imageWindow ||
                                    showing.getBoolean(null) || finished.getBoolean(null)) return@runCatching
                                imageFrame = ImageFrame(imageWindow, picture)
                                // A forced pick arrives in text mode; switch the service so the
                                // pick opens on the image tab with the picture frame applied.
                                content.set(null, "")
                                startImage.invoke(self)
                                L.i("Ocr", "forced pick opened as image; frame=$picture")
                            }.onFailure { L.w("Ocr", "image pick handoff: ${it.javaClass.simpleName}") }
                        }
                        val frame = runCatching {
                            Bitmap.createBitmap(shot, picture.left, picture.top,
                                picture.width().coerceAtMost(shot.width), picture.height().coerceAtMost(shot.height))
                        }.getOrNull()
                        frame?.takeIf { !it.isRecycled }?.let { region ->
                            // Same text source as the main path; the picture frame comes
                            // from the touch, so no polygon selection is needed here.
                            val text = ocrText(region, ctx, cl)?.takeIf { it.isNotBlank() }
                            region.recycle()
                            if (text == null) return@execute
                            main.post {
                                runCatching {
                                    if (catcherResult.get(null) !== pick || topActivity.invoke(null, ctx) != top ||
                                        mainFloat.get(self) !== imageWindow || finished.getBoolean(null)) return@runCatching
                                    splashFloat?.get(self)?.let { splash ->
                                        CopyDirectBubbleHook.onOcrText(splash, text, text)
                                    }
                                    L.i("Ocr", "picture OCR finished; text=${text.isNotBlank()}")
                                }.onFailure { L.w("Ocr", "picture OCR expired: ${it.javaClass.simpleName}") }
                            }
                        }
                        return@execute
                    }
                    // Text, or no clear boundary: keep the frame ready for the image tab.
                    bounds?.let { rect ->
                        main.post {
                            if (catcherResult.get(null) === pick && mainFloat.get(self) === imageWindow &&
                                !showing.getBoolean(null) && !finished.getBoolean(null)) {
                                imageFrame = ImageFrame(imageWindow, rect)
                            }
                        }
                    }
                }
                var cropped: Bitmap? = null
                try {
                    if (catcherResult.get(null) !== pick || input.isRecycled) return@execute
                    val region = if (forced) {
                        if (points.isEmpty()) return@execute
                        touchFrame(ctx, input, points, wide = points.size == 2) ?: return@execute
                    } else Rect(0, 0, input.width, input.height)
                    val local = if (forced) Bitmap.createBitmap(input, region.left, region.top, region.width(), region.height()) else input
                    if (local !== input) cropped = local
                    // Only the text source is engine-specific. The system engine still runs
                    // to supply polygons for selection; downstream is identical for every engine.
                    val externalText = engineText(local, ctx)
                    if (externalText != null) {
                        L.d("Ocr", "external OCR read ${externalText.lines().size} lines; handoff to the system path")
                    }
                    val type = cl.cls(OCR_UTIL) ?: return@execute
                    val ability = type.getConstructor(Context::class.java).newInstance(ctx)
                    // Long links are broken mid-token at screen width; a wider crop lets the engine
                    // see the whole line and report it as one run. Keep both and prefer the better one.
                    val crop = local
                    var result = type.getMethod("doOCR", Bitmap::class.java).invoke(ability, crop)
                    // A line running past the crop is broken mid-token, and a small crop is read at a
                    // size the engine handles poorly. Retry wider, then upscaled; keep the better result.
                    var selectionRegion = region
                    if (forced && crop === cropped) {
                        if (usable(result)) {
                            val wide = Rect(region.left, region.top,
                                (region.left + region.width() * 2).coerceAtMost(shot?.width ?: 0), region.bottom)
                            if (wide.width() > region.width()) {
                                val widened = Bitmap.createBitmap(shot ?: return@execute, wide.left, wide.top, wide.width(), wide.height())
                                try {
                                    val widerResult = type.getMethod("doOCR", Bitmap::class.java).invoke(ability, widened)
                                    if (usable(widerResult)) {
                                        result = widerResult
                                        selectionRegion = wide
                                    }
                                } finally {
                                    widened.recycle()
                                }
                            }
                        } else {
                            val scaled = upscale(crop)
                            if (scaled != null) {
                                try {
                                    val scaledResult = type.getMethod("doOCR", Bitmap::class.java).invoke(ability, scaled)
                                    if (usable(scaledResult)) result = scaledResult
                                } finally {
                                    scaled.recycle()
                                }
                            }
                        }
                    }
                    val systemText = parseOcrText(result)
                    // The text source wins; the system engine still supplies the polygons
                    // the selection frame is built from.
                    val text = externalText ?: systemText
                    val selection = if (result != null && useTouchFrame && points.isNotEmpty()) {
                        recognizeNear(result, ctx, selectionRegion, points)
                    } else null
                    main.post {
                        runCatching {
                            if (catcherResult.get(null) !== pick || topActivity.invoke(null, ctx) != top ||
                                showing.getBoolean(null) || mainFloat.get(self) !== imageWindow ||
                                finished.getBoolean(null)) return@runCatching
                            // A selection from an external source carries the words that were read, so
                            // the sheet and the copy path never show text from a different engine.
                            val applied = selection?.let {
                                if (externalText == null) it else it.copy(text = externalText)
                            } ?: (externalText?.let { Selection(it, region) })
                            if (applied != null) ready = imageWindow to applied
                            if (forced) {
                                L.d("ScreenHold", "local OCR ready for bubble click; matched=${selection != null}")
                            }
                            // When the external engine supplies the text, its own words win;
                            // the system polygons only give the frame its bounds.
                            val recognized = applied?.text?.takeIf { it.isNotBlank() }
                                ?: text.ifBlank { selection?.text.orEmpty() }
                            // No line matched the touch, but text was still read. Keep the
                            // crop as the frame so the sheet shows those words instead of
                            // an empty selection that only refreshes after a drag.
                            if (applied == null && forced && recognized.isNotBlank()) {
                                ready = imageWindow to Selection(recognized, region)
                            }
                            if (recognized.isNotBlank()) splashFloat?.get(self)?.let { splash ->
                                // Native text owns its search bubble. A forced pick only searches the selected block.
                                val searchText = when {
                                    hasNativeText -> null
                                    forced -> applied?.text
                                    else -> applied?.text ?: recognized
                                }
                                CopyDirectBubbleHook.onOcrText(splash, recognized, searchText)
                            }
                            L.i("Ocr", "local pick OCR finished; text=${recognized.isNotBlank()}")
                        }.onFailure { L.w("Ocr", "local selection expired: ${it.javaClass.simpleName}") }
                    }
                } catch (e: Exception) {
                    L.w("Ocr", "local selection failed: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}")
                    // Keep the native bubble and its default touch frame on OCR failure.
                } finally {
                    cropped?.recycle()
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
                    segment.invoke(null, ctx, selection.text, true)
                }
            }.onFailure { L.w("Ocr", "apply local selection failed: ${it.javaClass.simpleName}") }
            chain.proceed()
        }
        svc.methodAny("destroyFloatView")?.let { method ->
            api.hook(method).intercept { chain ->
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
                        if (catcherResult.get(null) !== pick || !finished.getBoolean(null) ||
                            !(content.get(null) as? String).isNullOrBlank() ||
                            allowText.invoke(self, pick) != true) return@runCatching
                        parsePoints.invoke(self, bundle)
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
                val result = chain.proceed()
                runCatching {
                    val self = chain.getThisObject() ?: return@runCatching
                    val window = mainFloat.get(self) ?: return@runCatching
                    if (pick == null) return@runCatching
                    val bundle = if (method == startImage && isTextMode()) {
                        pick.pickBundle("text_pick", "pick_mode") ?: pick.pickBundle(job, key)
                    } else pick.pickBundle(job, key)

                    submit(self, pick, bundle ?: Bundle(), window)
                }.onFailure { L.w("Ocr", "pick OCR unavailable: ${it.javaClass.simpleName}") }
                result
            }
        }
        L.i("Ocr", "bubble-first local OCR hooks installed")
    }

    /** Square crop around the touch, kept inside the shot. */
    private fun touchCrop(shot: Bitmap, points: List<PointF>, density: Float): Bitmap? {
        if (shot.isRecycled) return null
        val x = points.map { it.x }.average().toFloat()
        val y = points.map { it.y }.average().toFloat()
        val reach = 96 * density.coerceAtLeast(1f)
        val left = (x - reach).toInt().coerceIn(0, maxOf(0, shot.width - 1))
        val top = (y - reach).toInt().coerceIn(0, maxOf(0, shot.height - 1))
        val right = (x + reach).toInt().coerceAtMost(shot.width)
        val bottom = (y + reach).toInt().coerceAtMost(shot.height)
        if (right - left < 24 || bottom - top < 24) return null
        return runCatching { Bitmap.createBitmap(shot, left, top, right - left, bottom - top) }.getOrNull()
    }

    /**
     * Text is high-contrast strokes on a background; a picture is mostly smooth. Count edges
     * on a coarse grid and call it a picture when almost none of the cells change much.
     */
    private fun isPicture(crop: Bitmap?): Boolean {
        val source = crop?.takeIf { !it.isRecycled && it.width >= 16 && it.height >= 16 } ?: return false
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        var busy = 0
        var cells = 0
        for (y in 1 until source.height - 1 step 4) {
            for (x in 1 until source.width - 1 step 4) {
                val at = y * source.width + x
                val centre = pixels[at]
                var spread = 0
                for (offset in intArrayOf(-source.width, source.width, -1, 1)) {
                    val grey = luminance(centre)
                    val neighbour = luminance(pixels[at + offset])
                    if (kotlin.math.abs(grey - neighbour) > 40) spread++
                }
                if (spread > 0) busy++
                cells++
            }
        }
        if (cells == 0) return false
        return busy.toFloat() / cells < 0.18f
    }

    private fun luminance(color: Int): Int =
        ((color shr 16 and 0xFF) * 299 + (color shr 8 and 0xFF) * 587 + (color and 0xFF) * 114) / 1000

    private fun findImageFrame(shot: Bitmap, points: List<PointF>): Rect? {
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
        val frame = ImageBounds.find(pixels, width, height, points.map { it.x.toInt() / step to it.y.toInt() / step }) ?: return null
        return Rect(frame.left * step, frame.top * step, frame.right * step, frame.bottom * step)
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
    private fun engineText(bitmap: Bitmap, ctx: Context): String? {
        if (!Config.get(ctx, Config.PP_OCR)) return null
        OcrRegistry.install()
        val engine = OcrEngines.active(ctx, Config.globalString(ctx, Config.OCR_ENGINE))
            ?: return null
        return engine.read(bitmap, ctx)
            ?.map { it.trim() }?.filter { it.isNotBlank() }
            ?.joinToString("\n")?.takeIf { it.isNotBlank() }
    }

    /** Turn any system OCR result into plain text; shared by every path and engine. */
    private fun parseOcrText(result: Any?): String =
        (result?.value("total_text") as? String).orEmpty().ifBlank {
            (result?.value("paragraphs") as? Array<*>)?.flatMap { paragraph ->
                (paragraph?.value("lines") as? Array<*>)?.mapNotNull { it?.value("line_text") as? String }.orEmpty()
            }?.joinToString("\n").orEmpty()
        }

    /** The system engine as a text source, for crops without polygon selection. */
    private fun systemOcrText(bitmap: Bitmap, ctx: Context, cl: ClassLoader): String? = runCatching {
        val type = cl.cls(OCR_UTIL) ?: return@runCatching null
        val ability = type.getConstructor(Context::class.java).newInstance(ctx)
        parseOcrText(type.getMethod("doOCR", Bitmap::class.java).invoke(ability, bitmap))
            .takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Single text entry for both picture and text picks: external source, then system. */
    private fun ocrText(bitmap: Bitmap, ctx: Context, cl: ClassLoader): String? =
        engineText(bitmap, ctx)?.takeIf { it.isNotBlank() } ?: systemOcrText(bitmap, ctx, cl)

    private fun upscale(bitmap: Bitmap?): Bitmap? {
        val source = bitmap?.takeIf { !it.isRecycled && it.width in 1..4096 && it.height in 1..4096 } ?: return null
        val scale = (1600f / maxOf(source.width, source.height)).let { if (it > 2f) 2f else it }
        if (scale <= 1f) return null
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        return runCatching {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { scaled ->
                Canvas(scaled).apply {
                    drawBitmap(source, null,
                        android.graphics.Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
                }
            }
        }.getOrNull()
    }

    /** A result is usable when it carries lines with text and polygon coordinates. */
    private fun usable(result: Any?): Boolean {
        val paragraphs = result?.value("paragraphs") as? Array<*> ?: return false
        for (paragraph in paragraphs) {
            val lines = paragraph?.value("lines") as? Array<*> ?: continue
            for (line in lines) {
                val poly = line?.value("location")?.value("poly") as? FloatArray
                val content = line?.value("line_text") as? String
                if (content != null && content.isNotBlank() && poly != null && poly.size >= 6) return true
            }
        }
        return false
    }

    private fun touchFrame(ctx: Context, shot: Bitmap, points: List<PointF>, wide: Boolean = false): Rect? {
        if (shot.isRecycled) return null
        val density = ctx.resources.displayMetrics.density
        val rx = ((if (wide) 240 else 120) * density).roundToInt()
        val ry = ((if (wide) 200 else 72) * density).roundToInt()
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

    private fun recognizeNear(result: Any, ctx: Context, crop: Rect, points: List<PointF>): Selection? {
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
        return selectTextBlock(lines, points, 32 * ctx.resources.displayMetrics.density)
    }

    private fun selectTextBlock(lines: List<Selection>, points: List<PointF>, reach: Float): Selection? {
        fun distance(rect: Rect, point: PointF): Float {
            val dx = maxOf(rect.left - point.x, 0f, point.x - rect.right)
            val dy = maxOf(rect.top - point.y, 0f, point.y - rect.bottom)
            return dx * dx + dy * dy
        }
        val center = PointF(points.map { it.x }.average().toFloat(), points.map { it.y }.average().toFloat())
        val seed = lines.filter { line -> points.any { distance(line.rect, it) <= reach * reach } }
            .minWithOrNull(compareBy({ line -> points.minOf { distance(line.rect, it) } }, { distance(it.rect, center) }))
            ?: lines.minByOrNull { distance(it.rect, center) }
                ?.takeIf { points.size == 2 && distance(it.rect, center) <= reach * reach }
            ?: return null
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
        return Selection(text, bounds)
    }
}