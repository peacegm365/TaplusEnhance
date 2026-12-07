package com.taplus.enhance.hooks

import com.taplus.enhance.xposed.HostWorkers
import com.taplus.enhance.copydirect.joinWrappedWebUrls
import com.taplus.enhance.copydirect.keepUrlWords
import com.taplus.enhance.text.TextSegmenter
import com.taplus.enhance.copydirect.CopyDirectEngine
import android.content.ContentValues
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
import android.provider.MediaStore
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
import com.taplus.enhance.xposed.Runtime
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
                    framePinch = null
                    hostGesture = false
                    touchStartedOnSheet = false
                    val card = window.fieldDeep("mRecognitionCard")?.get(window)
                    if (action == MotionEvent.ACTION_CANCEL || active.bounds == active.picked ||
                        card == null ||
                        !OcrFallbackHook.applyFrame(cl, window, card, active.picked, active.bounds)) {
                        drawFrame(active.view, active.picked)
                    } else {
                        recognizedBitmap = null
                        clearAnimatedImage()
                        SheetBus.model.bitmap = PopupWindow.toImageBitmap(hostBitmap(cl))
                        recognizeInitialImage(cl)
                    }
                }
            }
            return true
        }
        if (action != MotionEvent.ACTION_POINTER_DOWN || event.pointerCount != 2) return false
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

    internal fun applyInitialText(cl: ClassLoader, window: Any, bounds: Rect, text: String) {
        if (sheetFor !== window || SheetBus.model.closing || initialFrame?.first !== window) return
        if (!updateInitialFrame(cl, window, bounds)) return
        imageOcrText = window to text
        SheetBus.model.text = text
        endLoading(window, emptyList())
    }

    internal fun applyInitialPicture(cl: ClassLoader, window: Any, bounds: Rect) {
        if (sheetFor !== window || SheetBus.model.closing || initialFrame?.first !== window) return
        if (!updateInitialFrame(cl, window, bounds)) return
        SheetBus.model.imageMode = true
        recognizeInitialImage(cl)
    }

    private fun updateInitialFrame(cl: ClassLoader, window: Any, bounds: Rect): Boolean {
        val initial = initialFrame?.second ?: return false
        val card = window.fieldDeep("mRecognitionCard")?.get(window) ?: return false
        return OcrFallbackHook.applyFrame(cl, window, card, initial, bounds)
    }

    private var recognizedBitmap: Bitmap? = null
    private fun recognizeInitialImage(cl: ClassLoader, retry: Boolean = false) {
        val window = sheetFor ?: return
        if (usesNativeText(window)) return
        val model = SheetBus.model
        val input = model.bitmap?.asAndroidBitmap()?.takeUnless { it.isRecycled } ?: return
        if (!retry && recognizedBitmap === input) return
        val ctx = Runtime.ctx() ?: return
        recognizedBitmap = input
        val request = ++imageRequest
        beginLoading()
        imageWorker.execute {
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
        if (raw.isBlank()) return keepUrlWords(null, hostWords)
        // OCR breaks a link with spaces inside one line; rejoin it before splitting so the
        // link stays a single chip and copies back as one URL.
        val text = runCatching { joinWrappedWebUrls(raw) }.getOrDefault(raw)
        val pieces = runCatching { TextSegmenter.segment(text) }.getOrNull().orEmpty()
        return if (pieces.isEmpty()) keepUrlWords(text, hostWords) else keepUrlWords(null, pieces.map { it.text })
    }

    /** 识别结束：只有当前会话的加载会被结束。 */
    private fun endLoading(window: Any?, words: List<String>) {
        main.post {
            if (window == null || sheetFor !== window) return@post
            loadingToken++
            val model = SheetBus.model
            val raw = imageOcrText?.takeIf { it.first === window }?.second ?: model.text
            val displayWords = segment(raw ?: model.text.orEmpty(), words)
            if (model.words != displayWords) model.setWords(displayWords)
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
        removeSheet()
        imageSource = null
        SheetBus.onUiAction = {}
    }

    fun install(api: XposedInterface, cl: ClassLoader) {
        val mainFloat = cl.cls(MAIN_FLOAT) ?: run {
            FLog.w("Init", "MainFloat missing"); return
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

        // 宿主同时创建气泡和大卡片窗口；在大卡片窗口挂载后预组合，
        // 不改变小气泡入口，预加载视图保持透明且不参与触摸判断。
        mainFloat.methodsAny("createFloatView").forEach { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                main.post {
                    val root = self?.fieldDeep("mMainView")?.get(self) as? ViewGroup
                    if (!Runtime.retired && self != null && root != null && root.isAttachedToWindow) {
                        if (popup == null) {
                            val candidate = PopupWindow()
                            if (candidate.prepare(root)) popup = candidate
                        }
                        watchNativeExpansion(cl, self, root)
                    }
                }
                result
            }
        }

        // OTHER 属于图片抓取流程，宿主到打开文字页时才对图片做 OCR。
        // 此时两张气泡不是两份识别结果：让第一颗沿用原生入场，只初始化成图片入口。
        val splash = cl.cls(SPLASH_FLOAT)
        val initCard = splash?.methodAny("initRecognitionCard")
        if (initCard != null) splash.methodAny("initRecognitionCards")?.let { initCards ->
            api.hook(initCards).intercept { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                if (self != null) runCatching {
                    val secondField = self.fieldDeep("mRecognitionCard2") ?: return@runCatching
                    val second = secondField.get(self) as? View ?: return@runCatching
                    val first = self.fieldDeep("mRecognitionCard")?.get(self) as? View ?: return@runCatching
                    val setType = first.javaClass.getMethod("setType", Int::class.javaPrimitiveType)
                    setType.invoke(first, 1)
                    initCard.invoke(self, first)
                    second.visibility = View.GONE
                    secondField.set(self, null)
                    FLog.w("Popup", "image capture: showing native image bubble only")
                }.onFailure { FLog.w("Popup", "image bubble: ${it.message}") }
                result
            }
        }

        val service = cl.cls(SVC)
        val pickField = service?.field("mCatcherResult")
        val imageWindowField = service?.field("mMainFloatView")
        service?.methodAny("startPickImageTask")?.let { method ->
            api.hook(method).intercept { chain ->
                val bundle = runCatching {
                    val pick = pickField?.get(null) ?: return@runCatching null
                    val params = pick.javaClass.getMethod("getParams", String::class.java)
                        .invoke(pick, "image_pick") as? Map<*, *>
                    params?.get("image_pick_mode") as? android.os.Bundle
                }.getOrNull()
                val uri = bundle?.getString("imgUrl")?.let(AnimatedImageExport::source)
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
                val result = chain.proceed()
                val self = chain.getThisObject()
                FLog.w("Popup", "showMainFloat isText=$isText")
                if (Looper.myLooper() === main.looper) present(cl, self, isText)
                else main.post { present(cl, self, isText) }
                result
            }
        } else FLog.w("Init", "showMainFloat missing")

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
                if (event == null || window == null || window !== sheetFor || p == null || !p.isVisible()) {
                    return@intercept chain.proceed()
                }
                if (SheetBus.model.closing) return@intercept true
                if (pinchFrame(cl, window, event)) return@intercept true
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN) {
                    touchStartedOnSheet = p.contains(event.rawX, event.rawY)
                    // A drag that starts on the host crop frame stays with the screenshot view.
                    hostGesture = !touchStartedOnSheet && inSelectionFrame(event.rawX, event.rawY)
                }
                if (hostGesture) {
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
                    if (window != null && !usesNativeText(window) && recognizedBitmap == null && !raw.isNullOrBlank()) {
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
                    beginLoading()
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
                main.postDelayed({
                    val bmp = hostBitmap(cl)
                    if (bmp != null) {
                        val source = imageSource
                        val window = sheetFor
                        if (window != null && source?.window === window &&
                            (window.fieldDeep("mPickedRect")?.get(window) != source.rect ||
                                (source.bitmap != null && source.bitmap !== bmp))) clearAnimatedImage()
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
                if (imageSource?.window === window) imageSource = null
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
                if (!closeNow && Looper.myLooper() === main.looper && window != null && p != null &&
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
            private fun remove() {
                if (tree.isAlive) tree.removeOnPreDrawListener(this)
                root.removeOnAttachStateChangeListener(this)
            }

            override fun onPreDraw(): Boolean {
                if (Runtime.retired || (sheetFor === window && popup?.isVisible() == true)) {
                    remove()
                } else if (root.isShown && service.getBoolean(null)) {
                    remove()
                    runCatching { present(cl, window, textMode.invoke(card) == true) }
                        .onFailure { L.w("Popup", "native expansion fallback failed: $it") }
                }
                return true
            }

            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = remove()
        }
        tree.addOnPreDrawListener(listener)
        root.addOnAttachStateChangeListener(listener)
    }

    private fun present(cl: ClassLoader, self: Any?, isText: Boolean) {
        val visiblePopup = popup
        if (self != null && sheetFor === self && visiblePopup != null && visiblePopup.isVisible()) {
            // 复用同一个 MainFloatView：宿主的 initImageCard 只在 sBitmap==null 时才 setBitmap，
            // 上次双指缩放写回的位图会一直残留。这里按当前截图+选框重建位图（宿主拖框也是这么做的），
            // 否则不拖框就永远显示上一次抓取的图。
            val fresh = refreshedHostBitmap(cl, self)
            val shown = SheetBus.model.bitmap?.asAndroidBitmap()
            if (fresh != null && !fresh.isRecycled && fresh !== shown) {
                SheetBus.model.bitmap = PopupWindow.toImageBitmap(fresh)
                SheetBus.model.imageLoading = false
                clearAnimatedImage()
                imageSource = null
                recognizedBitmap = null
                nativeTextFrame = null; imageOcrText = null; imageRequest++
                if (!isText || SheetBus.model.text.isNullOrBlank()) main.post { recognizeInitialImage(cl) }
                FLog.w("Popup", "reused window bitmap regenerated ${fresh.width}x${fresh.height}")
            }
            return
        }
        if (Runtime.retired) return
        val ctx = Runtime.ctx() ?: run { FLog.w("Popup", "no ctx"); return }
        val root = self?.fieldDeep("mMainView")?.get(self) as? ViewGroup ?: return
        // A preloaded sheet belongs to its original window, never to the next native pick.
        popup?.takeUnless { it.hasParent(root) }?.let { removeSheet() }
        lastMainFloat = self
        sheetFor = self

        val model = SheetBus.model
        val nativeBounds = if (!isText) runCatching {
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
        model.imageMode = !isText
        model.canRetry = false
        val source = imageSource?.takeIf { it.window === self }
        val originalUri = source?.uri
        if (source != null && (originalUri != null || source.sampleId != null)) {
            imageWorker.execute {
                val animation = originalUri?.let { AnimatedImageExport.preview(ctx, it) }
                    ?: source.sampleId?.let(ViewGifCapture::await)?.let { AnimatedImageExport.preview(ctx, it) }
                val media = originalUri?.let { MediaCaptureHook.fromHostSource(ctx, it) }
                main.post {
                    if (sheetFor !== self || SheetBus.model !== model || model.closing ||
                        imageSource !== source || self.fieldDeep("mPickedRect")?.get(self) != source.rect ||
                        (source.bitmap != null && source.bitmap !== hostBitmap(cl))) {
                        animation?.file?.delete()
                        return@post
                    }
                    if (media != null && model.media == null) model.media = media
                    if (animation != null) model.animatedImage = animation
                }
            }
        }

        if (isText) {
            val svc = cl.cls(SVC)
            val text = runCatching {
                val clipboardMode = svc?.field("sIsClipboardViewShowing")?.getBoolean(null) == true
                svc?.field(if (clipboardMode) "sClipboardContent" else "sContent")?.get(null) as? String
            }.getOrNull().orEmpty()
            model.text = text
            if (text.isNotBlank()) nativeTextFrame = initialFrame
            if (text.isNotBlank()) model.setWords(segment(text, emptyList()))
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
            model.loading = true
            beginLoading()
            model.setWords(emptyList())
            model.recommends.clear()
            FLog.w("Popup", "image ${bmp?.width}x${bmp?.height}")
        }

        SheetBus.onUiAction = { action -> handle(cl, ctx, action) }
        val p = popup ?: PopupWindow().also { popup = it }
        if (p.show(root)) {
            hideHostCard(self)
            // RectFactory is shared, but it is the screenshot view's own shape that is drawn.
            // Check once after the host's posted clear/initialization, not during a drag.
            root.doOnPreDraw {
                if (sheetFor === self && !model.closing) runCatching {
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
            main.postDelayed({ if (lastMainFloat === self) {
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
        recognizedBitmap = null
        imageOcrText = null
        framePinch = null
        hostGesture = false
        touchStartedOnSheet = false
        initialFrame = null
        nativeTextFrame = null
        imageRequest++
        loadingToken++
        SheetBus.model = com.taplus.enhance.popup.SheetModel()
    }

    // --------------------------------------------------------------- actions

    private fun handle(cl: ClassLoader, ctx: android.content.Context, action: String) {
        if (!action.startsWith("dragTo:")) FLog.w("Popup", "action=$action")
        val model = SheetBus.model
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

            action == "copy" -> invoke(
                cl.cls(UTILS), "copyToClipboard",
                arrayOf(android.content.Context::class.java, String::class.java),
                ctx, model.selectedText().ifEmpty { model.text.orEmpty() },
            )

            action == "search" -> searchInBrowser(ctx, model.selectedText().ifEmpty { model.text.orEmpty() })

            action == "translate" -> translate(cl, ctx, model.selectedText().ifEmpty { model.text.orEmpty() })

            action == "selectAll" -> model.toggleAll()

            action == "share" -> {
                shareText(ctx, model.selectedText().ifEmpty { model.text.orEmpty() })
                cancelTask(cl)
            }

            action == "shareImage" || action == "save" -> exportImage(cl, ctx, share = action == "shareImage")

            action == "retry" -> {
                model.loading = true
                // 重试前先重置本地 OCR 引擎（卡死的 binder 单例），否则重试还是会卡住
                OcrFallbackHook.resetLocalOcr(cl)
                recognizeInitialImage(cl, retry = true)
            }


            action == "scan" -> scan(cl, ctx, ImageScanAction.QR)
            action == "object" -> scan(cl, ctx, ImageScanAction.OBJECT)

            action == "tabImage" -> switchHostTab(cl, false)
            action == "tabText" -> switchHostTab(cl, true)
            action == "tabMedia" -> Unit // our own page; no host tab
            action == "shareMedia" -> {
                val media = model.media ?: return
                MediaCaptureHook.share(ctx, media)
                cancelTask(cl)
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
        runCatching {
            val card = cl.cls("com.miui.contentextension.text.cardview.TaplusRecognitionExpandedCard")
            val window = lastMainFloat ?: return
            val f = window.fieldDeep("mRecognitionCard")?.get(window) ?: return
            if (!text) OcrFallbackHook.applyImageFrame(cl, window, f)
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

    private fun hostBitmap(cl: ClassLoader): Bitmap? {
        val svc = cl.cls(SVC) ?: return null
        for (name in arrayOf("getBitmap", "getBackupBitmap")) {
            val b = runCatching { svc.methodsAny(name).firstOrNull()?.invoke(null) as? Bitmap }
                .getOrNull()
            if (b != null && !b.isRecycled && b.width > 0) return b
        }
        return null
    }

    /**
     * 从当前截图+选框重建位图并写回宿主缓存，等价于宿主拖框时的 setBitmap(partialBitmap)。
     * 用于复用同一窗口的新抓取：宿主 initImageCard 只在 sBitmap==null 时才重建，导致旧图残留。
     */
    private fun refreshedHostBitmap(cl: ClassLoader, window: Any): Bitmap? {
        val shot = window.fieldDeep("mScreenShot")?.get(window) as? Bitmap ?: return hostBitmap(cl)
        if (shot.isRecycled) return hostBitmap(cl)
        val fresh = runCatching {
            val factory = window.fieldDeep("mShapeFactory")?.get(window) ?: return@runCatching null
            factory.javaClass.method("getPartialBitmap", Bitmap::class.java)
                ?.invoke(factory, shot) as? Bitmap
        }.getOrNull()
        if (fresh != null && !fresh.isRecycled && fresh.width > 0) {
            runCatching { cl.cls(SVC)?.method("setBitmap", Bitmap::class.java)?.invoke(null, fresh) }
            return fresh
        }
        return hostBitmap(cl)
    }

    private fun searchInBrowser(ctx: android.content.Context, text: String) {
        runCatching {
            val intent = CopyDirectEngine.browserSearchIntent(ctx, text) ?: return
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

    private fun exportImage(cl: ClassLoader, ctx: android.content.Context, share: Boolean) {
        if (exportingImage) return
        val window = lastMainFloat ?: return
        fun fallback() {
            if (share) shareImage(cl, ctx) else {
                val bmp = hostBitmap(cl) ?: return
                invoke(cl.cls(SAVE), "saveNormalImage",
                    arrayOf(android.content.Context::class.java, Integer.TYPE, Integer.TYPE), ctx, bmp.width, bmp.height)
            }
        }
        fun close() { cancelTask(cl) }
        val source = imageSource
        val uri = source?.uri
        val animation = SheetBus.model.animatedImage
        val bitmap = hostBitmap(cl)
        val rect = window.fieldDeep("mPickedRect")?.get(window) as? Rect
        if (source == null || (uri == null && animation == null) || source.window !== window || source.rect != rect ||
            (source.bitmap != null && source.bitmap !== bitmap)) {
            fallback()
            close()
            return
        }
        val model = SheetBus.model
        exportingImage = true
        imageWorker.execute {
            val output = if (animation != null) AnimatedImageExport.export(ctx, animation)
                else uri?.let { AnimatedImageExport.export(ctx, it) }
            main.post {
                exportingImage = false
                if (lastMainFloat !== window || SheetBus.model !== model || model.closing ||
                    (window.fieldDeep("mPickedRect")?.get(window) as? Rect) != source.rect || hostBitmap(cl) !== bitmap) {
                    output?.let { runCatching { ctx.contentResolver.delete(it.uri, null, null) } }
                    return@post
                }
                if (output == null && animation != null) {
                    android.widget.Toast.makeText(ctx, "动图导出失败", android.widget.Toast.LENGTH_SHORT).show()
                    return@post
                }
                if (output == null) fallback()
                else if (share) shareImageUri(ctx, output.uri, output.mime)
                else android.widget.Toast.makeText(ctx, when {
                    output.mime.startsWith("video/") -> "已保存原始视频"
                    animation?.sampled == true -> "已保存 GIF"
                    output.animated -> "已保存原始动图"
                    else -> "已保存原图"
                }, android.widget.Toast.LENGTH_SHORT).show()
                close()
            }
        }
    }

    /** 图片分享：把宿主当前位图写进 MediaStore， uri 交给系统分享面板。 */
    private fun shareImage(cl: ClassLoader, ctx: android.content.Context) {
        val bmp = hostBitmap(cl) ?: return
        val name = "taplus_share_${System.currentTimeMillis()}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Taplus")
        }
        val uri = runCatching {
            ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.also { u ->
                ctx.contentResolver.openOutputStream(u)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
        }.getOrNull() ?: run { FLog.w("Popup", "shareImage: MediaStore insert failed"); return }
        shareImageUri(ctx, uri, "image/png")
    }

    private fun shareImageUri(ctx: android.content.Context, uri: Uri, mime: String) {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            ctx.startActivity(
                android.content.Intent.createChooser(intent, if (mime.startsWith("video/")) "分享视频" else "分享图片")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { FLog.w("Popup", "shareImage: ${it.message}") }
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
