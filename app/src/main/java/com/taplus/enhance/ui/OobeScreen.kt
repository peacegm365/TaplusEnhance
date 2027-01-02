// Adapted from YuKongA/AppMarket OOBE (GPL-3.0), https://github.com/YuKongA/AppMarket
package com.taplus.enhance.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
import androidx.compose.ui.zIndex
import com.taplus.enhance.R
import com.taplus.enhance.hooks.CtaHook
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTabRowDefaults
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.material.GlassColorBlendMode
import top.yukonga.miuix.kmp.material.GlassColorLayer
import top.yukonga.miuix.kmp.material.GlassMaterial
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.GlassStyles
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val OobeGlowRed = Color(0xFFF52828)
private val OobeGlowMid = Color(0xFF9AA8F5)
private val OobeGlowBlue = Color(0xFF4D4AD7)

private enum class OobePage { Welcome, Terms, Complete }

private val SlideTiming = Easing { t -> ((1.0 - cos(PI * t)) / 2.0).toFloat() }

// HyperOS rounded-window spring: damping 0.95, response 0.39 s, zero initial velocity.
private const val WelcomeMillis = 497
private val welcomeDecay = 0.95 * 2 * PI / 0.39
private val welcomeFrequency = 2 * PI / 0.39 * sqrt(1 - 0.95 * 0.95)

private fun welcomeSpring(elapsedMillis: Float): Float {
    if (elapsedMillis >= WelcomeMillis) return 1f
    val t = elapsedMillis / 1000.0
    val phase = welcomeFrequency * t
    return (1 - exp(-welcomeDecay * t) * (cos(phase) + welcomeDecay / welcomeFrequency * sin(phase))).toFloat()
}

private class OobeTransition(fraction: Float, returning: Boolean) {
    private val elapsed = (if (returning) 1f - fraction else fraction) * WelcomeMillis
    private val motion = welcomeSpring(elapsed)
    private val first100ms = (elapsed / 100f).coerceAtMost(1f)
    val progress = if (returning) 1f - motion else motion
    val pageAlpha = if (returning) ((200f - elapsed) / 100f).coerceIn(0f, 1f) else first100ms
    val blurRadius = 40f * (if (returning) 1f - first100ms else first100ms)
}

@Composable
private fun Modifier.oobeExit(transition: State<OobeTransition>): Modifier {
    val blurEnabled = Build.VERSION.SDK_INT >= 33
    val screenRadius = rememberNavSystemCornerRadius()
    return background(Color.Black).drawWithContent {
        drawContent()
        if (transition.value.progress > 0f) drawRect(Color.Black, alpha = 0.5f * transition.value.progress)
    }.graphicsLayer {
        scaleX = lerp(1f, 0.9f, transition.value.progress)
        scaleY = scaleX
        shape = RoundedCornerShape(screenRadius / scaleX)
        clip = transition.value.progress > 0f
    }.graphicsLayer {
        val radius = transition.value.blurRadius
        renderEffect = if (blurEnabled && radius > 0f) BlurEffect(radius, radius, TileMode.Decal) else null
    }
}

@Composable
private fun Modifier.oobeReveal(
    button: GraphicsLayer,
    bounds: Rect,
    transition: State<OobeTransition>,
): Modifier {
    val screenRadius = with(LocalDensity.current) { rememberNavSystemCornerRadius().toPx() }
    return drawWithContent {
        val progress = transition.value.progress
        val pageAlpha = transition.value.pageAlpha
        if (progress >= 1f || bounds.isEmpty) {
            drawContent()
            return@drawWithContent
        }
        val cx = lerp(bounds.center.x, center.x, progress)
        val cy = lerp(bounds.center.y, center.y, progress)
        val width = lerp(bounds.width, size.width, progress)
        val ratio = lerp(bounds.width / bounds.height, size.width / size.height, progress)
        val height = width / ratio
        val reveal = Rect(cx - width / 2f, cy - height / 2f, cx + width / 2f, cy + height / 2f)
        val radius = lerp(minOf(bounds.width, bounds.height) / 2f, screenRadius, progress)
        val window = Path().apply { addRoundRect(RoundRect(reveal, CornerRadius(radius, radius))) }
        clipPath(window) {
            // Fill the window uniformly and crop the excess instead of stretching the page.
            val zoom = max(width / size.width, height / size.height)
            withTransform({
                translate(reveal.left, reveal.top)
                scale(zoom, zoom, pivot = Offset.Zero)
            }) { this@drawWithContent.drawContent() }
            if (pageAlpha < 1f) {
                button.alpha = 1f - pageAlpha
                translate(cx - bounds.width / 2f, cy - bounds.height / 2f) { drawLayer(button) }
            }
        }
    }.graphicsLayer { alpha = transition.value.pageAlpha }
}

private fun Modifier.launchButton(layer: GraphicsLayer, visible: Boolean, returning: Boolean) = drawWithContent {
    if (visible || returning) layer.record { this@drawWithContent.drawContent() }
    if (visible) {
        layer.alpha = 1f
        drawLayer(layer)
    }
}

private val LocalPageGlassBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

@Composable
internal fun PortalOnboarding(
    activity: Activity,
    resumed: Boolean,
    replay: Boolean,
    onExit: () -> Unit,
    onStarted: () -> Unit,
    setBack: ((() -> Unit)?) -> Unit,
    content: @Composable () -> Unit,
) {
    var startBounds by remember { mutableStateOf<Rect?>(null) }
    val enteringApp = startBounds != null
    val completed = remember(resumed, enteringApp) { CtaHook.completed(activity) }
    val startButton = rememberGraphicsLayer()
    val expansion = remember { Animatable(0f) }
    val appTransition = remember { derivedStateOf { OobeTransition(expansion.value, returning = false) } }
    LaunchedEffect(enteringApp) {
        if (!enteringApp) return@LaunchedEffect
        expansion.snapTo(0f)
        expansion.animateTo(1f, tween(WelcomeMillis, easing = LinearEasing))
        startBounds = null
    }
    Box(Modifier.fillMaxSize()) {
        if (completed && !replay) {
            val origin = startBounds
            val home = Modifier.fillMaxSize()
            Box(if (origin == null) home else home.zIndex(1f).oobeReveal(startButton, origin, appTransition)) { content() }
        }
        if (!completed || replay || enteringApp) OobeScreen(activity, enteringApp, startButton, appTransition, setBack, onExit) { bounds ->
            if (startBounds == null) {
                if (CtaHook.accept(activity)) {
                    startBounds = bounds
                    if (replay) onStarted()
                } else Toast.makeText(activity, "传送门协议确认失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@Composable
private fun OobeScreen(
    activity: Activity,
    enteringApp: Boolean,
    startButton: GraphicsLayer,
    appTransition: State<OobeTransition>,
    setBack: ((() -> Unit)?) -> Unit,
    onExit: () -> Unit,
    onComplete: (Rect) -> Unit,
) {
    var portalAgreed by rememberSaveable { mutableStateOf(false) }
    var prepareTerms by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf(OobePage.Welcome) }
    val transition = updateTransition(page, label = "oobe")
    // 0..1 expands from the arrow; 1..2 slides a full screen. Back retraces the same path.
    val position by transition.animateFloat(
        transitionSpec = {
            if (initialState == OobePage.Welcome || targetState == OobePage.Welcome) {
                tween(WelcomeMillis, easing = LinearEasing)
            } else {
                tween(350, easing = SlideTiming)
            }
        },
        label = "oobe-page",
    ) {
        when (it) {
            OobePage.Welcome -> 0f
            OobePage.Terms -> 1f
            OobePage.Complete -> 2f
        }
    }
    val welcome = remember {
        derivedStateOf { OobeTransition(position.coerceIn(0f, 1f), returning = page == OobePage.Welcome) }
    }
    val flow = rememberOobeColorFlow { welcome.value.progress }
    val ready = !enteringApp && transition.currentState == page
    val buttonLayer = rememberGraphicsLayer()
    var buttonBounds by remember { mutableStateOf(Rect.Zero) }
    var viewportOrigin by remember { mutableStateOf(Offset.Zero) }
    val welcomeScroll = rememberScrollState()
    val termsScroll = rememberLazyListState()

    fun back() {
        if (enteringApp || transition.currentState != page) return
        when {
            page == OobePage.Complete -> page = OobePage.Terms
            page == OobePage.Terms -> page = OobePage.Welcome
            else -> onExit()
        }
    }
    if (!enteringApp) DisposableEffect(activity) {
        setBack(::back)
        onDispose { setBack(null) }
    }

    Box(
        Modifier.fillMaxSize().clipToBounds()
            .then(if (enteringApp) Modifier.oobeExit(appTransition) else Modifier)
            .onGloballyPositioned { viewportOrigin = it.positionInRoot() }
            .pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent() }
            },
    ) {
        val bounds = buttonBounds.translate(-viewportOrigin)
        if (page == OobePage.Welcome || transition.currentState == OobePage.Welcome) {
            OobeBackground(Modifier.fillMaxSize().oobeExit(welcome), flow) {
                OobeWelcomePage(
                    ready = ready && page == OobePage.Welcome,
                    scroll = welcomeScroll,
                    buttonLayer = buttonLayer,
                    onButtonPositioned = { if (ready || buttonBounds.isEmpty) buttonBounds = it },
                    onIntroReady = { prepareTerms = true },
                    onContinue = { page = OobePage.Terms },
                )
            }
        }
        val hidden = page == OobePage.Welcome && transition.currentState == OobePage.Welcome
        if (!hidden || prepareTerms) {
            // Draw once behind the opaque welcome screen so glass and text are ready before the reveal.
            var drawn by remember { mutableStateOf(false) }
            val destination = Modifier.fillMaxSize().layout { measurable, constraints ->
                val child = measurable.measure(constraints)
                layout(child.width, child.height) { if (!hidden || !drawn) child.place(0, 0) }
            }
            val reveal = if (hidden) Modifier.zIndex(-1f).clearAndSetSemantics {}.drawWithContent {
                drawContent()
                drawn = true
            } else Modifier.oobeReveal(buttonLayer, bounds, welcome)
            OobeBackground(destination.then(reveal), flow) {
                if (page != OobePage.Complete || transition.currentState != OobePage.Complete) {
                    Box(Modifier.fillMaxSize().graphicsLayer { translationX = -size.width * (position - 1f).coerceIn(0f, 1f) }) {
                        OobeTermsPage(
                            activity = activity,
                            portalAgreed = portalAgreed, onPortal = { if (ready && page == OobePage.Terms) portalAgreed = it },
                            onBack = ::back,
                            active = ready && page == OobePage.Terms,
                            scroll = termsScroll,
                            onContinue = { if (portalAgreed) page = OobePage.Complete },
                        )
                    }
                }
                if (page == OobePage.Complete || transition.currentState == OobePage.Complete) {
                    Box(Modifier.fillMaxSize().graphicsLayer {
                        translationX = size.width * (2f - position).coerceIn(0f, 1f)
                    }) {
                        OobeCompletePage(
                            enabled = ready && portalAgreed && page == OobePage.Complete,
                            buttonLayer = startButton, enteringApp = enteringApp,
                            onStart = { if (portalAgreed) onComplete(it.translate(-viewportOrigin)) },
                        )
                        if (!enteringApp) OobeBack(::back)
                    }
                }
            }
        }
    }
}

@Composable
private fun OobeBack(onBack: () -> Unit) {
    Box(
        Modifier.systemBarsPadding().padding(start = 16.dp, top = 8.dp)
            .size(48.dp).clickable(onClick = onBack),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = MiuixIcons.Symbol.Back.toImageVector(), contentDescription = "返回", tint = MiuixTheme.colorScheme.onSurface)
    }
}

@Composable
private fun OobeBackground(modifier: Modifier, flow: Modifier, content: @Composable () -> Unit) {
    val backdrop = rememberLayerBackdrop()
    Box(modifier) {
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop).then(flow))
        CompositionLocalProvider(
            LocalPageGlassBackdrop provides backdrop,
            content = content,
        )
    }
}

// Layout and agreement gating follow HyperCeiler's provision_terms_and_statement_layout.
@Composable
private fun OobeTermsPage(
    activity: Activity,
    portalAgreed: Boolean, onPortal: (Boolean) -> Unit,
    onBack: () -> Unit,
    active: Boolean,
    scroll: LazyListState,
    onContinue: () -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val listBackdrop = rememberLayerBackdrop()
    val colors = MiuixTheme.colorScheme
    val description = if (isSystemInDarkTheme()) Color(0x80FFFFFF) else Color(0x80000000)
    val link = TextLinkStyles(style = SpanStyle(color = colors.primary))
    fun open(url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
            .onFailure { Toast.makeText(activity, "无法打开链接", Toast.LENGTH_SHORT).show() }
    }
    Scaffold(modifier = Modifier.fillMaxSize(), containerColor = Color.Transparent, topBar = {
        PortalPageTopBar("协议与声明", onBack, listBackdrop, scroll, expandable = true, scrollBehavior = scrollBehavior)
    }) { innerPadding ->
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.fillMaxSize().layerBackdrop(listBackdrop)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = 12.dp, end = 12.dp,
                    top = innerPadding.calculateTopPadding() + 12.dp,
                    bottom = innerPadding.calculateBottomPadding() + 104.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    PortalPageCard(LocalPageGlassBackdrop.current, Modifier.fillMaxWidth(), PaddingValues(12.dp)) {
                        Text(
                            text = buildAnnotatedString {
                                append("请阅读并同意小米传送门")
                                withLink(LinkAnnotation.Clickable("agreement", link) { open("https://terms.miui.com/doc/taplus/${portalLocale()}.html") }) {
                                    append("《用户协议》")
                                }
                                append("与")
                                withLink(LinkAnnotation.Clickable("privacy", link) { open(portalPrivacyUrl()) }) {
                                    append("《隐私政策》")
                                }
                                append("。首次开通小米传送门将按原版流程启用长按抓取和复制文本触发，可在设置中关闭。")
                            },
                            fontSize = 13.8.sp, color = description,
                        )
                    }
                    Spacer(Modifier.height(8.7.dp))
                    AgreementRow("我已仔细阅读并同意小米传送门用户协议与隐私政策", portalAgreed, onPortal, description)
                }
            }
            OobeGlassAction(
                text = "同意并继续",
                enabled = active && portalAgreed,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp),
                onClick = onContinue,
            )
        }
    }
}

internal fun portalPrivacyUrl() = "https://privacy.mi.com/taplus/${portalLocale()}"

private fun portalLocale() = java.util.Locale.getDefault().let { "${it.language}_${it.country}" }

@Composable
private fun AgreementRow(label: String, checked: Boolean, update: (Boolean) -> Unit, color: Color) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = update)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(state = if (checked) ToggleableState.On else ToggleableState.Off, onClick = null)
        Text(label, modifier = Modifier.padding(start = 6.5.dp), fontSize = 13.8.sp, color = color)
    }
}

@Composable
private fun OobeCompletePage(enabled: Boolean, buttonLayer: GraphicsLayer, enteringApp: Boolean, onStart: (Rect) -> Unit) {
    var buttonBounds by remember { mutableStateOf(Rect.Zero) }
    Box(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 24.dp)) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(top = 64.dp, bottom = 124.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            ModuleIcon(stringResource(R.string.app_name), Modifier.size(90.dp))
            Spacer(Modifier.height(20.dp))
            OobeTitle()
            Spacer(Modifier.height(30.dp))
            Text(
                text = "设置完毕",
                color = MiuixTheme.colorScheme.onBackground.copy(alpha = 0.75f),
                fontSize = 24.sp, textAlign = TextAlign.Center,
            )
        }
        OobeGlassAction(
            text = "开始使用",
            enabled = enabled && buttonBounds.width > 0f && buttonBounds.height > 0f,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 44.dp)
                .onGloballyPositioned { buttonBounds = it.boundsInRoot() }
                .launchButton(buttonLayer, visible = !enteringApp, returning = false),
            onClick = { onStart(buttonBounds) },
        )
    }
}

private val CubicOut = Easing { t -> 1f - (1f - t) * (1f - t) * (1f - t) }

@Composable
private fun OobeWelcomePage(
    ready: Boolean,
    scroll: ScrollState,
    buttonLayer: GraphicsLayer,
    onButtonPositioned: (Rect) -> Unit,
    onIntroReady: () -> Unit,
    onContinue: () -> Unit,
) {
    // Re-entering from the guide should restore the finished logo, not replay the intro.
    val intro = remember { ready }
    val logoScale = remember { Animatable(if (intro) 0.5f else 1f) }
    val logoAlpha = remember { Animatable(if (intro) 0f else 1f) }
    val button = remember { Animatable(if (intro) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (!intro) return@LaunchedEffect
        launch {
            logoScale.animateTo(0.95f, tween(440, easing = Easing { sin(it * PI / 2).toFloat() }))
            logoScale.animateTo(1f, tween(700, easing = CubicOut))
            onIntroReady()
        }
        launch { logoAlpha.animateTo(1f, tween(300, delayMillis = 60, easing = LinearOutSlowInEasing)) }
        button.animateTo(1f, tween(450, delayMillis = 1340, easing = CubicOut))
    }
    val brand = Modifier.graphicsLayer {
        scaleX = logoScale.value
        scaleY = logoScale.value
        alpha = logoAlpha.value
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Keep the three weights bounded even in a short landscape window.
        val titleHeight = with(LocalDensity.current) { 45.28.sp.toDp() }
        val pageHeight = maxOf(maxHeight, 90.dp + (titleHeight + 112.dp) * 2.25f)
        Box(Modifier.fillMaxSize().verticalScroll(scroll, enabled = ready)) {
            Column(
                modifier = Modifier.fillMaxWidth().height(pageHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.weight(30f))
                ModuleIcon(stringResource(R.string.app_name), brand.size(90.dp))
                Box(Modifier.weight(40f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.padding(top = 20.dp).then(brand)) { OobeTitle() }
                    OobeGlassArrow(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(4.5.dp).size(70.dp)
                            .onGloballyPositioned { onButtonPositioned(Rect(it.positionInRoot(), it.size.toSize())) }
                            .graphicsLayer {
                                scaleX = 0.9f + button.value * 0.1f
                                scaleY = scaleX
                                alpha = button.value
                            }
                            .launchButton(buttonLayer, visible = ready, returning = !intro),
                        onClick = { if (ready && button.value > 0f) onContinue() },
                    ) {
                        val description = "下一步"
                        Canvas(Modifier.size(29.dp, 20.dp).semantics { contentDescription = description }) {
                            drawWelcomeArrow(1f)
                        }
                    }
                }
                Spacer(Modifier.weight(20f))
            }
        }
    }
}

private fun DrawScope.drawWelcomeArrow(alpha: Float) {
    val color = Color.White.copy(alpha = alpha)
    val stroke = size.height * 0.112f
    val tip = Offset(size.width * 0.93f, center.y)
    val tail = Offset(size.width * 0.07f, center.y)
    val head = size.height * 0.4f
    drawLine(color, tail, tip, stroke, StrokeCap.Round)
    drawLine(color, tip, tip - Offset(head, head), stroke, StrokeCap.Round)
    drawLine(color, tip, tip + Offset(-head, head), stroke, StrokeCap.Round)
}

@Composable
private fun OobeTitle() {
    Text(
        text = stringResource(R.string.app_name),
        color = if (isSystemInDarkTheme()) Color(0xFFD6D7FF) else Color(0xFF3936A5),
        fontSize = 36.sp,
        lineHeight = 45.28.sp,
        maxLines = 1,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun rememberOobeColorFlow(configuring: () -> Float): Modifier {
    val shader = rememberOobeShader()
    val dark = isSystemInDarkTheme()
    val flow = rememberInfiniteTransition(label = "oobe-color-flow")
    val time by flow.animateFloat(
        initialValue = 0f,
        targetValue = 120f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 120_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "oobe-color-flow-time",
    )
    val admissionTime = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        admissionTime.animateTo(
            targetValue = 1.6f,
            animationSpec = tween(durationMillis = 1_600, easing = LinearEasing),
        )
    }

    return Modifier.background(MiuixTheme.colorScheme.background).drawBehind {
        val opacity = if (dark) lerp(0.36f, 0.28f, configuring()) else lerp(1f, 0.82f, configuring())
        if (shader != null) {
            shader.invoke(this, max(time, admissionTime.value), opacity)
            return@drawBehind
        }
        drawOobeColorFlow(
            time = time,
            opacity = opacity,
            admissionTime = admissionTime.value,
        )
    }
}

private fun DrawScope.drawOobeColorFlow(
    time: Float,
    opacity: Float,
    admissionTime: Float,
) {
    val width = size.width
    val height = size.height
    val radius = max(width, height) * 0.82f
    val phase = time / 12f * (2f * PI.toFloat())
    val driftX = sin(phase.toDouble()).toFloat()
    val driftY = cos((phase * 0.73f).toDouble()).toFloat()
    val center = Offset(
        x = width * (0.38f + driftX * 0.16f),
        y = height * (0.4f + driftY * 0.12f),
    )
    val secondCenter = Offset(
        x = width * (0.7f - driftY * 0.14f),
        y = height * (0.55f + driftX * 0.13f),
    )
    val circleTime = admissionTime * 0.9f
    val maskTime = (circleTime - 0.3f).coerceIn(0f, 1f)
    val revealProgress = 1f - (1f - maskTime) * (1f - maskTime)

    val flowLayers: DrawScope.() -> Unit = {
        drawRect(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0f to OobeGlowRed.copy(alpha = 0.51f),
                    0.36f to OobeGlowMid.copy(alpha = 0.27f),
                    0.72f to OobeGlowBlue.copy(alpha = 0.2f),
                    1f to Color.Transparent,
                ),
                center = center,
                radius = radius,
            ),
            alpha = opacity,
        )
        drawRect(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0f to OobeGlowBlue.copy(alpha = 0.54f),
                    0.48f to OobeGlowMid.copy(alpha = 0.17f),
                    1f to Color.Transparent,
                ),
                center = secondCenter,
                radius = radius * 0.9f,
            ),
            alpha = opacity,
        )

        if (circleTime <= 1f) {
            val easedProgress = circleTime / (1.4f - circleTime * 0.4f)
            val outer = easedProgress.coerceIn(0.005f, 0.98f)
            val inner = (outer - 0.4f).coerceAtLeast(0f)
            val span = outer - inner
            drawRect(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0f to Color.Transparent,
                        (inner + span * 0.02f) to Color.Transparent,
                        (inner + span * 0.2f) to Color(0xFF803407).copy(alpha = 0.4f),
                        (inner + span * 0.48f) to Color(0xFF0018A7).copy(alpha = 0.38f),
                        (inner + span * 0.78f) to Color(0xFF80E7A7).copy(alpha = 0.51f),
                        outer to Color(0xFFFFE7A7).copy(alpha = 0.18f),
                        1f to Color.Transparent,
                    ),
                    center = Offset(width * 0.5f, height * 0.4f),
                    radius = radius,
                ),
                alpha = opacity,
            )
        }
    }

    if (revealProgress < 1f) {
        val revealRadius = max(width, height) * revealProgress.coerceAtLeast(0.001f)
        val origin = Offset(width * 0.5f, height * 0.4f)
        val reveal = Path().apply {
            addOval(
                Rect(
                    left = origin.x - revealRadius,
                    top = origin.y - revealRadius,
                    right = origin.x + revealRadius,
                    bottom = origin.y + revealRadius,
                ),
            )
        }
        clipPath(reveal) { flowLayers() }
    } else {
        flowLayers()
    }
}

private val OobeButtonColor = Color(0xFF30305D)

@Composable
private fun OobeGlassArrow(modifier: Modifier, onClick: () -> Unit, content: @Composable () -> Unit) {
    GlassIconButton(
        modifier = modifier,
        onClick = onClick,
        size = 70.dp,
        fill = OobeButtonColor,
        material = GlassMaterial(
            blurRadius = 14.dp,
            first = GlassColorLayer(color = OobeButtonColor.copy(alpha = 0.92f), mode = GlassColorBlendMode.SrcOver),
        ),
        stroke = GlassTabRowDefaults.stroke(),
        shadow = null,
        backdrop = LocalPageGlassBackdrop.current,
        style = GlassStyles.BionicMediumRegular,
        content = content,
    )
}

@Composable
private fun OobeGlassAction(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    backdrop: Backdrop? = LocalPageGlassBackdrop.current,
) {
    GlassDialogButton(
        modifier = modifier.widthIn(max = 360.dp).fillMaxWidth().glassPanel(
            backdrop = backdrop,
            shape = GlassShape(28.dp),
            style = GlassStyles.BionicMediumRegular,
            stroke = GlassTabRowDefaults.stroke(),
        ),
        enabled = enabled,
        onClick = onClick,
        role = GlassDialogButtonRole.Normal,
        cornerRadius = 28.dp,
        minHeight = 56.dp,
    ) {
        Text(text = text, style = MiuixTheme.textStyles.button, color = LocalContentColor.current)
    }
}
