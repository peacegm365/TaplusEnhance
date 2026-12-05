package com.taplus.enhance.hooks

import com.taplus.enhance.copydirect.joinWrappedWebUrls
import com.taplus.enhance.text.TextSegmenter
import com.taplus.enhance.copydirect.CopyDirectEngine
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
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

    private val main = Handler(Looper.getMainLooper())
    private var popup: PopupWindow? = null
    private data class ImageSource(val window: Any, val uri: Uri, val bitmap: Bitmap?, val rect: Rect?)
    private var imageSource: ImageSource? = null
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

    /**
     * Segments with our own splitter, which keeps a link or a code run in one chip.
     * The host's answer is kept only where it covers the same text, so a lossy host
     * split never drops characters from what the sheet later copies back.
     */
    private fun segment(source: String?, hostWords: List<String>): List<String> {
        val raw = source.orEmpty()
        if (raw.isEmpty()) return hostWords
        // OCR breaks a link with spaces inside one line; rejoin it before splitting so the
        // link stays a single chip and copies back as one URL.
        val text = runCatching { joinWrappedWebUrls(raw) }.getOrDefault(raw)
        val pieces = runCatching { TextSegmenter.segment(text) }.getOrNull().orEmpty()
        if (pieces.isEmpty()) return hostWords
        return pieces.map { it.text }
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

    fun install(api: XposedInterface, cl: ClassLoader) {
        val mainFloat = cl.cls(MAIN_FLOAT) ?: run {
            FLog.w("Init", "MainFloat missing"); return
        }

        // 宿主同时创建气泡和大卡片窗口；在大卡片窗口挂载后预组合，
        // 不改变小气泡入口，预加载视图保持透明且不参与触摸判断。
        mainFloat.methodsAny("createFloatView").forEach { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val self = chain.getThisObject()
                main.post {
                    val root = self?.fieldDeep("mMainView")?.get(self) as? ViewGroup
                    if (root != null && popup == null) {
                        val candidate = PopupWindow()
                        if (candidate.prepare(root)) popup = candidate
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
                val raw = runCatching {
                    val pick = pickField?.get(null) ?: return@runCatching null
                    val params = pick.javaClass.getMethod("getParams", String::class.java)
                        .invoke(pick, "image_pick") as? Map<*, *>
                    val bundle = params?.get("image_pick_mode") as? android.os.Bundle ?: return@runCatching null
                    bundle.getString("imgUrl").also { url ->
                        if (url.isNullOrBlank()) L.i("AnimatedImage", "capture supplied no original image URI; using bitmap")
                    }
                }.getOrNull()
                val result = chain.proceed()
                imageSource = runCatching {
                    val uri = raw?.let(AnimatedImageExport::source) ?: return@runCatching null
                    val window = imageWindowField?.get(chain.getThisObject()) ?: return@runCatching null
                    val rect = (window.fieldDeep("mPickedRect")?.get(window) as? Rect)?.let { Rect(it) }
                    ImageSource(window, uri, hostBitmap(cl), rect)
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
                main.post { present(cl, self, isText) }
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
                if (event == null || p == null || !p.isVisible()) chain.proceed()
                else if (p.isCollapsed() || p.contains(event.rawX, event.rawY)) false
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
            imageRecognition.methodAny("doImageRecognize")?.let { method ->
                api.hook(method).intercept { chain ->
                    imageOcrText = null
                    chain.proceed()
                }
            }
            imageRecognition.methodAny("processOcrResult")?.let { method ->
                api.hook(method).intercept { chain ->
                    val window = sheetFor
                    val raw = chain.getArg(1) as? String
                    if (window != null && !raw.isNullOrBlank()) imageOcrText = window to raw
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
                        SheetBus.model.bitmap = PopupWindow.toImageBitmap(bmp)
                        SheetBus.model.imageLoading = false
                        FLog.w("Popup", "image refresh ${bmp.width}x${bmp.height}")
                    }
                }, 120L)
                result
            }
        }

        // 宿主收尾（点卡片外、返回键等都会走 hideMainFloatView）→ 我们的卡片同步播下滑动画
        mainFloat.methodsAny("hideMainFloatView").forEach { m ->
            api.hook(m).intercept { chain ->
                if (popup != null) SheetBus.model.closing = true
                chain.proceed()
            }
        }

        // 5) 宿主收尾 → 关掉我们的 sheet
        mainFloat.methodsAny("onDestroy").forEach { m ->
            api.hook(m).intercept { chain ->
                if (imageSource?.window === chain.getThisObject()) imageSource = null
                main.post { dismiss() }
                chain.proceed()
            }
        }
        cl.cls(SVC)?.methodsAny("cancelTask")?.forEach { m ->
            api.hook(m).intercept { chain ->
                main.post { dismiss() }
                chain.proceed()
            }
        }

        FLog.w("Init", "popup hooks installed")
        L.i("Popup", "popup hooks installed")
    }

    // --------------------------------------------------------------- present

    private fun present(cl: ClassLoader, self: Any?, isText: Boolean) {
        val ctx = Runtime.ctx() ?: run { FLog.w("Popup", "no ctx"); return }
        lastMainFloat = self
        sheetFor = self
        val root = self?.fieldDeep("mMainView")?.get(self) as? ViewGroup ?: return

        val model = SheetBus.model
        // OCR can move the initial frame before showMainFloat; only later edits invalidate the source.
        imageSource?.takeIf { it.window === self }?.let { source ->
            val initialRect = (self.fieldDeep("mPickedRect")?.get(self) as? Rect)?.let { Rect(it) }
            imageSource = source.copy(rect = initialRect)
        }
        model.imageMode = !isText
        model.canRetry = false
        val originalUri = imageSource?.takeIf { it.window === self }?.uri
        if (originalUri != null) {
            Thread {
                val media = MediaCaptureHook.fromHostSource(ctx, originalUri)
                if (media != null) main.post {
                    if (sheetFor === self && SheetBus.model === model && !model.closing && model.media == null) {
                        model.media = media
                    }
                }
            }.start()
        }

        if (isText) {
            val svc = cl.cls(SVC)
            val text = runCatching {
                val clipboardMode = svc?.field("sIsClipboardViewShowing")?.getBoolean(null) == true
                svc?.field(if (clipboardMode) "sClipboardContent" else "sContent")?.get(null) as? String
            }.getOrNull().orEmpty()
            model.text = text
            val cache = cl.cls("com.miui.contentextension.data.recognition.TextRecommendationUtils")
            val cachedText = runCatching { cache?.field("sLastSegmentPassage")?.get(null) as? String }.getOrNull()
            val cachedWords = if (model.words.isEmpty() && cachedText == text && text.isNotEmpty()) runCatching {
                (cache?.field("sSegmentResult")?.get(null) as? List<*>)?.mapNotNull { bean ->
                    bean?.javaClass?.getMethod("getWord")?.invoke(bean) as? String
                }
            }.getOrNull() else null
            if (model.words.isEmpty()) model.setWords(segment(text, cachedWords.orEmpty()))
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
            main.postDelayed({ if (lastMainFloat === self) {
                val bmp = hostBitmap(cl)
                SheetBus.model.bitmap = PopupWindow.toImageBitmap(bmp)
                SheetBus.model.imageLoading = false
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

    private fun dismiss() {
        // 卡片正在退场时等 View 层动画播完再移除视图，避免突然消失
        val p = popup ?: return
        p.slideOutThen { if (popup === p) removeSheet() }
    }

    private fun removeSheet() {
        popup?.hide()
        popup = null
        lastMainFloat = null
        sheetFor = null
        imageOcrText = null
        loadingToken++
        SheetBus.model = com.taplus.enhance.popup.SheetModel()
    }

    // --------------------------------------------------------------- actions

    private fun handle(cl: ClassLoader, ctx: android.content.Context, action: String) {
        if (!action.startsWith("dragTo:")) FLog.w("Popup", "action=$action")
        val model = SheetBus.model
        when {
            action == "close" -> {
                // 先播卡片下滑动画，再由宿主淡出并 cancelTask
                model.closing = true
                runCatching {
                    sheetFor?.javaClass?.getMethod("hideMainFloatView")?.invoke(sheetFor)
                }.onFailure {
                    FLog.w("Popup", "close hideMainFloatView: ${it.message}")
                    cancelTask(cl)
                }
                dismiss()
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
                dismiss()
            }

            action == "shareImage" || action == "save" -> exportImage(cl, ctx, share = action == "shareImage")

            action == "retry" -> {
                model.loading = true
                // 重试前先重置本地 OCR 引擎（卡死的 binder 单例），否则重试还是会卡住
                OcrFallbackHook.resetLocalOcr(cl)
                beginLoading()
                runCatching {
                    cl.cls(IMGREC)?.methodsAny("doImageRecognize")?.firstOrNull()
                        ?.invoke(null, hostBitmap(cl))
                }.onFailure { FLog.w("Popup", "retry: ${it.message}") }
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
                dismiss()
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
            dismiss()
            return
        }
        runCatching {
            val obs = stringObserver(cl, ctx, "translate")
            cl.cls(THIRD)?.methodsAny("doTextTranslate")?.firstOrNull()?.invoke(null, words, obs)
        }.onFailure { FLog.w("Popup", "translate: ${it.message}") }
    }

    private fun scan(cl: ClassLoader, ctx: android.content.Context, code: Int) {
        if (ImageScanAction.launch(ctx, code) { hostBitmap(cl) }) {
            cancelTask(cl)
            dismiss()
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
        dismiss()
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

    /** 触点是否落在宿主选框上（含四周把手余量）：是就不算「点外面」，交给宿主拖框处理 */
    private fun inSelectionFrame(rawX: Float, rawY: Float): Boolean {
        val rect = runCatching {
            val factory = Class.forName("com.miui.contentextension.screenshot.partial.RectFactory")
            val instance = factory.getMethod("getInstance").invoke(null)
            instance.javaClass.getMethod("getTrimmingFrame").invoke(instance) as? android.graphics.Rect
        }.getOrNull() ?: return false
        if (rect == null || rect.isEmpty) return false
        val density = Runtime.ctx()?.resources?.displayMetrics?.density ?: 3f
        val handle = 36f * density
        return rawX >= rect.left - handle && rawX <= rect.right + handle &&
            rawY >= rect.top - handle && rawY <= rect.bottom + handle
    }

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
        fun close() { cancelTask(cl); dismiss() }
        val source = imageSource
        val bitmap = hostBitmap(cl)
        val rect = window.fieldDeep("mPickedRect")?.get(window) as? Rect
        if (source == null || source.window !== window || source.rect != rect ||
            (source.bitmap != null && source.bitmap !== bitmap)) {
            fallback()
            close()
            return
        }
        exportingImage = true
        val model = SheetBus.model
        Thread {
            val output = AnimatedImageExport.export(ctx, source.uri)
            main.post {
                exportingImage = false
                if (lastMainFloat !== window || SheetBus.model !== model || model.closing ||
                    (window.fieldDeep("mPickedRect")?.get(window) as? Rect) != source.rect || hostBitmap(cl) !== bitmap) {
                    output?.let { runCatching { ctx.contentResolver.delete(it.uri, null, null) } }
                    return@post
                }
                if (output == null) fallback()
                else if (share) shareImageUri(ctx, output.uri, output.mime)
                else android.widget.Toast.makeText(ctx, when {
                    output.mime.startsWith("video/") -> "已保存原始视频"
                    output.animated -> "已保存原始动图"
                    else -> "已保存原图"
                }, android.widget.Toast.LENGTH_SHORT).show()
                close()
            }
        }.start()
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

    /** 宿主 Observer：模块不带 rxjava，用动态代理实现接口，拿到 url 就开浏览器。 */
    private fun stringObserver(cl: ClassLoader, ctx: android.content.Context, kind: String): Any? {
        val iface = runCatching { Class.forName("io.reactivex.Observer", false, cl) }.getOrNull() ?: return null
        return java.lang.reflect.Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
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
                "onError" -> FLog.w("Popup", "$kind error")
            }
            null
        }
    }
}