package com.taplus.enhance.popup

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.zIndex
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.foundation.isSystemInDarkTheme
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.GlassStyles
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.Close
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.icon.extended.Copy
import top.yukonga.miuix.kmp.icon.extended.Download
import top.yukonga.miuix.kmp.icon.extended.Image
import top.yukonga.miuix.kmp.icon.extended.Notes
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.icon.extended.Scan
import top.yukonga.miuix.kmp.icon.extended.Search
import top.yukonga.miuix.kmp.icon.extended.SelectAll
import top.yukonga.miuix.kmp.icon.extended.Share
import top.yukonga.miuix.kmp.icon.extended.Translate
import com.taplus.enhance.ui.PortalTheme
import com.taplus.enhance.text.TextSegmenter
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.max
import kotlin.math.min

/** 卡片整体高度：按宿主 pager 229.82dp 放大 1.78 倍（≈409dp） */
internal val SheetHeight = 410.dp
internal const val CARD_RADIUS_DP = 28

@Composable
internal fun SheetLoadingIndicator() {
    // 传送门的资源表里没有模块的 Compose in_progress 字符串。
    CircularProgressIndicator(modifier = Modifier.semantics { stateDescription = "正在加载" })
}

/** 一条相关推荐（宿主 TextRecommendationInfo 的投影） */
class RecommendItem(
    val title: String,
    val summary: String,
    val tag: Any,
)

/**
 * 弹窗数据。PopupHook 写入，Compose 直接观察。
 */
class SheetModel {
    var imageMode by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var imageLoading by mutableStateOf(false)
    var canRetry by mutableStateOf(false)

    var media by mutableStateOf<MediaCapture?>(null)

    /** 原图尚未回传时，图片页优先展示已有的选区截图。 */
    var capturePending by mutableStateOf(false)

    /** 控件树：唤醒传送门时自动抓取，弹窗新增“控件”页。 */
    var layoutNodes by mutableStateOf<List<LayoutNode>>(emptyList())
    var layoutPackage by mutableStateOf<String?>(null)
    var layoutPick by mutableStateOf<String?>(null)
    var layoutSelected by mutableStateOf(-1)
    var layoutFocus by mutableStateOf(0)
    /** 从「布局捕获」气泡进入的布局模式。 */
    var layoutMode by mutableStateOf(false)
    internal var layoutImage by mutableStateOf<MediaCapture?>(null)
    private val source: MediaCapture? get() = if (layoutMode) layoutImage else media
    internal val imagePageMedia: MediaCapture? get() = source?.motionPhotoImage ?: source?.takeIf { it.stillImage }
    internal val motionMedia: MediaCapture? get() = source?.takeIf { it.video || it.animated }
    // 动图的静态画面只用于预览，原件仍由动图页导出。
    internal val imagePreviewMedia: MediaCapture? get() = imagePageMedia ?: motionMedia?.takeIf {
        !it.video && (it.mime.startsWith("image/") || it.vector || (it.wxgf && it.previewGif != null))
    }
    internal val motionPending: Boolean get() = if (layoutMode) layoutCapturePending else capturePending
    internal var layoutCapturePending by mutableStateOf(false)
    internal var layoutImageRequest: String? = null

    /** true 时卡片向下滑出；滑完 PopupHook 才真正移除视图 */
    var closing by mutableStateOf(false)
    internal var animatedImage by mutableStateOf<com.taplus.enhance.hooks.AnimatedImageExport.Preview?>(null)
    internal var guideAnimation by mutableStateOf<com.taplus.enhance.hooks.ViewGifCapture.GuideAnimation?>(null)
    var bitmap by mutableStateOf<ImageBitmap?>(null)
    var text by mutableStateOf<String?>(null)

    val words = mutableStateListOf<String>()
    val selected = mutableStateListOf<Boolean>()
    val recommends = mutableStateListOf<RecommendItem>()
    private var original: Pair<String, List<TextSegmenter.Piece>>? = null
    internal fun hasOriginal(source: String?) = source != null && original?.first == source

    internal fun setOriginal(source: String, singleHan: Boolean) {
        val pieces = TextSegmenter.segment(source, singleHan)
        text = source
        setWords(pieces.map { it.text })
        original = source to pieces
    }

    fun setWords(list: List<String>) {
        original = null
        finishDragSelect()
        words.clear()
        words.addAll(list)
        selected.clear()
        selected.addAll(List(list.size) { false })
    }

    fun toggle(index: Int) {
        if (index in selected.indices) selected[index] = !selected[index]
    }

    private var dragStart = -1
    private var dragEnd = -1
    private var dragValue = false
    private val dragOriginal = mutableMapOf<Int, Boolean>()

    fun startDragSelect(index: Int) {
        if (index !in selected.indices) return
        dragStart = index
        dragEnd = index
        dragValue = !selected[index]
        dragOriginal[index] = selected[index]
        selected[index] = dragValue
    }

    fun dragSelectTo(index: Int) {
        if (dragStart < 0 || index !in selected.indices || index == dragEnd) return
        val oldRange = min(dragStart, dragEnd)..max(dragStart, dragEnd)
        val newRange = min(dragStart, index)..max(dragStart, index)
        for (i in oldRange) if (i !in newRange) dragOriginal.remove(i)?.let { selected[i] = it }
        for (i in newRange) if (i !in oldRange) {
            dragOriginal[i] = selected[i]
            selected[i] = dragValue
        }
        dragEnd = index
    }

    fun finishDragSelect() {
        dragStart = -1
        dragEnd = -1
        dragOriginal.clear()
    }

    fun allSelected(): Boolean = selected.isNotEmpty() && selected.all { it }

    fun toggleAll() {
        val target = !allSelected()
        for (i in selected.indices) selected[i] = target
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    fun selectedText(): String {
        original?.takeIf { it.first == text }?.let { return TextSegmenter.selected(it.first, it.second, selected) }
        val sb = StringBuilder()
        words.forEachIndexed { i, w ->
            if (selected.getOrElse(i) { false }) {
                if (sb.lastOrNull()?.isAsciiLetterOrDigit() == true && w.firstOrNull()?.isAsciiLetterOrDigit() == true) sb.append(' ')
                sb.append(w)
            }
        }
        return sb.toString()
    }
}

/**
 * 识别结果底部全包弹窗。
 *
 * 顶部工具栏和底栏悬浮在同一个内容采样层之上。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecognitionSheet(
    model: SheetModel,
    floating: Boolean,
    onLayoutFrames: (List<LayoutNode>, LayoutNode?, Int) -> Unit,
    onAction: (String) -> Unit,
) {
    PortalTheme {
        val opensOnImage = model.imageMode
        val layoutFocus = model.layoutFocus
        var tab by remember(model, opensOnImage, layoutFocus) {
            mutableIntStateOf(if (layoutFocus > 0) 3 else if (opensOnImage) 1 else 0)
        }
        var manuallySwitched by remember(model, opensOnImage, layoutFocus) { mutableStateOf(false) }
        val media = model.media
        val motion = model.motionMedia
        val video = motion?.video == true
        val hasMotion = motion != null || model.motionPending ||
            (!model.layoutMode && (model.animatedImage != null || model.guideAnimation != null))
        val layoutNodes = model.layoutNodes
        val hasLayout = layoutNodes.isNotEmpty()
        // 实况照片有独立主图，布局捕获时也保留图片页。
        val layoutVideo = model.layoutMode && video && motion?.motionPhotoImage == null
        val selectedTab = when {
            tab == 1 && layoutVideo -> 2
            tab == 2 && !hasMotion -> 1
            tab == 3 && !hasLayout -> if (opensOnImage && !layoutVideo) 1 else 0
            else -> tab
        }
        val selectedNode = if (selectedTab == 3 && !model.closing) layoutNodes.getOrNull(model.layoutSelected) else null
        val frameNodes = if (selectedTab == 3 && !model.closing) layoutNodes else emptyList()
        val accent = MiuixTheme.colorScheme.primary.toArgb()
        SideEffect { onLayoutFrames(frameNodes, selectedNode, accent) }
        val tabs = buildList {
            add(0)
            if (!layoutVideo) add(1)
            if (hasMotion) add(2)
            if (hasLayout) add(3)
        }
        val navItems = tabs.map { id ->
            when (id) {
                0 -> GlassNavigationItem(MiuixIcons.Regular.Notes, "文字识别")
                1 -> GlassNavigationItem(MiuixIcons.Regular.Image, "图片识别")
                2 -> GlassNavigationItem(VideoIcon, if (video && motion?.motionPhotoImage == null) "视频" else "动图")
                else -> GlassNavigationItem(MiuixIcons.Regular.Notes, "全局控件")
            }
        }

        // 官方玻璃组件的采样层有底色。只在采样层垫底，防止透明空隙参与折射，
        // 不覆盖宿主玻璃底板，也不裁掉滚到悬浮栏下方的字块。
        val backdropBase by rememberUpdatedState(MiuixTheme.colorScheme.surface)
        val backdrop = rememberLayerBackdrop(onDrawUnderlay = { backdropBase?.let { drawRect(it) } })
        val shape = RoundedCornerShape(CARD_RADIUS_DP.dp)
        Box(if (floating) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(SheetHeight)) {
            DropdownSurface(Modifier.matchParentSize(), radiusDp = CARD_RADIUS_DP)
            Box(Modifier.fillMaxSize().clip(shape)
                .padding(bottom = if (floating) 0.dp else WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
                // Only explicit navigation animates; precomposition and page availability snap to the target.
                key(model, opensOnImage, layoutFocus) {
                    AnimatedContent(
                        targetState = selectedTab,
                        modifier = Modifier.fillMaxSize().layerBackdrop(backdrop),
                        transitionSpec = {
                            if (!manuallySwitched || targetState != tab) EnterTransition.None togetherWith ExitTransition.None
                            else {
                                val direction = if (targetState > initialState) 1 else -1
                                slideInHorizontally(tween(300)) { direction * it } togetherWith
                                    slideOutHorizontally(tween(300)) { -direction * it }
                            }
                        }, label = "recognition-page",
                    ) { page ->
                        when (page) {
                            0 -> TextPage(model, onAction)
                            1 -> ImagePage(model)
                            2 -> MotionPage(model)
                            else -> LayoutPage(model, onAction)
                        }
                    }
                }

                ActionBar(
                    selectedTab, model, backdrop,
                    Modifier.align(Alignment.TopCenter).zIndex(10f), onAction,
                )
                if (!model.layoutMode && media != null && !media.stillImage && !media.animated && !media.video && selectedTab != 2) {
                    Box(Modifier.align(Alignment.BottomCenter).zIndex(10f)
                        .padding(start = 20.dp, end = 20.dp, bottom = 74.dp)) {
                        PillButton(MiuixIcons.Regular.Download, "分享文件", primary = true) {
                            onAction("shareFile")
                        }
                    }
                }

                // 顶部和底部控件不参与 backdrop 录制。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .zIndex(10f)
                        .padding(bottom = 8.dp),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    GlassNavigationBar(
                        items = navItems,
                        selectedIndex = tabs.indexOf(selectedTab).coerceAtLeast(0),
                        onSelect = { index ->
                            val id = tabs.getOrElse(index) { 0 }
                            manuallySwitched = id != selectedTab
                            tab = id
                            when (id) {
                                0 -> onAction("tabText")
                                1 -> onAction("tabImage")
                                2 -> onAction("tabMedia")
                            }
                        },
                        backdrop = backdrop,
                        style = GlassStyles.BionicMediumRegular,
                        defaultWindowInsetsPadding = false,
                        modifier = Modifier.width(240.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionBar(tab: Int, model: SheetModel, backdrop: Backdrop, modifier: Modifier, onAction: (String) -> Unit) {
    if (tab == 3) return
    val width = if (tab == 2) Modifier else Modifier.fillMaxWidth()
    val scroll = if (tab == 0) Modifier else Modifier.horizontalScroll(rememberScrollState())
    Row(
        modifier = modifier.then(width).padding(horizontal = 12.dp, vertical = 10.dp)
            .os4Capsule(backdrop).then(scroll),
        horizontalArrangement = if (tab == 2) Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally) else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tab == 0) {
            OpButton(MiuixIcons.Regular.Search, "搜索", Modifier.weight(1f), compact = true) { onAction("search") }
            OpButton(MiuixIcons.Regular.Copy, "复制", Modifier.weight(1f), compact = true) { onAction("copy") }
            OpButton(MiuixIcons.Regular.Translate, "翻译", Modifier.weight(1f), compact = true) { onAction("translate") }
            OpButton(MiuixIcons.Regular.Share, "分享", Modifier.weight(1f), compact = true) { onAction("share") }
            SelectAllIconButton(model.allSelected()) { onAction("selectAll") }
        } else if (tab == 2) {
            val ready = model.motionMedia != null || (!model.layoutMode &&
                (model.animatedImage != null || model.guideAnimation != null))
            OpButton(MiuixIcons.Regular.Copy, "复制", enabled = ready) { onAction("copyMedia") }
            OpButton(MiuixIcons.Regular.Share, "分享", enabled = ready) { onAction("shareMedia") }
            OpButton(MiuixIcons.Regular.Download, "保存", enabled = ready) { onAction("saveMedia") }
        } else if (tab == 1) {
            OpButton(MiuixIcons.Regular.Scan, "扫码") { onAction("scan") }
            OpButton(MiuixIcons.Regular.Image, "识物") { onAction("object") }
            OpButton(MiuixIcons.Regular.Copy, "复制") { onAction("copyImage") }
            OpButton(MiuixIcons.Regular.Share, "分享") { onAction("shareImage") }
            OpButton(MiuixIcons.Regular.Download, "保存") { onAction("save") }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun TextPage(model: SheetModel, onAction: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val texts = MiuixTheme.textStyles
    val hasWords = model.words.isNotEmpty()

    val words = model.words.toList()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val style = texts.body2.copy(fontWeight = FontWeight.Medium)
        val width = with(density) { maxWidth.roundToPx() - 2 * 12.dp.roundToPx() }
        val padding = with(density) { 2 * 10.5.dp.roundToPx() }
        val gap = with(density) { 4.dp.roundToPx() }
        val rows = remember(words, width, padding, gap, style, measurer) {
            val widths = HashMap<String, Int>()
            buildList<IntRange> {
                var start = 0
                var used = 0
                words.forEachIndexed { i, word ->
                    // Han ideographs share a full-width advance; measure it once per layout.
                    val label = if (word.length == 1 && word[0] in '\u4e00'..'\u9fff') "汉" else word
                    val size = widths.getOrPut(label) { measurer.measure(chipLabel(label), style, softWrap = false).size.width + padding }
                    if (i > start && used + gap + size > width) {
                        add(start until i)
                        start = i
                        used = 0
                    }
                    used += size + if (i == start) 0 else gap
                }
                if (start < words.size) add(start until words.size)
            }
        }
        val chipRects = remember(words) { mutableMapOf<Int, Rect>() }
        val origin = remember { arrayOf(Offset.Zero) }
        LazyColumn(
            modifier = Modifier.fillMaxSize().onGloballyPositioned { origin[0] = it.positionInRoot() }
                .hostDragSelect(chipRects, { origin[0] }, LocalViewConfiguration.current.touchSlop, LocalView.current,
                    onAnchor = model::startDragSelect, onRange = model::dragSelectTo, onFinish = model::finishDragSelect),
            contentPadding = PaddingValues(top = 70.dp, bottom = 76.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (model.loading || !hasWords) item {
                Column(Modifier.fillMaxWidth().height(180.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    if (model.loading) {
                        SheetLoadingIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text("正在识别…", style = texts.footnote1, color = colors.onSurfaceVariantSummary)
                    } else {
                        Text("未识别到文字", style = texts.body2, color = colors.onSurfaceVariantSummary)
                        if (model.canRetry) {
                            Spacer(Modifier.height(14.dp))
                            PillButton(MiuixIcons.Regular.Refresh, "重新识别", primary = true) { onAction("retry") }
                        }
                    }
                }
            } else items(rows) { row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (index in row) {
                        DisposableEffect(chipRects, index) { onDispose { chipRects.remove(index) } }
                        SelectableWord(model, index, words[index], Modifier.onGloballyPositioned {
                            chipRects[index] = Rect(it.positionInRoot(), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat()))
                        })
                    }
                }
            }
            items(model.recommends.size) { index ->
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp), color = colors.dividerLine)
                RecRow(model.recommends[index]) { onAction("rec:$index") }
            }
        }
    }
}

@Composable
private fun SelectableWord(model: SheetModel, index: Int, word: String, modifier: Modifier) {
    val selected by remember(model, index) { derivedStateOf { model.selected.getOrElse(index) { false } } }
    WordChip(word, selected, modifier) { model.toggle(index) }
}

@Composable
private fun ImagePage(model: SheetModel) {
    val colors = MiuixTheme.colorScheme
    val texts = MiuixTheme.textStyles

    Column(Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxSize()
                .padding(start = 24.dp, end = 24.dp, top = 62.dp, bottom = 84.dp),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = model.bitmap
            val original = model.imagePreviewMedia
            val pending = model.motionPending
            when {
                original != null -> key(original.uri) {
                    StaticPreview(original, bitmap, Modifier.fillMaxSize())
                }
                bitmap != null -> {
                    val scale = minOf(maxWidth.value / bitmap.width, maxHeight.value / bitmap.height)
                    Image(
                        bitmap = bitmap,
                        contentDescription = "识别图片",
                        modifier = Modifier.size((bitmap.width * scale).dp, (bitmap.height * scale).dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Fit,
                    )
                }
                model.imageLoading || pending -> SheetLoadingIndicator()
                else -> Text("未识别到图片", style = texts.body2, color = colors.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
private fun MotionPage(model: SheetModel) {
    val original = model.motionMedia
    val guide = model.guideAnimation.takeUnless { model.layoutMode }
    val animation = model.animatedImage?.media.takeUnless { model.layoutMode }
    Box(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 62.dp, bottom = 84.dp),
        contentAlignment = Alignment.Center) {
        when {
            original != null && !(original.wxgf && original.previewGif == null && animation != null) ->
                key(original.uri, original.previewGif) { MediaPreview(original, Modifier.fillMaxSize(), model.bitmap) }
            guide != null -> key(guide) {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { guide.createView(it) },
                    modifier = Modifier.fillMaxSize(),
                    onReset = null,
                    onRelease = {
                        it.javaClass.getMethod("cancelAnimation").invoke(it)
                        it.setImageDrawable(null)
                    },
                )
            }
            animation != null -> key(animation.uri) { MediaPreview(animation, Modifier.fillMaxSize(), model.bitmap) }
            model.motionPending -> SheetLoadingIndicator()
        }
    }
}

private val VideoIcon = ImageVector.Builder("Video", 24.dp, 24.dp, 24f, 24f).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
        moveTo(5f, 4f)
        lineTo(19f, 4f)
        quadTo(22f, 4f, 22f, 7f)
        lineTo(22f, 17f)
        quadTo(22f, 20f, 19f, 20f)
        lineTo(5f, 20f)
        quadTo(2f, 20f, 2f, 17f)
        lineTo(2f, 7f)
        quadTo(2f, 4f, 5f, 4f)
        close()
        moveTo(5f, 5.8f)
        lineTo(19f, 5.8f)
        quadTo(20.2f, 5.8f, 20.2f, 7f)
        lineTo(20.2f, 17f)
        quadTo(20.2f, 18.2f, 19f, 18.2f)
        lineTo(5f, 18.2f)
        quadTo(3.8f, 18.2f, 3.8f, 17f)
        lineTo(3.8f, 7f)
        quadTo(3.8f, 5.8f, 5f, 5.8f)
        close()
        moveTo(10f, 8.5f)
        lineTo(15.5f, 12f)
        lineTo(10f, 15.5f)
        close()
    }
}.build()

/** Once a horizontal drag starts on a word, own the gesture through gaps and row changes. */
private fun Modifier.hostDragSelect(
    chipRects: Map<Int, Rect>,
    origin: () -> Offset,
    touchSlop: Float,
    view: android.view.View,
    onAnchor: (Int) -> Unit,
    onRange: (Int) -> Unit,
    onFinish: () -> Unit,
): Modifier = pointerInput(chipRects, touchSlop, view) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val anchor = hitTest(chipRects, down.position + origin())
        if (anchor < 0) return@awaitEachGesture
        var active = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (active) change.consume()
                    break
                }
                if (!active) {
                    val dx = kotlin.math.abs(change.position.x - down.position.x)
                    val dy = kotlin.math.abs(change.position.y - down.position.y)
                    if (max(dx, dy) < touchSlop) continue
                    if (dx <= dy || change.isConsumed) break
                    active = true
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    onAnchor(anchor)
                }
                event.changes.forEach { it.consume() }
                val index = hitTest(chipRects, change.position + origin())
                if (index >= 0) onRange(index)
            }
        } finally {
            if (active) {
                onFinish()
                view.parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
    }
}

/** 字块和触点都换算到 Compose 根节点坐标 */
private fun hitTest(
    rects: Map<Int, androidx.compose.ui.geometry.Rect>,
    position: androidx.compose.ui.geometry.Offset,
): Int = rects.entries.firstOrNull { (_, rect) ->
    position.x >= rect.left && position.x < rect.right &&
        position.y >= rect.top && position.y < rect.bottom
}?.key ?: -1

private fun chipLabel(text: String): String =
    if (text.startsWith("https://", ignoreCase = true) || text.startsWith("http://", ignoreCase = true))
        text.asIterable().joinToString("\u200B") else text

@Composable
private fun WordChip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    // Give Compose break opportunities between URL characters without altering the selected text.
    val label = remember(text) { chipLabel(text) }
    val shape = RoundedCornerShape(12.dp)
    val fill = if (selected) colors.primary else if (isSystemInDarkTheme()) colors.secondaryVariant else colors.surfaceContainerHigh
    Box(modifier.heightIn(min = 48.dp).clip(shape).background(fill).clickable(onClick = onClick)
        .padding(horizontal = 10.5.dp, vertical = 4.5.dp), contentAlignment = Alignment.Center) {
        Text(label, style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
            color = if (selected) colors.onPrimary else colors.onSurface)
    }
}

/** 全选：纯图标无底框 —— 已全选蓝色、未全选灰色 */
@Composable
internal fun SelectAllIconButton(allSelected: Boolean, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    IconButton(
        onClick = onClick,
        minWidth = 44.dp, minHeight = 44.dp, cornerRadius = 22.dp,
    ) {
        Icon(
            MiuixIcons.Regular.SelectAll,
            contentDescription = if (allSelected) "取消全选" else "全选",
            tint = if (allSelected) colors.primary else colors.onSurfaceVariantActions,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
internal fun SheetControls(
    collapsed: Boolean,
    onToggle: () -> Unit,
    onClose: () -> Unit,
) {
    PortalTheme {
        val rotation by animateFloatAsState(if (collapsed) -90f else 90f,
            animationSpec = tween(240), label = "sheet-arrow")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SheetControlButton(
                MiuixIcons.Basic.ArrowRight, if (collapsed) "展开大卡片" else "收起大卡片",
                Modifier.rotate(rotation), onToggle,
            )
            SheetControlButton(MiuixIcons.Basic.Close, "关闭", Modifier, onClose)
        }
    }
}

@Composable
private fun SheetControlButton(icon: ImageVector, label: String, iconModifier: Modifier, onClick: () -> Unit) {
    Box(Modifier.size(48.dp)) {
        DropdownSurface(Modifier.matchParentSize(), radiusDp = 24)
        IconButton(
            onClick = onClick, backgroundColor = Color.Transparent,
            minWidth = 48.dp, minHeight = 48.dp, cornerRadius = 24.dp,
        ) {
            Icon(icon, contentDescription = label, tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                modifier = iconModifier.size(26.dp))
        }
    }
}

@Composable
private fun OpButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Button(
        modifier = modifier,
        onClick = onClick, enabled = enabled, minWidth = 0.dp, minHeight = 44.dp, cornerRadius = 22.dp,
        insideMargin = PaddingValues(horizontal = if (compact) 0.dp else 12.dp, vertical = 4.dp),
        colors = ButtonDefaults.buttonColors(color = Color.Transparent, contentColor = colors.onBackground),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariantActions,
            modifier = Modifier.size(if (compact) 16.dp else 18.dp))
        Spacer(Modifier.width(if (compact) 3.dp else 6.dp))
        Text(label, fontSize = 14.sp, color = colors.onBackground, softWrap = !compact)
    }
}

@Composable
private fun PillButton(icon: ImageVector, label: String, primary: Boolean = false, onClick: () -> Unit) {
    TextButton(text = label, onClick = onClick, colors = if (primary) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors())
}

@Composable
private fun RecRow(item: RecommendItem, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val texts = MiuixTheme.textStyles
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Text(text = item.title, style = texts.main, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (item.summary.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(text = item.summary, style = texts.footnote1, color = colors.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** AppMarket OS4 液态胶囊材质：只设材质，不画控件 */
@Composable
private fun Modifier.os4Capsule(backdrop: Backdrop): Modifier {
    val dark = isSystemInDarkTheme()
    val tint = MiuixTheme.colorScheme.surfaceContainerHigh
    val shape = remember { GlassShape(50.dp) }
    val base = GlassStyles.BionicMediumRegular
    val style = remember(base) { base.copy(blur = base.blur.copy(small = base.blur.small * 0.75f, big = base.blur.big * 0.75f)) }
    return glassPanel(
        backdrop = backdrop, shape = shape, style = style, material = null,
        stroke = if (dark) GlassEdgeStrokes.MiddleDark else GlassEdgeStrokes.MiddleLight,
        shading = false, shadow = null,
        fallback = Modifier.clip(shape).background(tint),
    )
}

/** 全局控件：所有已捕获的节点始终可选。 */
@Composable
private fun LayoutPage(model: SheetModel, onAction: (String) -> Unit) {
    val nodes = model.layoutNodes
    val selected = nodes.getOrNull(model.layoutSelected)
    val children = remember(nodes) {
        val paths = nodes.map { it.path }.toSet()
        nodes.indices.groupBy { index ->
            var parent = nodes[index].path.substringBeforeLast('.', "")
            while (parent.isNotEmpty() && parent !in paths) parent = parent.substringBeforeLast('.', "")
            parent
        }.mapValues { (_, indices) -> indices.sortedBy { nodes[it].path.substringAfterLast('.').toIntOrNull() ?: 0 } }
    }
    val collapsed = remember(nodes) { mutableStateMapOf<String, Boolean>() }
    val ordered = buildList<Pair<Int, Int>> {
        fun visit(parent: String, depth: Int) {
            for (index in children[parent].orEmpty()) {
                add(index to depth)
                if (collapsed[nodes[index].path] != true) visit(nodes[index].path, depth + 1)
            }
        }
        visit("", 0)
    }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(selected?.path) {
        var parent = selected?.path?.substringBeforeLast('.', "").orEmpty()
        while (parent.isNotEmpty()) {
            collapsed.remove(parent)
            parent = parent.substringBeforeLast('.', "")
        }
    }
    LaunchedEffect(selected?.path, ordered) {
        val index = ordered.indexOfFirst { it.first == model.layoutSelected }
        if (index >= 0) listState.scrollToItem(index + 1)
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 12.dp), state = listState,
        contentPadding = PaddingValues(top = 18.dp, bottom = 84.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item { LayoutSection("全部控件（${nodes.size}）") }
        items(ordered, key = { nodes[it.first].path }) { (index, depth) ->
            val node = nodes[index]
            val hasChildren = !children[node.path].isNullOrEmpty()
            Row(Modifier.fillMaxWidth().padding(start = (depth.coerceAtMost(6) * 12).dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (hasChildren) {
                    Box(Modifier.size(32.dp).clickable { collapsed[node.path] = collapsed[node.path] != true },
                        contentAlignment = Alignment.Center) {
                        Icon(MiuixIcons.Basic.ArrowRight, contentDescription = if (collapsed[node.path] == true) "展开" else "折叠",
                            modifier = Modifier.size(16.dp).rotate(if (collapsed[node.path] == true) 0f else 90f))
                    }
                } else Spacer(Modifier.width(32.dp))
                Box(Modifier.weight(1f)) {
                    LayoutRow(node, onClick = if (index == model.layoutSelected) null else {
                        { onAction("layoutNode:$index") }
                    })
                }
            }
        }
    }
}

@Composable
private fun LayoutSection(title: String) {
    Text(title, Modifier.padding(start = 10.dp, top = 8.dp, bottom = 2.dp), style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

@Composable
private fun LayoutRow(node: LayoutNode, onClick: (() -> Unit)? = null) {
    val colors = MiuixTheme.colorScheme
    val texts = MiuixTheme.textStyles
    val type = node.type.substringAfterLast('.')
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(if (onClick == null) colors.surfaceContainerHigh else Color.Transparent)
            .then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(if (node.hasText) node.text else type, style = texts.body2,
                color = if (onClick == null) colors.primary else colors.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val size = "${node.right - node.left} × ${node.bottom - node.top}"
            Text(if (node.hasText) "$type · $size" else size, style = texts.footnote1,
                color = colors.onSurfaceVariantSummary)
        }
        if (onClick != null) Icon(MiuixIcons.Basic.ArrowRight, contentDescription = null,
            modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariantSummary)
    }
}
