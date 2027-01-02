package com.taplus.enhance.hooks

import com.taplus.enhance.action.ImageScanAction

import com.taplus.enhance.model.MediaCapture
import com.taplus.enhance.model.LayoutNode

import com.taplus.enhance.reflect.*

import com.taplus.enhance.storage.ShareCache
import com.taplus.enhance.runtime.HostWorkers
import com.taplus.enhance.text.joinWrappedWebUrls
import com.taplus.enhance.text.keepUrlWords
import com.taplus.enhance.text.TextSegmenter
import com.taplus.enhance.config.Config
import com.taplus.enhance.copydirect.CopyDirectEngine
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.Gravity
import androidx.compose.ui.graphics.asAndroidBitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.content.res.Configuration
import android.provider.Settings
import android.view.WindowInsets
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.core.view.doOnPreDraw
import android.view.MotionEvent
import kotlin.math.hypot
import kotlin.math.roundToInt
import com.taplus.enhance.popup.PopupWindow
import com.taplus.enhance.popup.RecommendItem
import com.taplus.enhance.popup.SheetBus
import com.taplus.enhance.util.FLog
import com.taplus.enhance.util.L
import com.taplus.enhance.runtime.Runtime
import io.github.libxposed.api.XposedInterface

/**
 * 只替换「识别结果大卡片」的可视部分，宿主识别链路全部保留。
 *
 * 关键：宿主的 MainFloatView 是一个全屏窗口，里面同时装着
 *   1) 半透明背景 + 全屏截图 + 可拖动的选择框（PartialScreenshotView）
 *   2) 底部卡片组 main_card_group
 * 拖框、图片识别裁剪、文字分词都依赖 1) 和宿主的内部状态。
 * 所以这里**不拦截**宿主窗口：让宿主照常 addView / showMainFloat，
 * 只把 main_card_group 置为 INVISIBLE，在宿主窗口内加入贴底卡片
 * 显示我们自己的 miuix 底部弹窗。
 *
 * 数据全部取自宿主：
 *   文字   service.sContent（宿主清洗过的选中文字）
 *   分词   TaplusMainFloatView.onSegmentReady(ArrayList<WordBean>, boolean)
 *   推荐   TaplusMainFloatView.onDetailReady(ArrayList<TextRecommendationInfo>)
 *   图片   service.getBitmap()（拖框后由图片卡 refresh() 更新）
 */
object PopupHook {
    private const val MAIN_FLOAT = "com.miui.contentextension.text.floatview.TaplusMainFloatView"
    private const val SPLASH_FLOAT = "com.miui.contentextension.text.floatview.TaplusSplashFloatView"
    private const val IMG_CARD = "com.miui.contentextension.text.cardview.TaplusRecognitionExpandedImageCard"
    private const val SVC = "com.miui.contentextension.services.TextContentExtensionService"
    private const val UTILS = "com.miui.contentextension.utils.Utilities"
    private const val APPS = "com.miui.contentextension.utils.AppsUtils"
    private const val AIW = "com.miui.contentextension.utils.AiWindowUtilsKt"
    private const val THIRD = "com.miui.contentextension.data.common.ThirdContentProvider"
    private const val SAVE = "com.miui.contentextension.utils.SaveImageUtils"
    private const val IMGREC = "com.miui.contentextension.data.recognition.ImageRecognition"

    /** Host RectScreenshot refuses a frame smaller than this on either side. */
    private const val MIN_FRAME = 46f

    private val main = Handler(Looper.getMainLooper())
    private var popup: PopupWindow? = null
    private var sheetWarmed = false
    private var backTapFrame: Any? = null

    internal fun prepareBackTap(window: Any) { backTapFrame = window }
    /** 点 X 后正在播放退出动画的卡片：onDestroy 不要提前拆它，等动画回调自己 removeSheet。 */
    private var exitingSheet: PopupWindow? = null
    /** 点 X 的即时关闭：让宿主隐藏/取消任务的 hook 直接放行，不再等退出动画。 */
    @Volatile private var closeNow = false
    private data class ImageSource(val window: Any, val uri: Uri?, val bitmap: Bitmap?, val rect: Rect?, val sampleId: String?)
    private var imageSource: ImageSource? = null
    private val imageWorker = HostWorkers.Worker()
    private var imageRequest = 0
    private var exportingImage = false

    /** 当前 sheet 对应哪个宿主 MainFloatView 实例（识别回调用它过滤旧会话） */
    private var sheetFor: Any? = null
    private var copiedText: String? = null

    /** 识别加载兜底：防止宿主不回调时一直显示「正在识别…」 */
    private var loadingToken = 0

    /** 识别开始：显示 loading；若宿主这次没有回调，8 秒后自动结束一次。 */
    private fun beginLoading() {
        val token = ++loadingToken
        main.post {
            if (token == loadingToken) {
                SheetBus.model.loading = true
                SheetBus.model.canRetry = false
                FLog.w("Popup", "text recognition started")
            }
        }
        main.postDelayed({
            if (token == loadingToken && SheetBus.model.loading) {
                SheetBus.model.loading = false
                SheetBus.model.canRetry = SheetBus.model.words.isEmpty()
                // 本地 OCR 卡死时宿主的分词回调永远不来。重置本地 OCR 引擎单例，
                // 等价于「重启传送门」，但不用杀进程；下次触发会用新引擎重新 bind。
                val cl = Runtime.app?.classLoader
                if (cl != null) OcrFallbackHook.resetLocalOcr(cl)
                FLog.w("Popup", "loading timeout, released + ocr engine reset")
            }
        }, 6000L)
    }

    private var imageOcrText: Pair<Any, String>? = null
    private var nativeTextFrame: Pair<Any, Rect?>? = null
    private fun usesNativeText(window: Any): Boolean {
        val initial = nativeTextFrame ?: return false
        return initial.first === window && window.fieldDeep("mPickedRect")?.get(window) == initial.second
    }

    private var initialFrame: Pair<Any, Rect?>? = null
    private var pickedImageFrame = false
    private var hostGesture = false
    private var touchStartedOnSheet = false
    private var framePinch: FramePinch? = null

    /** Two-finger scale only: the centre is fixed, so the frame resizes in place. */
    private class FramePinch(
        val window: Any, val view: View, val start: Rect, val picked: Rect,
        val first: Int, val second: Int, val span: Float,
    ) {
        var bounds = start
    }

    private fun pinchFrame(cl: ClassLoader, window: Any, event: MotionEvent): Boolean {
        val action = event.actionMasked
        val active = framePinch?.takeIf { it.window === window }
        if (active != null) {
            val first = event.findPointerIndex(active.first)
            val second = event.findPointerIndex(active.second)
            when (action) {
                MotionEvent.ACTION_MOVE -> if (first >= 0 && second >= 0) {
                    val span = hypot(event.getX(first) - event.getX(second), event.getY(first) - event.getY(second))
                    if (active.span > 0f) {
                        val next = scaleFrame(active.start, span / active.span, maxW = active.view.width,
                            maxH = active.view.height)
                        if (next != active.bounds && drawFrame(active.view, next)) active.bounds = next
                    }
                }
                // Android lifts one finger with POINTER_UP before the final UP. Keep owning
                // the stream so the last finger cannot drag the frame or overwrite the crop.
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val card = window.fieldDeep("mRecognitionCard")?.get(window)
                    if (action == MotionEvent.ACTION_CANCEL || active.bounds == active.picked ||
                        card == null ||
                        !OcrFallbackHook.applyFrame(cl, window, card, active.picked, active.bounds)) {
                        drawFrame(active.view, active.picked)
                    } else {
                        useManualCrop(cl, window)
                    }
                    framePinch = null
                    hostGesture = false
                    touchStartedOnSheet = false
                }
            }
            return true
        }
        // A gesture begun on the card belongs to the card until the final UP.
        if (action != MotionEvent.ACTION_POINTER_DOWN || event.pointerCount != 2 || touchStartedOnSheet) return false
        val card = popup
        if (card != null && (0 until event.pointerCount).any { index ->
                card.contains(event.rawX - event.x + event.getX(index), event.rawY - event.y + event.getY(index))
            }) return false
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return false
        val picked = window.fieldDeep("mPickedRect")?.get(window) as? Rect ?: return false
        val shape = view.fieldDeep("shape")?.get(view) ?: return false
        val rect = shape.javaClass.methodAny("getSelectionRect")?.invoke(shape) as? Rect ?: return false
        val span = hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))
        if (!view.isShown || picked.isEmpty || rect.isEmpty || span <= 0f) return false
        framePinch = FramePinch(window, view, Rect(rect), Rect(picked),
            event.getPointerId(0), event.getPointerId(1), span)
        return true
    }

    // The host commits both mPickedRect and its cropped bitmap on ACTION_UP, even
    // for small moves that don't trigger the image card's delayed refresh.
    private fun useManualCrop(cl: ClassLoader, window: Any) {
        if (window !== sheetFor) return
        val model = SheetBus.model
        initialFrame = null
        pickedImageFrame = false
        nativeTextFrame = null
        imageOcrText = null
        imageSource = null
        imageRequest++ // Invalidate OCR and media work queued for the old frame.
        loadingToken++
        recognizedBitmap = null
        model.capturePending = false
        model.xVideo = false
        model.deferImageOcr = false
        model.imageMode = false
        model.media = null
        model.guideAnimation = null
        clearAnimatedImage()
        model.layoutSelected = -1
        model.layoutImageRequest = null
        model.layoutCapturePending = false
        model.layoutImage = null
        model.layoutMode = false
        model.text = null
        model.setWords(emptyList())
        model.loading = false
        model.canRetry = false
        model.bitmap = PopupWindow.toImageBitmap(hostBitmap(cl))
        model.imageLoading = false
        recognizeInitialImage(cl)
    }

    private fun scaleFrame(rect: Rect, scale: Float, maxW: Int, maxH: Int): Rect {
        if (maxW <= 0 || maxH <= 0 || !scale.isFinite() || rect.isEmpty) return rect
        val largest = minOf(maxW.toFloat() / rect.width(), maxH.toFloat() / rect.height())
        val smallest = minOf(largest, maxOf(MIN_FRAME / rect.width(), MIN_FRAME / rect.height()))
        val factor = scale.coerceIn(smallest, largest)
        val w = (rect.width() * factor).roundToInt().coerceIn(1, maxW)
        val h = (rect.height() * factor).roundToInt().coerceIn(1, maxH)
        val x = (rect.exactCenterX() - w / 2f).roundToInt().coerceIn(0, maxW - w)
        val y = (rect.exactCenterY() - h / 2f).roundToInt().coerceIn(0, maxH - h)
        return Rect(x, y, x + w, y + h)
    }

    private fun drawFrame(view: View, bounds: Rect): Boolean = runCatching {
        // Resize the existing shape so each pinch step doesn't allocate a full-screen mask bitmap.
        val shape = view.fieldDeep("shape")?.get(view) ?: return false
        val rect = shape.javaClass.methodAny("getSelectionRect")?.invoke(shape) as? Rect ?: return false
        rect.set(bounds)
        view.invalidate()
        true
    }.getOrDefault(false)

    /** The host skips drawing narrow selections, including punctuation-only layout nodes. */
    private fun drawSmallFrame(shape: Any, canvas: android.graphics.Canvas): Boolean = runCatching {
        val rect = shape.javaClass.methodAny("getSelectionRect")?.invoke(shape) as? Rect ?: return false
        if (rect.isEmpty || (rect.width() >= MIN_FRAME && rect.height() >= MIN_FRAME)) return false
        val background = shape.fieldDeep("mPaintBackground")?.get(shape) as? android.graphics.Paint ?: return false
        val frame = shape.javaClass.classLoader?.cls("com.miui.contentextension.screenshot.partial.DrawShapeUtil")
            ?.method("drawTrimmingFrame", android.graphics.Canvas::class.java, Rect::class.java) ?: return false
        // Draw the mask outside the exact crop without allocating another full-screen bitmap.
        val save = canvas.save()
        try {
            canvas.clipOutRect(rect)
            canvas.drawPaint(background)
        } finally { canvas.restoreToCount(save) }
        frame.invoke(null, canvas, rect)
        true
    }.onFailure { L.w("Popup", "small frame drawing unavailable: ${it.javaClass.simpleName}") }.getOrDefault(false)

    internal fun applyInitialText(cl: ClassLoader, window: Any, bounds: Rect, text: String, original: Boolean) {
        val model = SheetBus.model
        if (sheetFor !== window || model.closing || model.layoutMode || pickedImageFrame ||
            initialFrame?.first !== window || model.layoutNodes.getOrNull(model.layoutSelected)?.type == "HtmlText") return
        if (!updateInitialFrame(cl, window, bounds)) return
        setInitialText(window, text, original)
    }

    private fun setInitialText(window: Any, text: String, original: Boolean) {
        imageRequest++ // Discard OCR already queued for the provisional frame.
        nativeTextFrame = initialFrame
        imageOcrText = window to text
        SheetBus.model.imageMode = false
        if (original) SheetBus.model.setOriginal(text, Config.get(Runtime.ctx(), Config.SINGLE_HAN)) else SheetBus.model.text = text
        endLoading(window, emptyList())
    }

    internal fun applyInitialPicture(cl: ClassLoader, window: Any, bounds: Rect) {
        if (sheetFor !== window || SheetBus.model.closing || SheetBus.model.layoutMode ||
            pickedImageFrame || initialFrame?.first !== window) return
        if (!updateInitialFrame(cl, window, bounds)) return
        SheetBus.model.imageMode = true
        recognizeInitialImage(cl)
    }

    private fun updateInitialFrame(cl: ClassLoader, window: Any, bounds: Rect): Boolean {
        if (hostGesture || framePinch != null) return false
        val initial = initialFrame?.second ?: return false
        // showMainFloat posts the first RectFactory initialization. Until then
        // the host will create the crop itself from mPickedRect in initImageCard.
        if (window.fieldDeep("mShapeFactory")?.get(window) == null) {
            val picked = window.fieldDeep("mPickedRect") ?: return false
            if (picked.get(window) != initial) return false
            picked.set(window, Rect(bounds))
            initialFrame = window to Rect(bounds)
            return true
        }
        val card = window.fieldDeep("mRecognitionCard")?.get(window) ?: return false
        if (!OcrFallbackHook.applyFrame(cl, window, card, initial, bounds)) return false
        initialFrame = window to Rect(bounds)
        SheetBus.model.bitmap = PopupWindow.toImageBitmap(hostBitmap(cl))
        return true
    }

    private var recognizedBitmap: Bitmap? = null
    private fun recognizeInitialImage(cl: ClassLoader, retry: Boolean = false) {
        val window = sheetFor ?: return
        if (usesNativeText(window)) return
        val model = SheetBus.model
        if (model.layoutMode || model.deferImageOcr) return
        val input = model.bitmap?.asAndroidBitmap()?.takeUnless { it.isRecycled } ?: return
        if (!retry && recognizedBitmap === input) return
        val ctx = Runtime.ctx() ?: return
        recognizedBitmap = input
        val request = ++imageRequest
        beginLoading()
        imageWorker.execute {
            if (request != imageRequest || input.isRecycled) return@execute
            val raw = OcrFallbackHook.readDisplayedImage(input, ctx, cl)
            main.post {
                if (request != imageRequest || sheetFor !== window || model.closing ||
                    model.bitmap?.asAndroidBitmap() !== input) return@post
                imageOcrText = window to raw
                model.text = raw
                endLoading(window, emptyList())
            }
        }
    }

    /**
     * Segments with our own splitter, which keeps a link or a code run in one chip.
     * The host's answer is kept only where it covers the same text, so a lossy host
     * split never drops characters from what the sheet later copies back.
     */
    private fun segment(source: String?, hostWords: List<String>): List<String> {
        val raw = source.orEmpty()
        val singleHan = Config.get(Runtime.ctx(), Config.SINGLE_HAN)
        if (raw.isBlank()) {
            val words = keepUrlWords(null, hostWords)
            return if (singleHan) words.flatMap { TextSegmenter.segment(it).map { piece -> piece.text } } else words
        }
        // OCR breaks a link with spaces inside one line; rejoin it before splitting so the
        // link stays a single chip and copies back as one URL.
        val text = runCatching { joinWrappedWebUrls(raw) }.getOrDefault(raw)
        val pieces = runCatching { TextSegmenter.segment(text, singleHan) }.getOrNull().orEmpty()
        return if (pieces.isEmpty()) keepUrlWords(text, hostWords) else keepUrlWords(null, pieces.map { it.text })
    }

    /** 识别结束：只有当前会话的加载会被结束。 */
    private fun endLoading(window: Any?, words: List<String>) {
        val request = imageRequest
        main.post {
            if (request != imageRequest || window == null || sheetFor !== window || SheetBus.model.layoutMode) return@post
            loadingToken++
            val model = SheetBus.model
            val raw = imageOcrText?.takeIf { it.first === window }?.second ?: model.text
            if (!model.hasOriginal(raw)) {
                val displayWords = segment(raw ?: model.text.orEmpty(), words)
                if (model.words != displayWords) model.setWords(displayWords)
            }
            model.loading = false
            model.canRetry = model.words.isEmpty()
            FLog.w("Popup", "segments=${words.size}")
        }
    }

    private fun gestureNavPortrait(window: Any?): Boolean {
        val ctx = window?.fieldDeep("mContext")?.get(window) as? android.content.Context ?: return false
        return ctx.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
            Settings.Global.getInt(ctx.contentResolver, "force_fsg_nav_bar", 0) == 1
    }

    internal fun reloadBlockReason(cl: ClassLoader): String? {
        val service = cl.cls(SVC)
        if (popup?.isVisible() == true || service?.field("sIsTaskFinished")?.getBoolean(null) == false ||
            service?.field("sIsMainFloatViewShowing")?.getBoolean(null) == true ||
            service?.field("sIsClipboardViewShowing")?.getBoolean(null) == true) return "close the portal popup first"
        if (exportingImage) return "image export is still running"
        if (pendingTranslations.isNotEmpty()) return "translation is still running"
        return null
    }

    internal fun retire() {
        main.removeCallbacksAndMessages(null)
        pendingLayout = null
        removeLayoutInspector()
        removeSheet()
        imageSource = null
        backTapFrame = null
        SheetBus.onUiAction = {}
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val mainFloat = cl.cls(MAIN_FLOAT) ?: run {
            FLog.w("Init", "MainFloat missing"); return
        }

        // The inspector owns the mask on its tab; other tabs keep the selected frame.
        cl.cls("com.miui.contentextension.screenshot.partial.RectScreenshot")
            ?.method("draw", android.graphics.Canvas::class.java)?.let { method ->
                api.hook(method).intercept { chain ->
                    if (PortalIntentBall.isVisible() || popup?.hasLayoutFrames() == true) null else {
                        val shape = chain.getThisObject()
                        val canvas = chain.getArg(0) as? android.graphics.Canvas
                        if (shape != null && canvas != null && drawSmallFrame(shape, canvas)) null else chain.proceed()
                    }
                }
            }

        // Extend only the main portal window behind the gesture bar; leave SystemUI visible.
        mainFloat.methodAny("initWindow")?.let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val window = chain.getThisObject()
                    if (gestureNavPortrait(window)) {
                        val params = window?.fieldDeep("wmParams")?.get(window) as? WindowManager.LayoutParams
                            ?: return@runCatching
                        if (Build.VERSION.SDK_INT >= 30) {
                            // Explicit fit-inset types replace the host's legacy LAYOUT_FULLSCREEN
                            // behavior. Keep the screenshot origin at the top of the display.
                            val bars = WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                            params.setFitInsetsTypes(params.fitInsetsTypes and bars.inv())
                        } else {
                            @Suppress("DEPRECATION")
                            params.systemUiVisibility = params.systemUiVisibility or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        }
                    }
                }.onFailure { L.w("Popup", "gesture navigation insets: ${it.message}") }
                result
            }
        }
        mainFloat.methodAny("addNavBarDimToWindow")?.let { method ->
            api.hook(method).intercept { chain ->
                if (runCatching { gestureNavPortrait(chain.getThisObject()) }.getOrDefault(false)) null
                else chain.proceed()
            }
        }

        // Only substitute the capture inside this drag window's synchronous prepareScreen.
        // The host still copies the bitmap and trims its navigation bar as usual.
        val pressCapture = ThreadLocal<Bitmap>()
        cl.cls("com.miui.contentextension.utils.DisplayCaptureUtils")
            ?.method("getFullScreenshot", android.content.Context::class.java)?.let { method ->
                api.hook(method).intercept { chain ->
                    val screen = pressCapture.get() ?: return@intercept chain.proceed()
                    pressCapture.remove()
                    screen
                }
            }
        mainFloat.methodAny("prepareScreen")?.let { method ->
            api.hook(method).intercept { chain ->
                val window = chain.getThisObject() ?: return@intercept chain.proceed()
                val pick = textPickBundle(cl)
                val drag = runCatching {
                    val service = cl.cls(SVC) ?: return@runCatching null
                    val host = window.fieldDeep("mService")?.get(window) ?: return@runCatching null
                    if (service.field("mMainFloatView")?.get(host) !== window) return@runCatching null
                    val current = service.field("mCatcherResult")?.get(null) ?: return@runCatching null
                    val isText = service.field("sIsTextMode")?.getBoolean(null) ?: return@runCatching null
                    dragBundle(current, isText)
                }.getOrNull()
                if (drag != null || pick?.getBoolean(ScreenHoldReceiver.FORCE_LOCAL) == true ||
                    pick?.getBoolean(BackTapHook.PICK) == true) {
                    window.fieldDeep("mSupportPartialScreenshot")?.setBoolean(window, true)
                }
                val screen = drag?.getParcelable(ScreenHoldReceiver.DRAG_SCREEN, Bitmap::class.java)
                    ?: return@intercept chain.proceed()
                drag.remove(ScreenHoldReceiver.DRAG_SCREEN)
                pressCapture.set(screen)
                try { chain.proceed() } finally { pressCapture.remove() }
            }
        }

        // The host crops off the bottom of the screenshot before setting it as a
        // FILL background. Immersion makes the view taller, not the bitmap.
        // Keep one bitmap pixel per view pixel, as RectFactory uses that mapping for crops.
        mainFloat.methodAny("initScreenshotView")?.let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val window = chain.getThisObject()
                    if (gestureNavPortrait(window)) {
                        val view = window?.fieldDeep("mScreenshotView")?.get(window) as? View
                            ?: return@runCatching
                        val background = view.background as? BitmapDrawable ?: return@runCatching
                        background.setTargetDensity(background.bitmap.density)
                        background.gravity = Gravity.TOP or Gravity.LEFT
                        view.invalidate()
                    }
                }.onFailure { L.w("Popup", "screenshot pixel alignment: ${it.message}") }
                result
            }
        }

        // Cold Compose setup runs on the main thread. Let a forced capture draw the
        // native spinner and the final recognition card before preparing its hidden sheet.
        fun coldHold() = !sheetWarmed && textPickBundle(cl)?.run {
            getBoolean(ScreenHoldReceiver.FORCE_LOCAL) && !getBoolean(BackTapHook.PICK) &&
                !getBoolean(ScreenHoldReceiver.BALL_FALLBACK)
        } == true
        fun prepareSheet(window: Any, root: ViewGroup) {
            if (Runtime.retired || popup != null || !root.isAttachedToWindow) return
            val candidate = PopupWindow(window.fieldDeep("mScreenshotView")?.get(window) as? View)
            if (candidate.prepare(root)) {
                popup = candidate
                sheetWarmed = true
            }
        }
        mainFloat.methodsAny("createFloatView").forEach { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null && !Runtime.retired) {
                    requestCardLayout(cl)
                    expandDragPick(cl, self)
                }
                main.post {
                    val root = self?.fieldDeep("mMainView")?.get(self) as? ViewGroup
                    if (!Runtime.retired && self != null && root != null && root.isAttachedToWindow) {
                        if (!coldHold()) prepareSheet(self, root)
                        watchNativeExpansion(cl, self, root)
                    }
                }
                result
            }
        }

        fun prepareAfterEntrance(splash: Any, first: View) {
            val service = splash.fieldDeep("mService")?.get(splash) ?: return
            val window = service.fieldDeep("mMainFloatView")?.get(service) ?: return
            val root = window.fieldDeep("mMainView")?.get(window) as? ViewGroup ?: return
            val label = first.callNoArgs("getRecognitionText") as? View ?: first
            fun waitForCard() {
                first.doOnPreDraw {
                    if (Runtime.retired || sheetWarmed || !root.isAttachedToWindow) return@doOnPreDraw
                    if (!label.isShown || label.alpha < 1f) waitForCard()
                    else main.post { if (first.isShown) prepareSheet(window, root) }
                }
            }
            waitForCard()
        }

        // Bind the XML slot before the splash window runs its native entry animation.
        val splash = cl.cls(SPLASH_FLOAT)
        splash?.methodAny("onDestroy")?.let { destroy ->
            api.hook(destroy).intercept { chain ->
                detachExitAnimation(chain.getThisObject(), "mMainView")
                chain.proceed()
            }
        }
        splash?.methodAny("initRecognitionCards")?.let { initCards ->
            api.hook(initCards).intercept { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null && !Runtime.retired) runCatching {
                    val first = self.fieldDeep("mRecognitionCard")?.get(self) as? View ?: return@runCatching
                    if (coldHold()) prepareAfterEntrance(self, first)
                    requestCardLayout(cl)
                    val pick = selectedMediaPick(cl)
                    pendingLayout = null
                    removeLayoutInspector()
                    mediaBubble = pick?.let { MediaBubble(it, java.lang.ref.WeakReference(self), java.lang.ref.WeakReference(first)) }
                    val backTap = backTapFrame != null && isBackTapPick(cl)
                    if (backTap) {
                        (first.callNoArgs("getRecognitionText") as? android.widget.TextView)?.text =
                            if (shortcutNodes(cl).isEmpty()) "传送门框选" else "布局捕获"
                    }
                    val file = pick?.let(MediaCaptureHook::forPick)?.takeUnless { it.video || it.animated || it.stillImage }
                    if (file != null) initFileBubble(self, first, file)
                    else if (pick != null && !backTap) {
                        MediaCaptureHook.layoutFor(pick)?.let { bindWebBubble(pick, it.first, it.second) }
                    }
                }.onFailure { FLog.w("Popup", "recognition bubble: ${it.cause ?: it}") }
                result
            }
        }

        val service = cl.cls(SVC)
        val pickField = service?.field("mCatcherResult")
        val imageWindowField = service?.field("mMainFloatView")
        // A clipboard echo would open a second float whose outside tap cancels the whole pick.
        service?.method("onStartCommand", Intent::class.java, INT, INT)?.let { method ->
            api.hook(method).intercept { chain ->
                val copied = copiedText
                if (copied != null && popup?.isVisible() == true && !SheetBus.model.closing &&
                    imageWindowField?.get(chain.getThisObject()) === sheetFor &&
                    (chain.getArg(0) as? Intent)?.getStringExtra("clipboard_data") == copied) {
                    copiedText = null
                    return@intercept android.app.Service.START_NOT_STICKY
                }
                chain.proceed()
            }
        }
        service?.methodAny("startPickImageTask")?.let { method ->
            api.hook(method).intercept { chain ->
                val bundle = runCatching {
                    val pick = pickField?.get(null) ?: return@runCatching null
                    val params = pick.javaClass.getMethod("getParams", String::class.java)
                        .invoke(pick, "image_pick") as? Map<*, *>
                    params?.get("image_pick_mode") as? android.os.Bundle
                }.getOrNull()
                if (bundle?.getBoolean(MediaCaptureHook.WEB_PREVIEW) == true) {
                    // onPickImage already accepted the preview. Let the new window crop at the touch.
                    imageSource = null
                    service.field("sContentRect")?.set(null, null)
                    clearHostBitmap(service)
                    return@intercept chain.proceed()
                }
                // AES resolves a bound Compose URL in the source app, including its private cache.
                val aesSource = bundle?.containsKey("taplus_compose_rect") == true &&
                    bundle.getString(MediaCaptureHook.PICK_ID) != null
                val uri = if (aesSource) null else bundle?.getString("imgUrl")?.let(AnimatedImageExport::source)
                val captured = (bundle?.getParcelable("viewBitmap") as? Bitmap)
                    ?: uri?.let { hostBitmap(cl) }
                val result = chain.proceed()
                imageSource = runCatching {
                    if (uri == null && captured == null) return@runCatching null
                    val window = imageWindowField?.get(chain.getThisObject()) ?: return@runCatching null
                    val rect = (window.fieldDeep("mPickedRect")?.get(window) as? Rect)?.let { Rect(it) }
                    ImageSource(window, uri, captured, rect, bundle?.getString(ViewGifCapture.PICK_ID))
                }.getOrNull()
                result
            }
        }

        // 1) 主窗口显示 → 隐藏宿主底部卡片 + 拉起我们的 sheet
        val show = mainFloat.methodsAny("showMainFloat").firstOrNull()
        if (show != null) {
            api.hook(show).intercept { chain ->
                val isText = chain.arg(0) as? Boolean ?: true
                val self = chain.getThisObject()
                if (self != null && self === backTapFrame) {
                    val opensLayout = runCatching { shortcutNodes(cl).isNotEmpty() }.getOrDefault(false)
                    self.fieldDeep("mPickedRect")?.set(self, Rect())
                    val result = chain.proceed()
                    if (opensLayout) {
                        backTapFrame = null
                        present(cl, self, isText = false)
                    }
                    return@intercept result
                }
                val result = chain.proceed()
                FLog.w("Popup", "showMainFloat isText=$isText")
                if (Looper.myLooper() === main.looper) present(cl, self, isText)
                else main.post { present(cl, self, isText) }
                result
            }
        } else FLog.w("Init", "showMainFloat missing")

        mainFloat.method("initImageCard")?.let { method ->
            api.hook(method).intercept { chain ->
                val window = chain.getThisObject()
                if (window == null || window !== backTapFrame) {
                    val result = chain.proceed()
                    // The host may create its shape factory after the first pre-draw.
                    if (window != null && window === sheetFor) applyPickedImageFrame(cl, window)
                    result
                } else if (runCatching { shortcutNodes(cl).isNotEmpty() }.getOrDefault(false)) null
                else if (startBackTapSelection(cl, window)) null // No crop or OCR until the user draws a rectangle.
                else chain.proceed()
            }
        }

        // 「点外面关闭」：宿主的判定是「ACTION_DOWN 落在它自家卡片顶边之上 → 关闭」。
// 我们的卡片比宿主卡片高，沿用宿主顶边会错位，所以按同样规则但换成我们自己的边界：
//   落在我们的卡片内        → 交子 View（卡片正常交互）
//   双指模式              → 宿主本来就不靠单点关闭，交回宿主
//   落在宿主选框（含把手）  → 不算外面，交子 View（那是拖框/改选区的区域）
//   其余位置的 ACTION_DOWN → 和宿主一样关闭（走宿主 hideMainFloatView：淡出截图 + cancelTask）
        mainFloat.methodsAny("dispatchTouchEvent").forEach { m ->
            api.hook(m).intercept { chain ->
                val event = chain.arg(0) as? MotionEvent
                val p = popup
                val window = chain.getThisObject()
                if (event != null && window != null && layoutInspector != null && layoutInspector?.parent === window.fieldDeep("mMainView")?.get(window)) {
                    return@intercept false // Let the portal inspector receive the touch as a child.
                }
                // Let the screenshot child handle the drag, not the host's outside-card dismissal.
                if (event != null && window != null && window === backTapFrame) return@intercept false
                if (event == null || window == null || window !== sheetFor || p == null || !p.isVisible()) {
                    return@intercept chain.proceed()
                }
                if (SheetBus.model.closing) return@intercept true
                if (p.hasLayoutFrames()) return@intercept false
                if (pinchFrame(cl, window, event)) return@intercept true
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN) {
                    touchStartedOnSheet = p.contains(event.rawX, event.rawY)
                    // A drag that starts on the host crop frame stays with the screenshot view.
                    hostGesture = !touchStartedOnSheet && inSelectionFrame(event.rawX, event.rawY)
                }
                if (hostGesture) {
                    val before = if (action == MotionEvent.ACTION_UP)
                        (window.fieldDeep("mPickedRect")?.get(window) as? Rect)?.let { Rect(it) } else null
                    val view = window.fieldDeep("mScreenshotView")?.get(window) as? View
                    val consumed = view != null && runCatching {
                        val origin = IntArray(2)
                        view.getLocationOnScreen(origin)
                        val local = MotionEvent.obtain(event)
                        try {
                            local.offsetLocation(event.rawX - origin[0] - event.x, event.rawY - origin[1] - event.y)
                            view.dispatchTouchEvent(local)
                        } finally {
                            local.recycle()
                        }
                    }.getOrDefault(false)
                    if (before != null && window.fieldDeep("mPickedRect")?.get(window) != before) useManualCrop(cl, window)
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) hostGesture = false
                    return@intercept consumed
                }
                if (touchStartedOnSheet) {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) touchStartedOnSheet = false
                    return@intercept false
                }
                if (p.isCollapsed() || p.contains(event.rawX, event.rawY)) false
                else if (doublePressMode()) chain.proceed()
                else if (event.actionMasked != MotionEvent.ACTION_DOWN) chain.proceed()
                else if (inSelectionFrame(event.rawX, event.rawY)) false
                else {
                    FLog.w("Popup", "outside tap, closing sheet")
                    SheetBus.model.closing = true
                    runCatching {
                        chain.getThisObject()?.javaClass?.getMethod("hideMainFloatView")
                            ?.invoke(chain.getThisObject())
                    }.onFailure { FLog.w("Popup", "hideMainFloatView: ${it.message}") }
                    true
                }
            }
        }

        // Local image OCR exposes the original text before the host splits it into WordBeans.
        cl.cls(IMGREC)?.let { imageRecognition ->
            imageRecognition.methodAny("processOcrResult")?.let { method ->
                api.hook(method).intercept { chain ->
                    val window = sheetFor
                    val raw = chain.getArg(1) as? String
                    if (window != null && !pickedImageFrame && initialFrame?.first === window &&
                        !SheetBus.model.layoutMode && !usesNativeText(window) &&
                        recognizedBitmap == null && !raw.isNullOrBlank()) {
                        imageOcrText = window to raw
                        endLoading(window, emptyList())
                    }
                    chain.proceed()
                }
            }
        }

        // 2) 分词结果
        mainFloat.methodsAny("onSegmentReady").forEach { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                // A manual frame has its own OCR request. The host may still segment the old image.
                if ((initialFrame == null || pickedImageFrame) && chain.getThisObject() === sheetFor) return@intercept result
                val list = chain.arg(0) as? List<*>
                if (list != null) {
                    val getter = list.firstOrNull { it != null }?.javaClass?.let { type ->
                        runCatching { type.getMethod("getWord") }.getOrNull()
                    }
                    val words = list.mapNotNull { bean ->
                        if (bean == null || getter == null) null
                        else runCatching { getter.invoke(bean) as? String }.getOrNull()
                    }
                    endLoading(chain.getThisObject(), words)
                }
                result
            }
        }

        // 3) 推荐词
        mainFloat.methodsAny("onDetailReady").forEach { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val list = chain.arg(0) as? List<*>
                if (list != null) {
                    val items = list.mapNotNull { info ->
                        val o = info ?: return@mapNotNull null
                        val title = runCatching {
                            o.javaClass.getMethod("getTitle").invoke(o) as? String
                        }.getOrNull().orEmpty()
                        if (title.isEmpty()) return@mapNotNull null
                        val summary = runCatching {
                            o.javaClass.getMethod("getSubTitleDesc").invoke(o) as? String
                        }.getOrNull().orEmpty()
                        RecommendItem(title, summary, o)
                    }
                    main.post {
                        if (SheetBus.model.layoutMode) return@post
                        SheetBus.model.recommends.clear()
                        SheetBus.model.recommends.addAll(items)
                        FLog.w("Popup", "recommends=${items.size}")
                    }
                }
                result
            }
        }

        // 宿主开始图片转文字时显示加载；分词/空结果回调或超时负责结束。
        cl.cls("com.miui.contentextension.text.cardview.TaplusRecognitionExpandedTextCard")
            ?.methodsAny("refresh")?.forEach { m ->
                api.hook(m).intercept { chain ->
                    if (initialFrame != null && !SheetBus.model.deferImageOcr) beginLoading()
                    chain.proceed()
                }
            }

// 4) 拖框后立即识别：宿主的拖框监听在 ACTION_UP 时给「框变化后重新识别」排了 800ms 延迟。
//    这里只 hook View.postDelayed，命中「宿主卡片组 + 800ms」这一条时把延迟改为 0，
//    判断逻辑（框是否真的移动、触点是否在框内）仍完全由宿主执行。
        runCatching {
            val postDelayed = android.view.View::class.java.getDeclaredMethod(
                "postDelayed", Runnable::class.java, java.lang.Long.TYPE,
            )
            api.hook(postDelayed).intercept { chain ->
                val delay = chain.arg(1) as? Long ?: -1L
                if (delay == 800L) {
                    val group = sheetFor?.fieldDeep("mMainCardGroup")?.get(sheetFor)
                    if (chain.getThisObject() === group) {
                        FLog.w("Popup", "quick refresh: 800ms -> 0ms")
                        return@intercept chain.proceed(arrayOf(chain.arg(0), 0L))
                    }
                }
                chain.proceed()
            }
        }.onFailure { FLog.w("Init", "quick refresh hook: ${it.message}") }

        // 5) 拖框后宿主的图片卡刷新 → 我们的位图跟着更新
        cl.cls(IMG_CARD)?.methodsAny("refresh")?.forEach { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val expectedWindow = sheetFor ?: return@intercept result
                main.postDelayed({
                    if (sheetFor !== expectedWindow || SheetBus.model.closing ||
                        SheetBus.model.layoutMode) return@postDelayed
                    val bmp = hostBitmap(cl)
                    if (bmp != null) {
                        val window = sheetFor ?: return@postDelayed
                        val initial = initialFrame
                        if (initial?.first === window && window.fieldDeep("mPickedRect")?.get(window) != initial.second) {
                            useManualCrop(cl, window)
                            return@postDelayed
                        }
                        SheetBus.model.bitmap = PopupWindow.toImageBitmap(bmp)
                        SheetBus.model.imageLoading = false
                        if (SheetBus.model.imageMode || SheetBus.model.text.isNullOrBlank() || recognizedBitmap != null) recognizeInitialImage(cl)
                        FLog.w("Popup", "image refresh ${bmp.width}x${bmp.height}")
                    }
                }, 120L)
                result
            }
        }

        // Keep the host window attached until our blurred exit has fully left the screen.
        mainFloat.methodsAny("hideMainFloatView").forEach { method ->
            api.hook(method).intercept { chain ->
                val window = chain.getThisObject()
                val p = popup
                if (!closeNow && Looper.myLooper() === main.looper && window === sheetFor && p != null &&
                    dismiss(p) { method.invoke(window) }) null else chain.proceed()
            }
        }

        mainFloat.methodsAny("onDestroy").forEach { m ->
            api.hook(m).intercept { chain ->
                val window = chain.getThisObject()
                detachExitAnimation(window, "mMainCardGroup")
                if (window === backTapFrame) backTapFrame = null
                if (imageSource?.window === window) imageSource = null
                if (layoutInspector != null && layoutInspector?.parent === window?.fieldDeep("mMainView")?.get(window)) {
                    removeLayoutInspector()
                }
                val p = popup
                if (p != null && p !== exitingSheet && (window === sheetFor || p.hasParent(window?.fieldDeep("mMainView")?.get(window)))) {
                    if (Looper.myLooper() === main.looper) removeSheet()
                    else main.post { if (popup === p) removeSheet() }
                }
                chain.proceed()
            }
        }
        service?.method("cancelTask")?.let { method ->
            api.hook(method).intercept { chain ->
                val self = chain.getThisObject()
                val p = popup
                val window = sheetFor
                if (!closeNow && Looper.myLooper() === main.looper && window != null && p != null && p !== exitingSheet &&
                    self === window.fieldDeep("mService")?.get(window) &&
                    dismiss(p) { method.invoke(self) }) null else chain.proceed()
            }
        }

        FLog.w("Init", "popup hooks installed")
        L.i("Popup", "popup hooks installed")
    }

    // --------------------------------------------------------------- present

    // Observe the host's actual expansion too: a native call site can bypass showMainFloat's hook.
    private fun watchNativeExpansion(cl: ClassLoader, window: Any, root: ViewGroup) {
        val service = cl.cls(SVC)?.field("sIsMainFloatViewShowing") ?: return
        val card = window.fieldDeep("mRecognitionCard")?.get(window) ?: return
        val textMode = card.javaClass.method("isCurrentInTextMode") ?: return
        val tree = root.viewTreeObserver
        val listener = object : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
            private var shortcutPrepared = false

            private fun remove() {
                if (tree.isAlive) tree.removeOnPreDrawListener(this)
                root.removeOnAttachStateChangeListener(this)
            }

            override fun onPreDraw(): Boolean {
                if (Runtime.retired || (sheetFor === window && popup?.isVisible() == true)) {
                    remove()
                } else if (root.isShown && service.getBoolean(null)) {
                    runCatching {
                        if (window === backTapFrame) {
                            if (!shortcutPrepared) {
                                window.fieldDeep("mPickedRect")?.set(window, Rect())
                                if (shortcutNodes(cl).isNotEmpty()) {
                                    backTapFrame = null
                                    present(cl, window, isText = false)
                                } else {
                                    shortcutPrepared = startBackTapSelection(cl, window)
                                    FLog.w("Popup", "shortcut waiting for drag selection")
                                }
                            }
                            // Native entrance callbacks can make the cards visible again.
                            // Keep them hidden until a valid rectangle finishes the shortcut.
                            if (window === backTapFrame) hideHostCard(window)
                        } else {
                            remove()
                            present(cl, window, textMode.invoke(card) == true)
                        }
                    }.onFailure { L.w("Popup", "native expansion fallback failed: $it") }
                }
                return true
            }

            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = remove()
        }
        tree.addOnPreDrawListener(listener)
        root.addOnAttachStateChangeListener(listener)
    }

    private fun startBackTapSelection(cl: ClassLoader, window: Any): Boolean = runCatching {
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return false
        val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap ?: return false
        val factory = window.fieldDeep("mShapeFactory")?.get(window) as? View.OnTouchListener ?: return false
        val clear = factory.javaClass.methodAny("clear") ?: return false
        val frame = factory.javaClass.method("getTrimmingFrame") ?: return false
        clear.invoke(factory, view)
        var drawing = false
        view.setOnTouchListener { _, event ->
            runCatching {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { drawing = true; factory.onTouch(view, event) }
                    MotionEvent.ACTION_MOVE -> if (drawing) factory.onTouch(view, event)
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                        drawing = false
                        clear.invoke(factory, view)
                    }
                    MotionEvent.ACTION_UP -> if (drawing) {
                        drawing = false
                        // Include the release point even if Android did not send a final MOVE.
                        val move = MotionEvent.obtain(event)
                        try {
                            move.action = MotionEvent.ACTION_MOVE
                            factory.onTouch(view, move)
                        } finally { move.recycle() }
                        val selection = (frame.invoke(factory) as? Rect)?.let(::Rect)
                        if (selection == null || shot.isRecycled ||
                            !selection.intersect(0, 0, minOf(view.width, shot.width), minOf(view.height, shot.height)) ||
                            selection.width() < MIN_FRAME || selection.height() < MIN_FRAME) {
                            clear.invoke(factory, view)
                        } else {
                            commitSelection(cl, window, selection)
                        }
                    }
                }
                Unit
            }.onFailure { L.w("Popup", "back tap selection failed: ${it.cause ?: it}") }
            true
        }
        true
    }.onFailure { L.w("Popup", "back tap frame unavailable: ${it.cause ?: it}") }.getOrDefault(false)

    internal fun commitSelection(cl: ClassLoader, window: Any, bounds: Rect, text: String? = null) {
        val view = requireNotNull(window.fieldDeep("mScreenshotView")?.get(window) as? View)
        val shot = requireNotNull(window.fieldDeep("mScreenShot")?.get(window) as? Bitmap)
        val factory = requireNotNull(window.fieldDeep("mShapeFactory")?.get(window))
        val selection = Rect(bounds)
        check(!shot.isRecycled && selection.intersect(0, 0, shot.width, shot.height) && !selection.isEmpty)
        val bitmap = Bitmap.createBitmap(shot, selection.left, selection.top, selection.width(), selection.height())
        requireNotNull(factory.javaClass.methodAny("notifyShapeChanged")).invoke(factory, selection, view)
        requireNotNull(cl.cls(SVC)?.method("setBitmap", Bitmap::class.java)).invoke(null, bitmap)
        requireNotNull(window.fieldDeep("mPickedRect")).set(window, selection)
        requireNotNull(window.javaClass.method("initScreenshotView")).invoke(window)
        if (backTapFrame === window) textPickBundle(cl)?.putBoolean(BackTapHook.MANUAL_PICK, true)
        backTapFrame = null
        present(cl, window, isText = !text.isNullOrBlank())
    }

    private fun dragBundle(pick: Any, isText: Boolean): android.os.Bundle? {
        val type = if (isText) "text_pick" else "image_pick"
        val key = if (isText) "pick_mode" else "image_pick_mode"
        val params = pick.javaClass.getMethod("getParams", String::class.java).invoke(pick, type) as? Map<*, *>
        val data = params?.get(key) as? android.os.Bundle
        return data?.takeIf { it.getBoolean(ScreenHoldReceiver.DIRECT_DRAG) }
    }

    // The splash has queued its loading animation, but the main view may not be attached yet.
    private fun expandDragPick(cl: ClassLoader, window: Any) {
        runCatching {
            val service = cl.cls(SVC) ?: return
            val current = service.field("mCatcherResult") ?: return
            val pick = current.get(null) ?: return
            val isText = service.field("sIsTextMode")?.getBoolean(null) ?: return
            val data = dragBundle(pick, isText) ?: return

            val host = window.fieldDeep("mService")?.get(window) ?: return
            val active = service.field("mMainFloatView") ?: return
            if (active.get(host) !== window) return
            val root = window.fieldDeep("mMainView")?.get(window) as? View ?: return
            val splash = service.field("mSplashFloatView")?.get(host) ?: return
            val show = service.method("showMainFloatView", BOOL) ?: return
            val hide = splash.javaClass.method("hideSplashFloatView", BOOL) ?: return
            // focusScreenCaptureView discards tall rectangles. Restore the actual press
            // hit before showMainFloat posts RectFactory initialization and initImageCard.
            val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap
            val bounds = data.getParcelable("view_rect", Rect::class.java)?.let { Rect(it) }
            if (shot != null && bounds != null && bounds.intersect(0, 0, shot.width, shot.height)) {
                window.fieldDeep("mPickedRect")?.set(window, bounds)
            }
            data.remove(ScreenHoldReceiver.DIRECT_DRAG)
            hide.invoke(splash, false)
            root.post {
                if (Runtime.retired || !root.isAttachedToWindow) return@post
                runCatching {
                    if (active.get(host) === window && current.get(null) === pick) show.invoke(host, isText)
                }.onFailure { FLog.w("Popup", "drag show: ${it.cause ?: it}") }
            }
        }.onFailure { FLog.w("Popup", "drag pick: ${it.cause ?: it}") }
    }

    private fun textPickBundle(cl: ClassLoader): android.os.Bundle? = runCatching {
        val pick = cl.cls(SVC)?.field("mCatcherResult")?.get(null) ?: return null
        val params = pick.javaClass.getMethod("getParams", String::class.java).invoke(pick, "text_pick") as? Map<*, *>
        params?.get("pick_mode") as? android.os.Bundle
    }.getOrNull()

    private fun isBackTapPick(cl: ClassLoader) = textPickBundle(cl)?.getBoolean(BackTapHook.PICK) == true

    private data class MediaBubble(
        val pick: String,
        val splash: java.lang.ref.WeakReference<Any>,
        val card: java.lang.ref.WeakReference<View>,
    )
    private var mediaBubble: MediaBubble? = null
    private data class LayoutSelection(
        val pick: String,
        val path: String,
    )
    private var pendingLayout: LayoutSelection? = null
    private var layoutInspector: View? = null
    private var layoutHiddenViews = emptyList<View>()

    private fun removeLayoutInspector() {
        val view = layoutInspector ?: return
        layoutInspector = null
        (view.parent as? ViewGroup)?.removeView(view)
        layoutHiddenViews.forEach { it.visibility = View.VISIBLE }
        layoutHiddenViews = emptyList()
    }

    private var cardResult = java.lang.ref.WeakReference<Any>(null)
    private var cardPick: String? = null

    internal fun bindCardPick(result: Any, pick: String) {
        cardResult = java.lang.ref.WeakReference(result)
        cardPick = pick
    }

    // A manual crop or a plain-text host result may have no AES bundle at all.
    private fun requestCardLayout(cl: ClassLoader) {
        runCatching {
            val result = cl.cls(SVC)?.field("mCatcherResult")?.get(null) ?: return
            if (cardResult.get() === result) return
            val ctx = Runtime.ctx() ?: return
            if (!layoutCaptureEnabled(ctx)) return
            val top = cl.cls(UTILS)?.method("getTopActivity", android.content.Context::class.java)
                ?.invoke(null, ctx) as? ComponentName ?: return
            if (top.packageName != result.callNoArgs("getInjectorToken").callNoArgs("getPkgName")) return
            val pick = selectedMediaBundle(cl)?.getString(MediaCaptureHook.PICK_ID) ?: java.util.UUID.randomUUID().toString()
            bindCardPick(result, pick)
            if (MediaCaptureHook.layoutFor(pick) != null) return
            val alias = textPickBundle(cl)?.getParcelable(BackTapHook.BALL_ALIAS, ComponentName::class.java)
                ?.takeIf { it.packageName == top.packageName }
            ScreenHoldReceiver.requestShortcutLayout(ctx, alias ?: top, pick)
        }.onFailure { L.w("Popup", "card layout unavailable: $it") }
    }

    private fun selectedMediaPick(cl: ClassLoader): String? {
        val result = cl.cls(SVC)?.field("mCatcherResult")?.get(null) ?: return null
        return if (cardResult.get() === result) cardPick else selectedMediaBundle(cl)?.getString(MediaCaptureHook.PICK_ID)
    }

    private fun selectedMediaBundle(cl: ClassLoader, layoutPick: String? = null): android.os.Bundle? {
        if (!Config.addonAvailable()) return null
        val result = cl.cls(SVC)?.field("mCatcherResult")?.get(null) ?: return null
        val params = result.javaClass.getMethod("getParams", String::class.java)
        var fallback: android.os.Bundle? = null
        for (type in listOf("text_pick", "image_pick")) {
            val map = params.invoke(result, type) as? Map<*, *> ?: continue
            val key = if (type == "text_pick") "pick_mode" else "image_pick_mode"
            val bundle = map[key] as? android.os.Bundle ?: continue
            val id = bundle.getString(MediaCaptureHook.PICK_ID)
            if (id != null) return bundle.takeIf { layoutPick == null || layoutPick == id }
            if (fallback == null || bundle.containsKey("touch_points")) fallback = bundle
        }
        // A card layout requested without an AES hit belongs only to this exact host result.
        if (layoutPick == null || cardPick != layoutPick || cardResult.get() !== result) return null
        return fallback ?: android.os.Bundle.EMPTY
    }

    // A web layout may fill a missing hit, never replace a native selection.
    private fun android.os.Bundle.hasNativeHit() = containsKey(MediaCaptureHook.X_MEDIA) ||
        !getCharSequence("viewContent").isNullOrBlank() || !getString("imgUrl").isNullOrBlank() ||
        !getString("imageUrl").isNullOrBlank() ||
        (!getBoolean(MediaCaptureHook.WEB_PREVIEW) && getParcelable("viewBitmap", Bitmap::class.java) != null)

    private fun bindWebBubble(pick: String, pkg: String?, layout: String) {
        val bubble = mediaBubble?.takeIf { it.pick == pick } ?: return
        val card = bubble.card.get() ?: return
        val splash = bubble.splash.get() ?: return
        if (card.tag !is Boolean || (!layout.contains("HtmlText") && !layout.contains("HtmlImage")) || !layoutCaptureEnabled(card.context) ||
            splash.fieldDeep("mIsFinishing")?.getBoolean(splash) == true) return
        val cl = card.context.classLoader
        val bundle = selectedMediaBundle(cl, pick) ?: return
        if (bundle.hasNativeHit() || bundle.getBoolean(BackTapHook.PICK)) return
        val service = cl.cls(SVC) ?: return
        val result = service.field("mCatcherResult")?.get(null) ?: return
        if (pkg == null || pkg != result.callNoArgs("getInjectorToken").callNoArgs("getPkgName")) return
        val nodes = layoutNodes(layout)
        val node = nodes.getOrNull(webHit(nodes, OcrFallbackHook.touchPoints(result, bundle))) ?: return
        if (node.type == "WebOCR") return
        val text = node.type == "HtmlText"
        if (card.tag != text) {
            val init = splash.javaClass.methodAny("initRecognitionCard") ?: return
            val visibility = card.visibility
            val setType = card.javaClass.method("setType", INT) ?: return
            setType.invoke(card, if (text) 0 else 1)
            try { init.invoke(splash, card) } finally { card.visibility = visibility }
        }
        service.field("sContent")?.set(null, node.text)
        service.field("sIsTextMode")?.setBoolean(null, text)
        val host = splash.fieldDeep("mService")?.get(splash) ?: return
        val window = host.fieldDeep("mMainFloatView")?.get(host) ?: return
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return
        val bounds = screenshotBounds(view, Rect(node.left, node.top, node.right, node.bottom)) ?: return
        OcrFallbackHook.stageWebSelection(window, node.text.takeIf { text }, bounds)
    }

    internal fun onLayout(pick: String, pkg: String?, layout: String) {
        if (Runtime.retired) return
        if (popup?.isVisible() != true) runCatching { bindWebBubble(pick, pkg, layout) }
            .onFailure { L.w("Popup", "web bubble: $it") }
        val window = sheetFor ?: return
        val root = window.fieldDeep("mMainView")?.get(window) as? View ?: return
        if (!layoutCaptureEnabled(root.context) ||
            !runCatching { selectedMediaPick(root.context.classLoader) == pick }.getOrDefault(false)) return
        val model = SheetBus.model
        // A repeated report must not reset the selection in the open layout card.
        if (model.closing || model.layoutMode || model.layoutPick != pick || model.layoutNodes.isNotEmpty()) return
        val nodes = sheetLayout(window, pick, layout)
        model.layoutNodes = nodes
        model.layoutPackage = pkg
        model.layoutSelected = -1
        selectCapturedNode(root.context.classLoader, window)
        FLog.w("bubble", "layout nodes=${nodes.size} pkg=$pkg mode=${model.layoutMode}")
    }

    private fun LayoutNode.isWebNode() = type == "HtmlText" || type == "HtmlImage" || type == "WebOCR"

    // WebView may report the entire browser surface rather than the pressed DOM element.
    private fun webHit(nodes: List<LayoutNode>, points: List<android.graphics.PointF>): Int {
        if (points.isEmpty()) return -1
        fun hit(x: Float, y: Float): Int? {
            var best: Int? = null
            var area = Long.MAX_VALUE
            for (i in nodes.indices) {
                val n = nodes[i]
                if (x < n.left || x >= n.right || y < n.top || y >= n.bottom || !n.isWebNode()) continue
                val size = (n.right - n.left).toLong() * (n.bottom - n.top)
                // Prefer real nodes over OCR, then the tightest hit. An equal-size label is not a picture's text.
                val previous = best?.let { nodes[it] }
                if (previous != null && n.type == "WebOCR" && previous.type != "WebOCR") continue
                if (size < area || (size == area && n.hasImage) || (previous?.type == "WebOCR" && n.type != "WebOCR")) {
                    best = i
                    area = size
                }
            }
            return best
        }
        val a = points.first()
        if (points.size == 1) return hit(a.x, a.y) ?: -1
        val b = points.last()
        return hit((a.x + b.x) / 2, (a.y + b.y) / 2) ?: hit(a.x, a.y) ?: hit(b.x, b.y) ?: -1
    }

    internal fun capturedNodeIndex(nodes: List<LayoutNode>, points: List<android.graphics.PointF>,
                                   screen: Rect?, image: Boolean, webFallback: Boolean = true): Int {
        val web = if (webFallback) webHit(nodes, points) else -1
        if (web >= 0 || screen == null) return web
        // Prefer the complete control over a smaller child inside it, even if the child comes first.
        // The pick contains the full view, but the layout only reports its visible portion.
        var clipped = -1
        for ((index, n) in nodes.withIndex()) {
            val matchesType = if (image) n.hasImage else n.hasText
            if (!matchesType || n.isWebNode()) continue
            if (n.left == screen.left && n.top == screen.top && n.right == screen.right && n.bottom == screen.bottom)
                return index
            if (clipped < 0 && points.isNotEmpty() && screen.contains(n.left, n.top, n.right, n.bottom) &&
                points.all { it.x >= n.left && it.x < n.right && it.y >= n.top && it.y < n.bottom }) clipped = index
        }
        return clipped
    }

    // The AES hit and the layout may arrive in either order. Keep the ordinary tab active.
    private fun selectCapturedNode(cl: ClassLoader, window: Any) {
        val model = SheetBus.model
        if (model.layoutMode || model.closing || model.layoutSelected >= 0 ||
            initialFrame?.first !== window || model.layoutNodes.isEmpty()) return
        val pick = model.layoutPick ?: return
        val bundle = selectedMediaBundle(cl, pick) ?: return
        val native = bundle.hasNativeHit()
        if (!native && model.layoutNodes.none { it.isWebNode() }) return
        val screen = bundle.getParcelable(MediaCaptureHook.PICK_BOUNDS, Rect::class.java)
        val points = if (bundle.getBoolean(BackTapHook.PICK)) emptyList() else {
            val result = cl.cls(SVC)?.field("mCatcherResult")?.get(null) ?: return
            if (model.layoutNodes.any { it.isWebNode() } &&
                model.layoutPackage != result.callNoArgs("getInjectorToken").callNoArgs("getPkgName")) return
            OcrFallbackHook.touchPoints(result, bundle)
        }
        val index = if (native) capturedNodeIndex(model.layoutNodes, points, screen, model.imageMode, webFallback = false)
            else webHit(model.layoutNodes, points)
        if (index >= 0) {
            val n = model.layoutNodes[index]
            val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return
            val bounds = screenshotBounds(view, Rect(n.left, n.top, n.right, n.bottom)) ?: return
            val html = n.type == "HtmlText" || n.type == "HtmlImage"
            // A WebView bitmap can still contain the whole page even when the outline is correct.
            if (html || window.fieldDeep("mPickedRect")?.get(window) != bounds) {
                if (!updateInitialFrame(cl, window, bounds)) return
            }
            model.layoutSelected = index
            if (html) {
                if (window.fieldDeep("mShapeFactory")?.get(window) == null) {
                    // Let initImageCard crop the new mPickedRect instead of reusing the page.
                    cl.cls(SVC)?.let(::clearHostBitmap)
                    model.bitmap = null
                }
                if (n.hasImage) {
                    setInitialImage(cl)
                    if (model.media == null) requestLayoutOriginal(n)
                } else {
                    imageSource = null
                    recognizedBitmap = null
                    setInitialText(window, n.text, original = true)
                }
            } else if (!model.imageMode) nativeTextFrame = initialFrame
            return
        }
        if (model.imageMode || !usesNativeText(window)) return
        val flutter = bundle.getString("taplus_flutter_node")
        val source = bundle.getCharSequence("viewContent")?.toString()?.trim()
        if (source.isNullOrBlank()) return
        val text = source.replace('\n', ' ')
        val hit = bundle.getParcelable(if (flutter == null) "taplus_compose_rect" else "taplus_flutter_rect", Rect::class.java)
        // A Compose row fallback joins its children with newlines but has no control bounds.
        val lines = if (flutter == null && hit == null && '\n' in source) source.lines() else emptyList()
        val matches = model.layoutNodes.withIndex().filter { (_, node) ->
            node.hasText && when {
                flutter != null -> node.path.endsWith(".$flutter") && node.text.trim() == text
                node.type == "ComposeText" -> node.text.trim() == text || node.text.trim() in lines
                else -> node.type.endsWith("TextView") && node.text.trim() == text
            }
        }
        val selected = matches.firstOrNull { (_, n) ->
            hit != null && n.left == hit.left && n.top == hit.top && n.right == hit.right && n.bottom == hit.bottom
        } ?: points.firstNotNullOfOrNull { point ->
            matches.filter { (_, n) ->
                point.x >= n.left && point.x < n.right && point.y >= n.top && point.y < n.bottom
            }.minByOrNull { (_, n) -> (n.right - n.left).toLong() * (n.bottom - n.top) }
        } ?: matches.singleOrNull { it.value.text.trim() == text } ?: return
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return
        val n = selected.value
        val bounds = screenshotBounds(view, Rect(n.left, n.top, n.right, n.bottom)) ?: return
        if (!updateInitialFrame(cl, window, bounds)) return
        nativeTextFrame = initialFrame
        if (n.text.trim() != text) {
            imageOcrText = window to n.text
            model.setOriginal(n.text, Config.get(Runtime.ctx(), Config.SINGLE_HAN))
        }
        model.layoutSelected = selected.index
    }

    internal fun onLayoutOriginal(request: String, media: com.taplus.enhance.model.MediaCapture) {
        val model = SheetBus.model
        if (model.layoutImageRequest != request || model.closing) return
        model.layoutCapturePending = false
        model.layoutImageRequest = null
        if (model.layoutNodes.getOrNull(model.layoutSelected)?.type == "HtmlImage" && !media.mime.startsWith("image/")) return
        if (model.layoutMode) model.layoutImage = media
        else if (model.media == null) model.media = media
    }

    private fun requestLayoutOriginal(node: com.taplus.enhance.model.LayoutNode) {
        val model = SheetBus.model
        model.layoutImage = null
        model.layoutCapturePending = false
        model.layoutImageRequest = null
        val pick = model.layoutPick
        val target = model.layoutPackage
        val ctx = Runtime.ctx()
        val request = if (node.hasImage && pick != null && target != null && ctx != null)
            "layout:${java.util.UUID.randomUUID()}" else null
        android.util.Log.i("TaplusMediaRoute", "$pick layout selected path=${node.path} type=${node.type}" +
            " image=${node.hasImage} request=$request")
        if (request == null || ctx == null) return
        model.layoutImageRequest = request
        runCatching {
            ctx.sendBroadcast(Intent("com.taplus.enhance.LAYOUT_NODE").setPackage(target)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(MediaCaptureHook.PICK_ID, pick).putExtra("path", node.path)
                .putExtra("request", request))
        }.onFailure {
            model.layoutImageRequest = null
            android.util.Log.w("TaplusMediaRoute", "$request layout send failed: ${it.javaClass.simpleName}")
        }
    }

    private fun layoutCaptureEnabled(ctx: android.content.Context): Boolean =
        com.taplus.enhance.config.Config.layoutCaptureEnabled(ctx)

    private fun opensLayout(cl: ClassLoader): Boolean {
        val bundle = textPickBundle(cl) ?: return false
        return bundle.getBoolean(BackTapHook.PICK) && !bundle.getBoolean(BackTapHook.MANUAL_PICK)
    }

    private fun shortcutNodes(cl: ClassLoader): List<LayoutNode> = if (!opensLayout(cl)) emptyList() else selectedMediaPick(cl)
        ?.let(MediaCaptureHook::layoutFor)?.let { layoutNodes(it.second) }.orEmpty()

    private fun sheetLayout(window: Any, pick: String, raw: String): List<LayoutNode> {
        val parsed = parseLayout(raw)
        val nodes = parsed.filter { it.isContent() }
        val area = parsed.firstOrNull { it.type == "GeckoViewport" } ?: return nodes
        val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View
        if (shot == null || view == null || shot.isRecycled) return nodes
        main.post {
            val model = SheetBus.model
            if (sheetFor !== window || model.layoutPick != pick || model.closing || shot.isRecycled) return@post
            val origin = IntArray(2).also(view::getLocationOnScreen)
            val crop = Rect(area.left, area.top, area.right, area.bottom)
            crop.offset(-origin[0], -origin[1])
            if (!crop.intersect(0, 0, shot.width, shot.height)) return@post
            val ctx = view.context.applicationContext
            imageWorker.execute {
                val lines = runCatching {
                    val page = Bitmap.createBitmap(shot, crop.left, crop.top, crop.width(), crop.height())
                    try { OcrFallbackHook.browserLines(page, ctx, ctx.classLoader) }
                    finally { if (page !== shot) page.recycle() }
                }.getOrNull() ?: return@execute
                val extra = lines.mapIndexedNotNull { i, (text, rect) ->
                    if (!rect.intersect(0, 0, crop.width(), crop.height())) return@mapIndexedNotNull null
                    rect.offset(crop.left + origin[0], crop.top + origin[1])
                    LayoutNode("${area.path}.$i", area.depth + 1, "WebOCR", rect.toShortString(),
                        rect.left, rect.top, rect.right, rect.bottom, true, false, text)
                }
                if (extra.isEmpty()) return@execute
                main.post {
                    if (!Runtime.retired && sheetFor === window && model.layoutPick == pick && !model.closing &&
                        model.layoutNodes.none { it.type == "WebOCR" } && layoutCaptureEnabled(ctx)) {
                        model.layoutNodes = model.layoutNodes + extra
                        selectCapturedNode(ctx.classLoader, window)
                    }
                }
            }
        }
        return nodes
    }

    private fun LayoutNode.isContent() = right > left && bottom > top && (hasImage || (hasText && text.isNotBlank()))

    internal fun layoutNodes(raw: String) = parseLayout(raw).filter { it.isContent() }

    private fun parseLayout(raw: String): List<com.taplus.enhance.model.LayoutNode> {
        if (raw.isEmpty()) return emptyList()
        val nodes = ArrayList<com.taplus.enhance.model.LayoutNode>()
        for (line in raw.split('\n')) {
            if (line.isEmpty()) continue
            val fields = line.split('\u0001')
            if (fields.size < 6) continue
            val depth = fields[1].toIntOrNull() ?: continue
            val flags = fields[4].toIntOrNull() ?: 0
            val bounds = fields[3].split(',').mapNotNull { it.toIntOrNull() }
            nodes.add(
                com.taplus.enhance.model.LayoutNode(
                    path = fields[0],
                    depth = depth,
                    type = fields[2],
                    size = fields[3],
                    left = bounds.getOrElse(0) { 0 },
                    top = bounds.getOrElse(1) { 0 },
                    right = bounds.getOrElse(2) { 0 },
                    bottom = bounds.getOrElse(3) { 0 },
                    hasText = flags and 1 != 0,
                    hasImage = flags and 2 != 0,
                    hasAnimation = flags and 4 != 0,
                    text = fields[5],
                )
            )
        }
        return nodes
    }

    internal fun onCaptureStarted(pick: String) {
        if (Runtime.retired) return
        if (pick.startsWith("layout:")) {
            val model = SheetBus.model
            if (model.layoutImageRequest == pick && !model.closing) {
                model.layoutCapturePending = MediaCaptureHook.pendingFor(pick)
            }
            return
        }
        val window = sheetFor ?: return
        if (popup?.isVisible() != true) return
        val root = window.fieldDeep("mMainView")?.get(window) as? View ?: return
        if (!runCatching { selectedMediaPick(root.context.classLoader) == pick }.getOrDefault(false)) return
        if (initialFrame?.first === window) SheetBus.model.capturePending = MediaCaptureHook.pendingFor(pick)
    }

    internal fun onSelectedMedia(pick: String, media: com.taplus.enhance.model.MediaCapture) {
        if (Runtime.retired) return
        val window = sheetFor
        if (window != null && popup?.isVisible() == true) {
            val root = window.fieldDeep("mMainView")?.get(window) as? View
            if (root != null && runCatching { selectedMediaPick(root.context.classLoader) == pick }.getOrDefault(false)) {
                if (SheetBus.model.layoutPick != pick) return
                SheetBus.model.capturePending = false
                val initial = initialFrame
                if (initial?.first !== window ||
                    window.fieldDeep("mPickedRect")?.get(window) != initial.second) return
                SheetBus.model.media = media
                applyPickedImageFrame(root.context.classLoader, window)
                return
            }
        }
        if (media.video || media.animated || media.stillImage) return
        val bubble = mediaBubble?.takeIf { it.pick == pick } ?: return
        val splash = bubble.splash.get() ?: return
        val card = bubble.card.get() ?: return
        runCatching {
            if (selectedMediaPick(card.context.classLoader) == pick) initFileBubble(splash, card, media)
        }.onFailure { L.w("Popup", "selected file bubble: ${it.message}") }
    }

    private fun screenshotBounds(view: View, screen: Rect): Rect? {
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val rect = Rect(screen)
        rect.offset(-origin[0], -origin[1])
        return rect.takeIf { it.intersect(0, 0, view.width, view.height) }
    }

    /** The host bundle carries the exact hit; only its own completed original can move the frame. */
    private fun applyPickedImageFrame(cl: ClassLoader, window: Any) {
        val model = SheetBus.model
        val pick = model.layoutPick ?: return
        val media = model.media ?: return
        if (Runtime.retired || window !== sheetFor || model.closing || model.layoutMode || !model.imageMode ||
            model.layoutNodes.getOrNull(model.layoutSelected)?.isWebNode() == true ||
            pickedImageFrame || initialFrame?.first !== window || media.video || (!media.animated && !media.stillImage) ||
            MediaCaptureHook.forPick(pick) !== media) return
        val bundle = runCatching { selectedMediaBundle(cl) }.getOrNull() ?: return
        if (bundle.getString(MediaCaptureHook.PICK_ID) != pick) return
        val screen = bundle.getParcelable(MediaCaptureHook.PICK_BOUNDS, Rect::class.java) ?: return
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return
        // Wait for initImageCard or pre-draw so the shape and the screenshot crop change together.
        if (!view.isLaidOut || window.fieldDeep("mShapeFactory")?.get(window) == null) return
        val bounds = screenshotBounds(view, screen) ?: return
        if (!updateInitialFrame(cl, window, bounds)) return

        setInitialImage(cl)
        FLog.w("bubble", "picked image frame pick=$pick bounds=$bounds")
    }

    private fun setInitialImage(cl: ClassLoader) {
        val model = SheetBus.model
        model.imageMode = true
        nativeTextFrame = null
        pickedImageFrame = true
        imageSource = null // Invalidate the provisional host lookup, not the captured original.
        imageRequest++
        loadingToken++
        recognizedBitmap = null
        imageOcrText = null
        model.text = null
        model.setWords(emptyList())
        model.loading = false
        model.canRetry = false
        model.imageLoading = model.bitmap == null
        recognizeInitialImage(cl)
    }

    private fun applyLayoutNode(cl: ClassLoader, window: Any, node: com.taplus.enhance.model.LayoutNode) {
        val bounds = runCatching {
            val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return@runCatching null
            val rect = screenshotBounds(view, Rect(node.left, node.top, node.right, node.bottom))
                ?: return@runCatching null
            val current = window.fieldDeep("mPickedRect")?.get(window) as? Rect ?: return@runCatching null
            val card = window.fieldDeep("mRecognitionCard")?.get(window) ?: return@runCatching null
            rect.takeIf { OcrFallbackHook.applyFrame(cl, window, card, current, it) }
        }.getOrNull()
        val model = SheetBus.model
        imageRequest++
        loadingToken++
        recognizedBitmap = null
        imageSource = null
        clearAnimatedImage()
        // Show the selected screenshot immediately; a successful original replaces it asynchronously.
        model.bitmap = if (bounds != null)
            PopupWindow.toImageBitmap(hostBitmap(cl)) else null
        model.imageLoading = false
        model.loading = false
        model.canRetry = false
        model.recommends.clear()
        model.text = node.text.takeIf { node.hasText }
        model.setWords(segment(model.text, emptyList()))
        val currentFrame = bounds ?: window.fieldDeep("mPickedRect")?.get(window) as? Rect
        nativeTextFrame = if (node.hasText && currentFrame != null) window to Rect(currentFrame) else null
        imageOcrText = if (node.hasText) window to node.text else null
        FLog.w("bubble", "layout node selected path=${node.path} nativeBounds=$bounds")
    }

    private fun initFileBubble(splash: Any, card: View, media: com.taplus.enhance.model.MediaCapture) {
        val ctx = card.context
        val label = "文件"
        runCatching {
            val module = Runtime.api?.moduleApplicationInfo ?: return@runCatching
            val resources = ctx.packageManager.getResourcesForApplication(module)
            val icon = card.callNoArgs("getRecognitionIcon") as? android.widget.ImageView
            icon?.setImageDrawable(resources.getDrawable(com.taplus.enhance.R.drawable.ic_media_file, null))
        }.onFailure { L.w("Popup", "file bubble icon: ${it.message}") }
        (card.callNoArgs("getRecognitionText") as? android.widget.TextView)?.text = label
        card.contentDescription = label
        card.setOnClickListener {
            runCatching {
                MediaCaptureHook.share(ctx, media)
                splash.javaClass.getMethod("hideSplashFloatView", Boolean::class.javaPrimitiveType).invoke(splash, true)
            }.onFailure { L.w("Popup", "share selected file: ${it.message}") }
        }
    }

    private fun present(cl: ClassLoader, self: Any?, isText: Boolean) {
        if (Runtime.retired || (self != null && sheetFor === self && popup?.isVisible() == true)) return
        val ctx = Runtime.ctx() ?: run { FLog.w("Popup", "no ctx"); return }
        val root = self?.fieldDeep("mMainView")?.get(self) as? ViewGroup ?: return
        // A preloaded sheet belongs to its original window, never to the next native pick.
        popup?.takeUnless { it.hasParent(root) }?.let { removeSheet() }
        lastMainFloat = self
        sheetFor = self

        val model = SheetBus.model
        requestCardLayout(cl)
        val mediaPick = runCatching { selectedMediaPick(cl) }.getOrNull()
        val cachedLayout = mediaPick?.takeIf { layoutCaptureEnabled(ctx) }?.let(MediaCaptureHook::layoutFor)
        val selection = pendingLayout?.takeIf { it.pick == mediaPick }
        pendingLayout = null
        val nodes = if (cachedLayout != null && mediaPick != null) sheetLayout(self, mediaPick, cachedLayout.second) else emptyList()
        val selectedNode = selection?.let { request -> nodes.firstOrNull { it.path == request.path } }
        val selected = runCatching { selectedMediaBundle(cl, mediaPick) }.getOrNull()
        val webPreview = selected?.getBoolean(MediaCaptureHook.WEB_PREVIEW) == true
        val xMedia = if (isText) null else selected?.getString(MediaCaptureHook.X_MEDIA)
        model.deferImageOcr = xMedia != null
        model.xVideo = xMedia == "video"
        val nativeBounds = if (!isText && !webPreview && selectedNode == null) runCatching {
            val pick = cl.cls(SVC)?.field("mCatcherResult")?.get(null) ?: return@runCatching null
            val params = pick.javaClass.getMethod("getParams", String::class.java)
                .invoke(pick, "image_pick") as? Map<*, *>
            val bundle = params?.get("image_pick_mode") as? android.os.Bundle ?: return@runCatching null
            if (!bundle.containsKey("viewBitmap") && bundle.getString("imgUrl").isNullOrBlank()) return@runCatching null
            val bounds = OcrFallbackHook.nativeImageBounds(self, pick, bundle, ctx) ?: return@runCatching null
            val field = self.fieldDeep("mPickedRect") ?: return@runCatching null
            if (field.get(self) == bounds) return@runCatching null
            field.set(self, Rect(bounds))
            bounds
        }.onFailure { L.w("Popup", "native image bounds unavailable: $it") }.getOrNull() else null
        // Keep the initial bounds so late OCR cannot override a frame the user moved.
        initialFrame = self to (self.fieldDeep("mPickedRect")?.get(self) as? Rect)?.let { Rect(it) }
        // OCR can move the initial frame before showMainFloat; only later edits invalidate the source.
        imageSource?.takeIf { it.window === self }?.let { source ->
            val initialRect = (self.fieldDeep("mPickedRect")?.get(self) as? Rect)?.let { Rect(it) }
            imageSource = source.copy(rect = initialRect)
        }
        nativeTextFrame = null; imageOcrText = null; imageRequest++
        pickedImageFrame = false
        model.imageMode = !isText
        model.media = if (webPreview) null else mediaPick?.let(MediaCaptureHook::forPick)
        model.capturePending = model.media == null && mediaPick != null && MediaCaptureHook.pendingFor(mediaPick)
        model.layoutNodes = nodes
        model.layoutPackage = cachedLayout?.first
        model.layoutPick = mediaPick
        model.layoutImageRequest = null
        model.layoutCapturePending = false
        model.layoutImage = null
        model.layoutSelected = if (selectedNode == null) -1 else nodes.indexOfFirst { it.path == selectedNode.path }
        model.layoutMode = model.layoutSelected >= 0
        model.layoutFocus = if (model.layoutMode || (nodes.isNotEmpty() && opensLayout(cl))) 1 else 0
        model.canRetry = false
        val source = imageSource?.takeIf { it.window === self }
        val originalUri = source?.uri?.takeIf { model.media == null }
        val guide = source?.sampleId?.let(ViewGifCapture::guide)
        model.guideAnimation = guide
        if (guide == null && source != null && (originalUri != null || source.sampleId != null)) {
            imageWorker.execute {
                val picked = originalUri?.let { AnimatedImageExport.pickedMedia(ctx, it) }
                val animation = if (picked?.video == true || (picked?.animated == true && !picked.wxgf)) null else
                    source.sampleId?.let(ViewGifCapture::await)?.let { AnimatedImageExport.preview(ctx, it) }
                // The UI thread may have found the guide composition while await() was waiting for frames.
                val readyGuide = source.sampleId?.let(ViewGifCapture::guide)
                main.post {
                    if (sheetFor !== self || SheetBus.model !== model || model.closing ||
                        imageSource !== source || self.fieldDeep("mPickedRect")?.get(self) != source.rect ||
                        (source.bitmap != null && source.bitmap !== hostBitmap(cl))) {
                        animation?.file?.delete()
                        picked?.let { ShareCache.discard(ctx, Uri.parse(it.uri)) }
                        return@post
                    }
                    if (picked != null && model.media == null) model.media = picked
                    else picked?.let { ShareCache.discard(ctx, Uri.parse(it.uri)) }
                    if (readyGuide != null) model.guideAnimation = readyGuide
                    if (animation != null) model.animatedImage = animation
                }
            }
        }

        if (isText) {
            val svc = cl.cls(SVC)
            val text = runCatching {
                val clipboardMode = svc?.field("sIsClipboardViewShowing")?.getBoolean(null) == true
                svc?.field(if (clipboardMode) "sClipboardContent" else "sContent")?.get(null) as? String
            }.getOrNull().orEmpty().let { selectedNode?.text ?: it }
            model.text = text
            if (text.isNotBlank()) nativeTextFrame = initialFrame
            if (selectedNode == null && OcrFallbackHook.isOriginal(self)) model.setOriginal(text, Config.get(Runtime.ctx(), Config.SINGLE_HAN))
            else if (text.isNotBlank()) model.setWords(segment(text, emptyList()))
            model.bitmap = PopupWindow.toImageBitmap(hostBitmap(cl))
            val needLoading = model.words.isEmpty() && text.isNotEmpty()
            model.loading = needLoading
            if (needLoading) beginLoading()   // 排看门狗：OCR 卡死也能自动结束并重置引擎
            model.imageLoading = model.bitmap == null
            FLog.w("Popup", "text len=${text.length} words=${model.words.size}")
        } else {
            model.text = null
            val bmp = hostBitmap(cl)
            model.bitmap = PopupWindow.toImageBitmap(bmp)
            model.imageLoading = bmp == null
            model.loading = !model.deferImageOcr
            if (model.loading) beginLoading()
            model.setWords(emptyList())
            model.recommends.clear()
            FLog.w("Popup", "image ${bmp?.width}x${bmp?.height}")
        }

        SheetBus.onUiAction = { action -> handle(cl, ctx, action) }
        val p = popup ?: PopupWindow(self.fieldDeep("mScreenshotView")?.get(self) as? View).also { popup = it }
        if (p.show(root)) {
            sheetWarmed = true
            if (selectedNode == null) hideHostCard(self)
            if (webPreview && nodes.isNotEmpty()) selectCapturedNode(cl, self)
            // RectFactory is shared, but it is the screenshot view's own shape that is drawn.
            // Check once after the host's posted clear/initialization, not during a drag.
            root.doOnPreDraw {
                if (sheetFor === self && !model.closing && selectedNode != null) {
                    removeLayoutInspector()
                    hideHostCard(self)
                    applyLayoutNode(cl, self, selectedNode)
                    requestLayoutOriginal(selectedNode)
                } else if (sheetFor === self && !model.closing) runCatching {
                    selectCapturedNode(cl, self)
                    applyPickedImageFrame(cl, self)
                    if (pickedImageFrame) return@runCatching
                    val view = self.fieldDeep("mScreenshotView")?.get(self) as? View ?: return@runCatching
                    val shapeField = view.fieldDeep("shape") ?: return@runCatching
                    val drawn = shapeField.get(view)
                    if (nativeBounds == null && drawn != null && (drawn.javaClass.methodAny("getSelectionRect")?.invoke(drawn) as? Rect)?.isEmpty == false) return@runCatching
                    val bounds = self.fieldDeep("mPickedRect")?.get(self) as? Rect ?: return@runCatching
                    val rect = Rect(bounds)
                    if (!rect.intersect(0, 0, view.width, view.height)) return@runCatching
                    val factory = self.fieldDeep("mShapeFactory")?.get(self) ?: return@runCatching
                    factory.javaClass.methodAny("notifyShapeChanged")?.invoke(factory, rect, view)
                }
            }
            if (!isText || model.text.isNullOrBlank() || imageSource?.window === self) main.post {
                if (sheetFor === self && !model.closing) recognizeInitialImage(cl)
            }
            main.postDelayed({ if (lastMainFloat === self && SheetBus.model === model && !model.layoutMode && initialFrame?.first === self) {
                val bmp = hostBitmap(cl)
                SheetBus.model.bitmap = PopupWindow.toImageBitmap(bmp)
                SheetBus.model.imageLoading = false
                if (!isText || model.text.isNullOrBlank() || imageSource?.window === self) recognizeInitialImage(cl)
            } }, 250L)
        } else {
            FLog.w("Popup", "show failed; keeping host card")
            popup = null
        }
    }

    /** 把宿主底部卡片组隐藏，只留背景/截图/选择框。 */
    private fun hideHostCard(self: Any?) {
        val v = self ?: return
        val group = runCatching {
            v.fieldDeep("mMainCardGroup")?.get(v) as? View
        }.getOrNull() ?: return
        if (group.visibility != View.INVISIBLE) {
            group.visibility = View.INVISIBLE
            FLog.w("Popup", "host card group hidden")
        }
    }

    // Both host exit listeners call service.cancelTask() after 200 ms. Once this window is
    // destroyed a new pick can already own the service. Android also calls onEnd on cancel.
    private fun detachExitAnimation(window: Any?, field: String) {
        if (window == null || Looper.myLooper() !== main.looper) return
        runCatching {
            if (window.fieldDeep("mIsFinishing")?.getBoolean(window) != true) return
            val view = window.fieldDeep(field)?.get(window) as? View ?: return
            view.animate().setListener(null).cancel()
        }.onFailure { L.w("Popup", "exit cleanup failed: ${it.javaClass.simpleName}") }
    }

    private fun dismiss(p: PopupWindow, immediate: Boolean = false, finishHost: () -> Unit): Boolean {
        SheetBus.model.closing = true
        if (immediate) {
            // 点 X：先启动卡片退出动画（保留视觉），再立刻让宿主隐藏、解除全屏触摸拦截并收掉选框；
            // 卡片视图等动画播完再拆，closeNow 让宿主隐藏的 hook 直接放行、不被这里再次拦截。
            closeNow = true
            exitingSheet = p
            p.slideOutThen { }
            // 不依赖动画结束回调（cancel 会吞掉 onEnd）：按退场时长兜底拆除卡片视图。
            main.postDelayed({
                exitingSheet = null
                if (popup === p) removeSheet()
            }, 260L)
            try { finishHost() } finally { closeNow = false }
            return true
        }
        return p.slideOutThen {
            if (popup === p) {
                removeSheet()
                finishHost()
            }
        }
    }

    private fun clearAnimatedImage() {
        val model = SheetBus.model
        model.animatedImage?.file?.delete()
        model.animatedImage = null
    }

    private fun removeSheet() {
        val p = popup
        popup?.hide()
        if (exitingSheet === p) exitingSheet = null
        clearAnimatedImage()
        popup = null
        lastMainFloat = null
        sheetFor = null
        copiedText = null
        recognizedBitmap = null
        imageOcrText = null
        framePinch = null
        hostGesture = false
        touchStartedOnSheet = false
        initialFrame = null
        pickedImageFrame = false
        nativeTextFrame = null
        imageRequest++
        loadingToken++
        SheetBus.model = com.taplus.enhance.popup.SheetModel()
    }

    // --------------------------------------------------------------- actions

    private fun handle(cl: ClassLoader, ctx: android.content.Context, action: String) {
        if (!action.startsWith("dragTo:")) FLog.w("Popup", "action=$action")
        val model = SheetBus.model
        fun actionText() = if (action == "copyLayoutText" || action == "shareLayoutText") {
            model.layoutNodes.getOrNull(model.layoutSelected)?.text.orEmpty()
        } else model.selectedText().ifEmpty { model.text.orEmpty() }
        when {
            action == "close" -> {
                // 点 X：立即解除屏幕锁定，卡片退出动画照常播放；选框随宿主隐藏一起消失。
                val p = popup
                val w = sheetFor
                if (p != null && w != null && Looper.myLooper() === main.looper) {
                    dismiss(p, immediate = true) { w.javaClass.getMethod("hideMainFloatView").invoke(w) }
                } else {
                    closeNow = true
                    SheetBus.model.closing = true
                    try {
                        sheetFor?.javaClass?.getMethod("hideMainFloatView")?.invoke(sheetFor)
                    } catch (t: Throwable) {
                        FLog.w("Popup", "close hideMainFloatView: ${t.message}")
                        cancelTask(cl)
                    } finally {
                        closeNow = false
                        main.post { removeSheet() }
                    }
                }
            }

            action == "copy" || action == "copyLayoutText" -> {
                val text = actionText()
                if (text.isEmpty()) return
                copiedText = text
                invoke(cl.cls(UTILS), "copyToClipboard",
                    arrayOf(android.content.Context::class.java, String::class.java), ctx, text)
            }

            action == "search" -> searchInBrowser(ctx, model.selectedText().ifEmpty { model.text.orEmpty() })

            action == "translate" -> translate(cl, ctx, model.selectedText().ifEmpty { model.text.orEmpty() })

            action == "selectAll" -> model.toggleAll()

            action == "share" || action == "shareLayoutText" -> {
                shareText(ctx, actionText())
                cancelTask(cl)
            }

            action == "shareImage" || action == "save" -> exportImage(cl, ctx, share = action == "shareImage")

            action == "copyImage" -> {
                if (model.livePhotoMedia != null) exportLivePhoto(cl, ctx, "copyLivePhoto") else copyImage(ctx)
            }

            action == "retry" -> {
                model.loading = true
                // 重试前先重置本地 OCR 引擎（卡死的 binder 单例），否则重试还是会卡住
                OcrFallbackHook.resetLocalOcr(cl)
                recognizeInitialImage(cl, retry = true)
            }


            action == "scan" -> scan(cl, ctx, ImageScanAction.QR)
            action == "object" -> scan(cl, ctx, ImageScanAction.OBJECT)

            action == "tabImage" -> switchHostTab(cl, false)
            action == "tabText" -> {
                switchHostTab(cl, true)
                if (model.deferImageOcr && !model.layoutMode) {
                    model.deferImageOcr = false
                    recognizeInitialImage(cl)
                }
            }
            action == "tabMedia" -> Unit // our own page; no host tab
            action == "shareFile" -> {
                val media = model.media ?: return
                MediaCaptureHook.share(ctx, media)
                cancelTask(cl)
            }
            action == "copyLivePhoto" || action == "shareLivePhoto" || action == "saveLivePhoto" -> exportLivePhoto(cl, ctx, action)
            action == "shareMedia" || action == "saveMedia" || action == "copyMedia" -> exportMedia(cl, ctx, action)

            action.startsWith("layoutNode:") -> {
                val index = action.removePrefix("layoutNode:").toIntOrNull() ?: return
                val node = model.layoutNodes.getOrNull(index) ?: return
                val window = sheetFor ?: return
                model.layoutMode = true
                model.layoutSelected = index
                applyLayoutNode(cl, window, node)
                requestLayoutOriginal(node)
            }
            action.startsWith("word:") ->
                action.removePrefix("word:").toIntOrNull()?.let { model.toggle(it) }

            // 拖选：动作逐一对应宿主 DragSelectTouchListener 的三个时机
            action.startsWith("dragStart:") ->
                action.removePrefix("dragStart:").toIntOrNull()?.let { model.startDragSelect(it) }

            action.startsWith("dragTo:") ->
                action.removePrefix("dragTo:").toIntOrNull()?.let { model.dragSelectTo(it) }

            action == "dragEnd" -> model.finishDragSelect()

            action.startsWith("rec:") -> {
                val idx = action.removePrefix("rec:").toIntOrNull() ?: return
                openRecommend(cl, ctx, model.recommends.getOrNull(idx)?.tag)
            }
        }
    }

    /** 切到宿主的图片/文字页，让宿主自己加载图片识别与推荐。 */
    private fun switchHostTab(cl: ClassLoader, text: Boolean) {
        // Layout pages use the selected node, not the host's original pick.
        if (SheetBus.model.layoutMode) return
        runCatching {
            val card = cl.cls("com.miui.contentextension.text.cardview.TaplusRecognitionExpandedCard")
            val window = lastMainFloat ?: return
            val f = window.fieldDeep("mRecognitionCard")?.get(window) ?: return
            card?.methodsAny("doSwitchRecognition")?.firstOrNull()?.invoke(f, text)
            FLog.w("Popup", "switchTab text=$text")
        }.onFailure { FLog.w("Popup", "switchTab: ${it.message}") }
    }

    private fun translate(cl: ClassLoader, ctx: android.content.Context, words: String) {
        if (words.isEmpty()) return
        val viaAi = runCatching {
            val aiw = cl.cls(AIW) ?: return@runCatching false
            val should = aiw.methodsAny("shouldStartAiWindow")
                .firstOrNull()?.invoke(null, ctx) as? Boolean ?: false
            if (should) {
                aiw.methodsAny("startAiWindow").firstOrNull()?.invoke(null, ctx, words)
                true
            } else false
        }.getOrDefault(false)
        if (viaAi) {
            cancelTask(cl)
            return
        }
        runCatching {
            val obs = stringObserver(cl, ctx, "translate")
            val translate = cl.cls(THIRD)?.methodsAny("doTextTranslate")?.firstOrNull() ?: return
            if (obs != null) pendingTranslations.add(obs)
            try { translate.invoke(null, words, obs) }
            catch (t: Throwable) {
                if (obs != null) pendingTranslations.remove(obs)
                throw t
            }
        }.onFailure { FLog.w("Popup", "translate: ${it.message}") }
    }

    private fun scan(cl: ClassLoader, ctx: android.content.Context, code: Int) {
        if (ImageScanAction.launch(ctx, code) { hostBitmap(cl) }) {
            cancelTask(cl)
        }
    }

    private fun openRecommend(cl: ClassLoader, ctx: android.content.Context, info: Any?) {
        val o = info ?: return
        runCatching {
            val apps = cl.cls(APPS) ?: return@runCatching
            val intent = apps.methodsAny("generateOpenIntent")
                .firstOrNull { it.parameterTypes.size == 2 }
                ?.invoke(null, ctx, o) as? android.content.Intent ?: return@runCatching
            apps.methodsAny("startActivity")
                .firstOrNull()
                ?.invoke(null, ctx, intent)
            FLog.w("Popup", "rec opened")
        }.onFailure { FLog.w("Popup", "rec: ${it.message}") }
        cancelTask(cl)
    }

    // ------------------------------------------------------------- host data

    private var lastMainFloat: Any? = null

    private fun clearHostBitmap(service: Class<*>) {
        service.method("setBitmap", Bitmap::class.java)?.invoke(null, null)
        service.method("setBackupBitmap", Bitmap::class.java)?.invoke(null, null)
    }

    private fun hostBitmap(cl: ClassLoader): Bitmap? {
        val svc = cl.cls(SVC) ?: return null
        for (name in arrayOf("getBitmap", "getBackupBitmap")) {
            val b = runCatching { svc.methodsAny(name).firstOrNull()?.invoke(null) as? Bitmap }
                .getOrNull()
            if (b != null && !b.isRecycled && b.width > 0) return b
        }
        return null
    }

    private fun searchInBrowser(ctx: android.content.Context, text: String) {
        runCatching {
            val intent = CopyDirectEngine.browserSearchIntent(ctx, text)
            if (intent == null) {
                if (text.isNotBlank()) android.widget.Toast.makeText(ctx,
                    "当前浏览器未提供搜索入口，请复制文字到浏览器搜索", android.widget.Toast.LENGTH_LONG).show()
                return
            }
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { L.w("Popup", "browser search failed: ${it.javaClass.simpleName}") }
    }

    /** 宿主 ContentCatcherUtil.isCatcherSupportDoublePress：双指模式下宿主不靠单点关闭 */
    private fun doublePressMode(): Boolean = runCatching {
        val ctx = Runtime.ctx() ?: return false
        android.provider.Settings.System.getInt(ctx.contentResolver, "support_long_press_mode", 1) == 2
    }.getOrDefault(false)

    private fun withFrameHandle(view: View, rect: Rect, x: Float, y: Float): Boolean {
        val handle = 36f * view.resources.displayMetrics.density
        return x >= rect.left - handle && x <= rect.right + handle &&
            y >= rect.top - handle && y <= rect.bottom + handle
    }

    /** 触点是否落在宿主选框上（含四周把手余量）：是就不算「点外面」，交给宿主拖框处理 */
    private fun inSelectionFrame(rawX: Float, rawY: Float): Boolean = runCatching {
        val window = sheetFor ?: return false
        val view = window.fieldDeep("mScreenshotView")?.get(window) as? View ?: return false
        val rect = window.fieldDeep("mPickedRect")?.get(window) as? Rect ?: return false
        val origin = IntArray(2)
        view.getLocationOnScreen(origin)
        view.isShown && !rect.isEmpty && withFrameHandle(view, rect, rawX - origin[0], rawY - origin[1])
    }.getOrDefault(false)

    private fun cancelTask(cl: ClassLoader) {
        runCatching {
            cl.cls(SVC)?.methodsAny("cancelTask")?.firstOrNull()?.invoke(lastMainFloat?.fieldDeep("mService")?.get(lastMainFloat))
        }.onFailure { FLog.w("Popup", "cancelTask: ${it.message}") }
    }

    private fun shareText(ctx: android.content.Context, text: String) {
        if (text.isEmpty()) return
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, text)
        }
        runCatching {
            ctx.startActivity(
                android.content.Intent.createChooser(intent, "分享")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { FLog.w("Popup", "share: ${it.message}") }
    }

    private fun exportLivePhoto(cl: ClassLoader, ctx: android.content.Context, action: String) {
        if (exportingImage) return
        val model = SheetBus.model
        val media = model.livePhotoMedia ?: return
        val copy = action == "copyLivePhoto"
        val transfer = copy || action == "shareLivePhoto"
        exportingImage = true
        imageWorker.execute {
            val output = AnimatedImageExport.exportLivePhoto(ctx, media, share = transfer)
            main.post {
                exportingImage = false
                if (transfer && output != null) {
                    if (SheetBus.model !== model || model.closing || model.livePhotoMedia !== media) {
                        ShareCache.discard(ctx, output.uri)
                    } else if (copy) {
                        if (!copyMediaUri(ctx, output.uri, output.mime, "实况照片")) ShareCache.discard(ctx, output.uri)
                    } else {
                        shareImageUri(ctx, output.uri, output.mime)
                        cancelTask(cl)
                    }
                } else {
                    val message = when {
                        output != null -> "已保存实况照片至 Pictures/Taplus"
                        copy -> "复制实况照片失败"
                        transfer -> "分享实况照片失败"
                        else -> "保存实况照片失败"
                    }
                    android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun exportMedia(cl: ClassLoader, ctx: android.content.Context, action: String) {
        if (SheetBus.model.livePhotoMedia != null) {
            exportLivePhoto(cl, ctx, when (action) {
                "copyMedia" -> "copyLivePhoto"
                "shareMedia" -> "shareLivePhoto"
                else -> "saveLivePhoto"
            })
            return
        }
        if (exportingImage) return
        val copy = action == "copyMedia"
        val transfer = copy || action == "shareMedia"
        val model = SheetBus.model
        val media = model.motionMedia
        val guide = model.guideAnimation.takeUnless { model.layoutMode }
        val sampled = model.animatedImage.takeUnless { model.layoutMode }
        if (media == null && guide == null && sampled == null) return
        val convert = Config.get(ctx, Config.FORMAT_CONVERSION.key)
        if (transfer && media != null && !convert) {
            if (copy) {
                copyMediaUri(ctx, Uri.parse(media.uri), media.mime, if (media.video) "视频" else "动图")
            } else {
                MediaCaptureHook.share(ctx, media)
                cancelTask(cl)
            }
            return
        }
        exportingImage = true
        imageWorker.execute {
            val output = AnimatedImageExport.exportMotion(ctx, media, guide, sampled, share = transfer, convert = convert)
            main.post {
                exportingImage = false
                if (transfer && output != null) {
                    if (SheetBus.model !== model || model.closing || model.motionMedia !== media ||
                        model.guideAnimation !== guide || model.animatedImage !== sampled) {
                        ShareCache.discard(ctx, output.uri)
                    } else if (copy) {
                        if (!copyMediaUri(ctx, output.uri, output.mime, "动图")) ShareCache.discard(ctx, output.uri)
                    } else shareImageUri(ctx, output.uri, output.mime)
                } else {
                    val message = when {
                        output == null && convert -> "GIF 转换失败"
                        copy -> "复制失败"
                        transfer -> "分享失败"
                        output == null -> "保存失败"
                        output.mime.equals("application/json", ignoreCase = true) -> "已保存原始 JSON 至 Download/Taplus"
                        output.mime == "application/octet-stream" && media?.wxgf == true -> "已保存原始 WXGF 至 Download/Taplus"
                        output.mime.startsWith("video/") -> "已保存至 Movies/Taplus"
                        else -> "已保存至 Pictures/Taplus"
                    }
                    android.widget.Toast.makeText(ctx, message, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun exportImage(cl: ClassLoader, ctx: android.content.Context, share: Boolean) {
        if (SheetBus.model.livePhotoMedia != null) {
            exportLivePhoto(cl, ctx, if (share) "shareLivePhoto" else "saveLivePhoto")
            return
        }
        if (exportingImage) return
        val active = SheetBus.model
        val original = active.imagePageMedia
        if (original != null) {
            if (share) {
                // A preview-only capture already contains the rendered PNG, not the XML source.
                val file = if (original.vectorPreviewOnly) original.copy(mime = "image/png") else original
                MediaCaptureHook.share(ctx, file)
            } else {
                if (original.vectorPreviewOnly) {
                    android.widget.Toast.makeText(ctx, "未找到矢量原文件", android.widget.Toast.LENGTH_SHORT).show()
                    return
                }
                exportingImage = true
                imageWorker.execute {
                    val output = AnimatedImageExport.saveOriginal(ctx, original)
                    main.post {
                        exportingImage = false
                        android.widget.Toast.makeText(ctx, if (output != null) "已保存原图" else "保存失败",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }
        val bitmap = active.bitmap?.asAndroidBitmap()?.takeUnless { it.isRecycled } ?: return
        if (share) shareImage(ctx, bitmap) else {
            if (hostBitmap(cl) !== bitmap) return
            invoke(cl.cls(SAVE), "saveNormalImage",
                arrayOf(android.content.Context::class.java, Integer.TYPE, Integer.TYPE), ctx, bitmap.width, bitmap.height)
        }
        cancelTask(cl)
    }

    /** Give the clipboard its own read-granted file, independent of the current capture. */
    private fun copyImage(ctx: android.content.Context) {
        val window = lastMainFloat ?: return
        val model = SheetBus.model
        val layout = model.layoutMode
        val selected = model.layoutSelected
        val original = model.imagePageMedia
        val source = original?.let { media ->
            when {
                media.vectorPreviewUri != null -> Uri.parse(media.vectorPreviewUri) to "image/png"
                media.vectorPreviewOnly -> Uri.parse(media.uri) to "image/png"
                !media.vector && media.mime.startsWith("image/") -> Uri.parse(media.uri) to media.mime
                else -> null // A Lottie file isn't an image. Use the static screenshot.
            }
        }
        val bitmap = if (source == null) model.bitmap?.asAndroidBitmap()?.takeUnless { it.isRecycled } else null
        if (source == null && bitmap == null) {
            android.widget.Toast.makeText(ctx, "没有可复制的图片", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        imageWorker.execute {
            val mime = source?.second ?: "image/png"
            val uri = runCatching {
                if (source != null) {
                    val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                        ?: requireNotNull(original?.name?.substringAfterLast('.', "")?.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,12}")) })
                    ShareCache.stageCapture(ctx, ext, "Taplus.$ext") { out ->
                        requireNotNull(ctx.contentResolver.openInputStream(source.first)).use { check(it.copyTo(out) > 0) }
                    }
                } else ShareCache.stage(ctx, "png") { out ->
                    check(requireNotNull(bitmap).compress(Bitmap.CompressFormat.PNG, 100, out))
                }
            }.onFailure { FLog.w("Popup", "copyImage: ${it.javaClass.simpleName}") }.getOrNull()
            main.post {
                if (lastMainFloat !== window || SheetBus.model !== model || model.closing ||
                    model.layoutMode != layout || (layout && model.layoutSelected != selected) ||
                    model.imagePageMedia !== original || (bitmap != null && model.bitmap?.asAndroidBitmap() !== bitmap)) {
                    uri?.let { ShareCache.discard(ctx, it) }
                    return@post
                }
                if (uri == null) {
                    android.widget.Toast.makeText(ctx, "复制失败", android.widget.Toast.LENGTH_SHORT).show()
                } else if (!copyMediaUri(ctx, uri, mime, "图片")) ShareCache.discard(ctx, uri)
            }
        }
    }

    private fun copyMediaUri(ctx: android.content.Context, uri: Uri, mime: String, label: String): Boolean = runCatching {
        val clip = android.content.ClipData(
            android.content.ClipDescription(label, arrayOf(mime)), android.content.ClipData.Item(ShareCache.external(ctx, uri)),
        )
        requireNotNull(ctx.getSystemService(android.content.ClipboardManager::class.java)).setPrimaryClip(clip)
        android.widget.Toast.makeText(ctx, "已复制$label", android.widget.Toast.LENGTH_SHORT).show()
        true
    }.getOrElse {
        FLog.w("Popup", "copyMedia clipboard: ${it.javaClass.simpleName}")
        android.widget.Toast.makeText(ctx, "复制失败", android.widget.Toast.LENGTH_SHORT).show()
        false
    }

    private fun shareImage(ctx: android.content.Context, bmp: Bitmap) {
        val uri = runCatching {
            ShareCache.stage(ctx, "png") { out -> check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) }
        }.onFailure { FLog.w("Popup", "shareImage: ${it.message}") }.getOrNull() ?: return
        shareImageUri(ctx, uri, "image/png")
    }

    private fun shareImageUri(ctx: android.content.Context, uri: Uri, mime: String) {
        runCatching {
            val shared = ShareCache.external(ctx, uri)
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = mime
                putExtra(android.content.Intent.EXTRA_STREAM, shared)
                clipData = android.content.ClipData.newRawUri(null, shared)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val title = when {
                mime.startsWith("video/") -> "分享视频"
                mime.startsWith("image/") -> "分享图片"
                else -> "分享文件"
            }
            ctx.startActivity(
                android.content.Intent.createChooser(intent, title)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            ShareCache.discard(ctx, uri)
            FLog.w("Popup", "shareImage: ${it.message}")
        }
    }

    private fun invoke(cls: Class<*>?, name: String, types: Array<Class<*>>, vararg args: Any?) {
        if (cls == null) return
        val m = cls.methodsAny(name).firstOrNull { it.parameterTypes.contentEquals(types) }
            ?: cls.methodsAny(name).firstOrNull() ?: return
        runCatching { m.invoke(null, *args) }
            .onFailure { FLog.w("Popup", "$name: ${it.message}") }
    }

    private val pendingTranslations = java.util.concurrent.ConcurrentHashMap.newKeySet<Any>()

    /** 宿主 Observer：模块不带 rxjava，用动态代理实现接口，拿到 url 就开浏览器。 */
    private fun stringObserver(cl: ClassLoader, ctx: android.content.Context, kind: String): Any? {
        val iface = runCatching { Class.forName("io.reactivex.Observer", false, cl) }.getOrNull() ?: return null
        return java.lang.reflect.Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { self, method, args ->
            when (method.name) {
                "hashCode" -> return@newProxyInstance System.identityHashCode(self)
                "equals" -> return@newProxyInstance self === args?.firstOrNull()
                "onNext" -> {
                    val url = args?.getOrNull(0) as? String
                    if (!url.isNullOrEmpty()) {
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent(android.content.Intent.ACTION_VIEW)
                                    .setData(android.net.Uri.parse(url))
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                            FLog.w("Popup", "$kind open $url")
                        }.onFailure { FLog.w("Popup", "$kind open: ${it.message}") }
                    }
                }
                "onError", "onComplete" -> {
                    pendingTranslations.remove(self)
                    if (method.name == "onError") FLog.w("Popup", "$kind error")
                }
            }
            null
        }
    }
}
