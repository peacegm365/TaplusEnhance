package com.taplus.enhance.popup

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.layout.boundsInParent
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
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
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
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.max
import kotlin.math.min

/** 卡片整体高度：按宿主 pager 229.82dp 放大 1.78 倍（≈409dp） */
internal val SheetHeight = 410.dp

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

    /** true 时卡片向下滑出；滑完 PopupHook 才真正移除视图 */
    var closing by mutableStateOf(false)
    var bitmap by mutableStateOf<ImageBitmap?>(null)
    var text by mutableStateOf<String?>(null)

    val words = mutableStateListOf<String>()
    val selected = mutableStateListOf<Boolean>()
    val recommends = mutableStateListOf<RecommendItem>()

    fun setWords(list: List<String>) {
        words.clear()
        words.addAll(list)
        selected.clear()
        list.forEach { selected.add(false) }
    }

    fun toggle(index: Int) {
        if (index in selected.indices) selected[index] = !selected[index]
    }

    // ---- 拖选：移植宿主 DragSelectTouchListener + TaplusSegmentAdapter 的语义 ----
    // 宿主不需要长按：ACTION_MOVE 水平位移超过 touchSlop 且 |dx|>|dy| 即开始拖选，
    // 锚点 = 当时指下的项；随后 min(start,end)..max 保持选中，拖出范围的部分取消。
    private var dragStart = -1
    private var dragEnd = -1
    private var dragLastStart = -1
    private var dragLastEnd = -1

    /** 宿主 startDragSelection + onSelectionStarted → adapter.doSelect(anchor) */
    fun startDragSelect(index: Int) {
        if (index !in selected.indices) return
        dragStart = index
        dragEnd = index
        dragLastStart = index
        dragLastEnd = index
        toggle(index)
    }

    /** 宿主 updateSelectedRange：end 落到指下的项，再增量维护区间 */
    fun dragSelectTo(index: Int) {
        if (index !in selected.indices) return
        if (dragEnd == index) return
        dragEnd = index
        notifySelectRangeChange()
    }

    /** 宿主 notifySelectRangeChange：只对新进出区间的项做增/减 */
    private fun notifySelectRangeChange() {
        if (dragStart == -1 || dragEnd == -1) return
        val min = min(dragStart, dragEnd)
        val max = max(dragStart, dragEnd)
        when {
            dragLastStart == -1 || dragLastEnd == -1 ->
                if (max - min == 1) setSelected(min, min, true) else setSelected(min, max, true)

            min > dragLastStart -> setSelected(dragLastStart, min - 1, false)
            min < dragLastStart -> setSelected(min, dragLastStart - 1, true)
            max > dragLastEnd -> setSelected(dragLastEnd + 1, max, true)
            max < dragLastEnd -> setSelected(max + 1, dragLastEnd, false)
        }
        dragLastStart = min
        dragLastEnd = max
    }

    private fun setSelected(from: Int, to: Int, value: Boolean) {
        var i = from
        while (i <= to) {
            if (i in selected.indices) selected[i] = value
            i++
        }
    }

    /** 宿主 ACTION_UP → reset() */
    fun finishDragSelect() {
        dragStart = -1
        dragEnd = -1
        dragLastStart = -1
        dragLastEnd = -1
    }

    fun allSelected(): Boolean = selected.isNotEmpty() && selected.all { it }

    fun toggleAll() {
        val target = !allSelected()
        for (i in selected.indices) selected[i] = target
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    fun selectedText(): String {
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
fun RecognitionSheet(model: SheetModel, floating: Boolean, onAction: (String) -> Unit) {
    PortalTheme {
        val opensOnImage = model.imageMode
        var tab by remember(model, opensOnImage) { mutableIntStateOf(if (opensOnImage) 1 else 0) }
        val media = model.media
        val previewLabel = when {
            media?.video == true -> "视频识别"
            media?.animated == true -> "动图"
            else -> null
        }
        val selectedTab = if (tab == 2 && previewLabel == null) (if (opensOnImage) 1 else 0) else tab
        val navItems = buildList {
            add(GlassNavigationItem(MiuixIcons.Regular.Notes, "文字识别"))
            add(GlassNavigationItem(MiuixIcons.Regular.Image, "图片识别"))
            if (previewLabel != null) add(GlassNavigationItem(MiuixIcons.Regular.Download, previewLabel))
        }

        // 官方玻璃组件的采样层有底色。只在采样层垫底，防止透明空隙参与折射，
        // 不覆盖宿主玻璃底板，也不裁掉滚到悬浮栏下方的字块。
        val backdropBase = MiuixTheme.colorScheme.surface
        val backdrop = rememberLayerBackdrop(onDrawUnderlay = { drawRect(backdropBase) })
        val shape = RoundedCornerShape(28.dp)
        Box(if (floating) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(SheetHeight)) {
            DropdownSurface(Modifier.matchParentSize(), radiusDp = 28)
            Box(Modifier.fillMaxSize().clip(shape)
                .padding(bottom = if (floating) 0.dp else WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
                // 开卡模式与预组合不同时直接进入目标页；只有手动切换才滑动。
                key(model, opensOnImage) {
                    AnimatedContent(
                        targetState = selectedTab,
                        modifier = Modifier.fillMaxSize().layerBackdrop(backdrop),
                        transitionSpec = {
                            val direction = if (targetState > initialState) 1 else -1
                            slideInHorizontally(tween(300)) { direction * it } togetherWith
                                slideOutHorizontally(tween(300)) { -direction * it }
                        }, label = "recognition-page",
                    ) { page ->
                        if (page == 0) TextPage(model, onAction)
                        else if (page == 1) ImagePage(model)
                        else MediaPage(media?.takeIf { previewLabel != null }, onAction)
                    }
                }

                if (selectedTab != 2) {
                    ActionBar(
                        selectedTab, model, backdrop,
                        Modifier.align(Alignment.TopCenter).zIndex(10f), onAction,
                    )
                }
                if (media != null && selectedTab != 2) {
                    Box(Modifier.align(Alignment.BottomCenter).zIndex(10f)
                        .padding(start = 20.dp, end = 20.dp, bottom = 74.dp)) {
                        val kind = if (media.video) "视频" else if (media.animated) "动图" else "文件"
                        PillButton(MiuixIcons.Regular.Download, "$kind · ${media.name.take(32)}", primary = true) {
                            if (previewLabel != null) tab = 2 else onAction("shareMedia")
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
                        selectedIndex = selectedTab,
                        onSelect = { tab = it; onAction(if (it == 0) "tabText" else if (it == 1) "tabImage" else "tabMedia") },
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
    val scroll = if (tab == 0) Modifier else Modifier.horizontalScroll(rememberScrollState())
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)
            .os4Capsule(backdrop).then(scroll),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tab == 0) {
            OpButton(MiuixIcons.Regular.Search, "搜索", Modifier.weight(1f), compact = true) { onAction("search") }
            OpButton(MiuixIcons.Regular.Copy, "复制", Modifier.weight(1f), compact = true) { onAction("copy") }
            OpButton(MiuixIcons.Regular.Translate, "翻译", Modifier.weight(1f), compact = true) { onAction("translate") }
            OpButton(MiuixIcons.Regular.Share, "分享", Modifier.weight(1f), compact = true) { onAction("share") }
            SelectAllIconButton(model.allSelected()) { onAction("selectAll") }
        } else {
            OpButton(MiuixIcons.Regular.Scan, "扫码") { onAction("scan") }
            OpButton(MiuixIcons.Regular.Image, "识物") { onAction("object") }
            OpButton(MiuixIcons.Regular.Share, "分享") { onAction("shareImage") }
            OpButton(MiuixIcons.Regular.Download, "保存") { onAction("save") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TextPage(model: SheetModel, onAction: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val texts = MiuixTheme.textStyles
    val hasWords = model.words.isNotEmpty()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 62.dp, bottom = 76.dp)) {
        when {
            model.loading -> Column(
                modifier = Modifier.fillMaxWidth().height(180.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text("正在识别…", style = texts.footnote1, color = colors.onSurfaceVariantSummary)
            }

            !hasWords -> Column(
                modifier = Modifier.fillMaxWidth().height(180.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("未识别到文字", style = texts.body2, color = colors.onSurfaceVariantSummary)
                if (model.canRetry) {
                    Spacer(Modifier.height(14.dp))
                    PillButton(MiuixIcons.Regular.Refresh, "重新识别", primary = true) { onAction("retry") }
                }
            }
            else -> {
                // 拖选：严格照宿主 DragSelectTouchListener —— 水平滑动即开始，不需要长按
                val chipRects = remember(model) { mutableMapOf<Int, androidx.compose.ui.geometry.Rect>() }
                Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp)) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .hostDragSelect(
                                chipRects,
                                touchSlop = LocalViewConfiguration.current.touchSlop,
                                onAnchor = { index -> onAction("dragStart:$index") },
                                onRange = { index -> onAction("dragTo:$index") },
                                onFinish = { onAction("dragEnd") },
                            ),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        model.words.forEachIndexed { index, word ->
                            WordChip(
                                text = word,
                                selected = model.selected.getOrElse(index) { false },
                                modifier = Modifier.onGloballyPositioned { chipRects[index] = it.boundsInParent() },
                                onClick = { onAction("word:$index") },
                            )
                        }
                    }
                }
            }
        }

        if (model.recommends.isNotEmpty()) {
            Column {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp), color = colors.dividerLine)
                model.recommends.forEachIndexed { index, item ->
                    RecRow(item) { onAction("rec:$index") }
                    if (index != model.recommends.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp), color = colors.dividerLine)
                    }
                }
            }
        }
    }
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
            when {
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
                model.imageLoading -> CircularProgressIndicator()
                else -> Text("未识别到图片", style = texts.body2, color = colors.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
private fun MediaPage(media: MediaCapture?, onAction: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val texts = MiuixTheme.textStyles
    Column(
        Modifier.fillMaxSize().padding(top = 18.dp, bottom = 72.dp, start = 20.dp, end = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (media == null) return@Column
        Text(media.name, style = texts.body2, color = colors.onSurfaceVariantSummary,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        key(media.uri, media.video) {
            MediaPreview(media, Modifier.weight(1f).fillMaxWidth())
        }
        Spacer(Modifier.height(8.dp))
        PillButton(MiuixIcons.Regular.Share, "系统分享", primary = true) { onAction("shareMedia") }
    }
}

/**
 * 拖选手势：照宿主 DragSelectTouchListener，但方向只判定一次
 *  - ACTION_DOWN 记录 downX/downY
 *  - 第一次位移超过 touchSlop 时决定本次手势的性质：
 *      |dx| > |dy| → 左右滑动，开启拖选（锚点 = 当时指下的项）
 *      否则        → 上下滑动，本次手势只当作滚动，全程不会多选
 *  - 已开启拖选后，上下滑动可以继续延伸选中范围（宿主 updateSelectedRange）
 *  - UP / CANCEL 结束
 */
private fun Modifier.hostDragSelect(
    chipRects: Map<Int, androidx.compose.ui.geometry.Rect>,
    touchSlop: Float,
    onAnchor: (Int) -> Unit,
    onRange: (Int) -> Unit,
    onFinish: () -> Unit,
): Modifier = pointerInput(chipRects, touchSlop) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val downX = down.position.x
        val downY = down.position.y
        var decided = false      // 方向只判定一次
        var horizontal = false   // 本次手势是左右滑动 → 才允许拖选
        var active = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: break
            if (change.pressed) {
                val p = change.position
                val dx = kotlin.math.abs(p.x - downX)
                val dy = kotlin.math.abs(p.y - downY)
                if (!decided && max(dx, dy) >= touchSlop) {
                    decided = true
                    horizontal = dx > dy
                }
                if (horizontal) {
                    val index = hitTest(chipRects, p)
                    if (index >= 0) {
                        if (!active) {
                            active = true
                            onAnchor(index)
                        } else {
                            onRange(index)
                        }
                        change.consume()
                    }
                }
            } else {
                if (active) onFinish()
                break
            }
        }
    }
}

/** chip 用 boundsInParent()，拖动点也是 FlowRow 局部坐标，两者同一坐标系 */
private fun hitTest(
    rects: Map<Int, androidx.compose.ui.geometry.Rect>,
    position: androidx.compose.ui.geometry.Offset,
): Int = rects.entries.firstOrNull { (_, rect) ->
    position.x >= rect.left && position.x < rect.right &&
        position.y >= rect.top && position.y < rect.bottom
}?.key ?: -1

@Composable
private fun WordChip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    // Give Compose break opportunities between URL characters without altering the selected text.
    val label = remember(text) {
        if (text.startsWith("https://", ignoreCase = true) || text.startsWith("http://", ignoreCase = true))
            text.asIterable().joinToString("\u200B") else text
    }
    TextButton(
        text = label, onClick = onClick, modifier = modifier,
        minWidth = 0.dp, minHeight = 40.dp,
        cornerRadius = 14.dp, insideMargin = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        colors = if (selected) {
            ButtonDefaults.textButtonColorsPrimary(
                color = colors.primary,
                textColor = colors.onPrimary,
            )
        } else {
            // The sheet already uses a container surface in dark mode; use the button
            // palette here so unselected chips keep a visible outline-by-fill.
            ButtonDefaults.textButtonColors(
                color = if (isSystemInDarkTheme()) colors.secondaryVariant else colors.surfaceContainerHigh,
                textColor = colors.onSurface,
            )
        },
        textStyle = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
    )
}

/** 全选：纯图标无底框 —— 已全选蓝色、未全选灰色 */
@Composable
private fun SelectAllIconButton(allSelected: Boolean, onClick: () -> Unit) {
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
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Button(
        modifier = modifier,
        onClick = onClick, minWidth = 0.dp, minHeight = 44.dp, cornerRadius = 22.dp,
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