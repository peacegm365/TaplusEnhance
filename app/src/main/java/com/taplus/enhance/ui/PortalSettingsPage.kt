package com.taplus.enhance.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import top.yukonga.miuix.kmp.anim.folmeSpring
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Toast
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taplus.enhance.compose.ComposeOwners
import com.taplus.enhance.compose.forModuleCompose
import com.taplus.enhance.runtime.Runtime
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.blur.*
import com.taplus.enhance.R
import com.taplus.enhance.compose.PortalTheme
import com.taplus.enhance.browser.BrowserRouting
import com.taplus.enhance.config.Config
import com.taplus.enhance.config.PortalSettings as Pref
import com.taplus.enhance.config.SwitchMeta
import com.taplus.enhance.copydirect.CopyDirectCatalog
import com.taplus.enhance.copydirect.RuleFormat
import com.taplus.enhance.hooks.AesHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.*
import org.json.JSONArray
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.glass.glassShadow
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Android
import top.yukonga.miuix.kmp.icon.symbol.CheckmarkWithCircleBottom
import top.yukonga.miuix.kmp.icon.symbol.Error1
import top.yukonga.miuix.kmp.icon.symbol.Keyboard
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.PhoneBackupRestore
import top.yukonga.miuix.kmp.icon.symbol.Security2
import top.yukonga.miuix.kmp.icon.symbol.Tags
import top.yukonga.miuix.kmp.icon.symbol.Settings as SettingsIcon
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack
import top.yukonga.miuix.kmp.nav.transition.NavTransition
import top.yukonga.miuix.kmp.nav.transition.NavTransitions
import kotlin.math.nextDown
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal class PortalSettingsPage(private val activity: Activity) : android.content.ContextWrapper(activity.forModuleCompose()) {
    private val owners = ComposeOwners()
    private val decor = activity.window.decorView as ViewGroup
    private val children = (0 until decor.childCount).map { decor.getChildAt(it) to decor.getChildAt(it).visibility }
    private val ownerTag = androidx.lifecycle.runtime.R.id.view_tree_lifecycle_owner
    private val previousOwner = decor.getTag(ownerTag)
    private var compose: ComposeView? = null
    private var health by mutableStateOf<AesHealth.Status?>(null)
    private var systemAddon by mutableStateOf(false)
    private var lspVersion by mutableStateOf<String?>(null)
    private var resumed by mutableStateOf(false)
    private var revision by mutableIntStateOf(0)
    private var catalog by mutableStateOf<CopyDirectCatalog.Snapshot?>(null)
    private val rulePage = lazy { CustomRulesPage(activity) }
    private val gestureKeys = setOf(Config.SUPPRESS_APP_HOLD)
    private val captureKeys = setOf(Config.SCREEN_HOLD, Config.PP_OCR, Config.SINGLE_HAN)

    private var navigateBack: (() -> Unit)? = null
    private var dialogBack: (() -> Unit)? = null
    fun back() {
        dialogBack?.let { dialogBack = null; it(); return }
        navigateBack?.invoke() ?: activity.finish()
    }

    fun mount() {
        owners.create()
        owners.moveTo(Lifecycle.State.CREATED)
        decor.setViewTreeLifecycleOwner(owners)
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        val bars = WindowCompat.getInsetsController(window, decor)
        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owners)
            setViewTreeViewModelStoreOwner(owners)
            setViewTreeSavedStateRegistryOwner(owners)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                PortalTheme {
                    val dark = isSystemInDarkTheme()
                    SideEffect {
                        bars.isAppearanceLightStatusBars = !dark
                        bars.isAppearanceLightNavigationBars = !dark
                    }
                    PortalContent()
                }
            }
        }
        compose = view
        children.forEach { (child, _) -> child.visibility = View.INVISIBLE }
        decor.addView(view, ViewGroup.LayoutParams(-1, -1))
        view.requestApplyInsets()
    }

    fun moveTo(state: Lifecycle.State) {
        owners.moveTo(state)
        resumed = state == Lifecycle.State.RESUMED
    }

    @Composable private fun PortalContent() {
        DisposableEffect(activity) {
            val callback = if (Build.VERSION.SDK_INT >= 33) {
                android.window.OnBackInvokedCallback { this@PortalSettingsPage.back() }.also {
                    activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, it)
                }
            } else null
            onDispose {
                if (Build.VERSION.SDK_INT >= 33 && callback != null)
                    activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
            }
        }
        AboutNavigation(activity) {
            Shell()
        }
    }

    private fun observeStatus(): () -> Unit {
        revision++
        systemAddon = Config.addonAvailable()
        lspVersion = runCatching {
            Runtime.api?.takeIf { it.frameworkName.equals("LSPosed", true) }?.let {
                "${it.frameworkVersion}(${it.frameworkVersionCode})"
            }
        }.getOrNull()
        return AesHealth.observe(activity) { health = it }
    }

    fun onFileResult(request: Int, result: Int, data: Intent?): Boolean {
        if (request != CustomRulesPage.IMPORT && request != CustomRulesPage.EXPORT) return false
        rulePage.value.onFileResult(request, result, data)
        return true
    }

    fun dispose() {
        if (rulePage.isInitialized()) rulePage.value.dispose()
        compose?.let { it.disposeComposition(); decor.removeView(it) }
        if (decor.getTag(ownerTag) === owners) decor.setTag(ownerTag, previousOwner)
        children.forEach { (child, visibility) -> child.visibility = visibility }
        owners.destroy()
    }

    private fun save(key: String, value: Any) {
        if (!runCatching { Pref.write(activity, key, value.toString()) }.getOrDefault(false)) {
            Toast.makeText(activity, "保存失败", Toast.LENGTH_SHORT).show()
        }
        revision++
    }

    @Serializable
    private sealed interface Route : NavKey {
        @Serializable data object Main : Route
        @Serializable data class Detail(val name: String) : Route
    }

    @Composable private fun Shell() {
        val backStack = rememberNavBackStack<Route>(Route.Main)
        var replay by rememberSaveable { mutableStateOf(false) }
        val pager = rememberPagerState(pageCount = { 2 })
        val scope = rememberCoroutineScope()
        val back: () -> Unit = {
            when {
                backStack.size > 1 -> backStack.removeLastOrNull()
                pager.currentPage != 0 -> scope.launch { pager.animateScrollToPage(0, animationSpec = PagerNavigationSpringSpec) }
                else -> activity.finish()
            }
        }
        PortalOnboarding(
            activity = activity,
            resumed = resumed,
            replay = replay,
            onExit = { if (replay) replay = false else activity.finish() },
            onStarted = {
                while (backStack.size > 1) backStack.removeLastOrNull()
                pager.requestScrollToPage(0)
                replay = false
            },
            setBack = { navigateBack = it },
        ) {
            LaunchedEffect(Unit) {
                if (activity.intent.getBooleanExtra(com.taplus.enhance.update.UpdateMonitor.EXTRA_PAGE, false)) {
                    activity.intent.removeExtra(com.taplus.enhance.update.UpdateMonitor.EXTRA_PAGE)
                    backStack.add(Route.Detail("检查更新"))
                }
            }
            DisposableEffect(activity) {
                val proxy = AesHealth.connect(activity)
                onDispose {
                    proxy?.let { runCatching { it.javaClass.getMethod("notifyActivityDestroy").invoke(it) } }
                }
            }
            LaunchedEffect(Unit) {
                catalog = withContext(Dispatchers.IO) { CopyDirectCatalog.read(activity.applicationContext) }
            }
            if (resumed) DisposableEffect(Unit) {
                val unsubscribe = observeStatus()
                onDispose { unsubscribe() }
            }
            DisposableEffect(backStack, pager) {
                navigateBack = back
                onDispose { navigateBack = null }
            }
            val open: (String) -> Unit = { name ->
                val route = Route.Detail(name)
                if (route !in backStack) backStack.add(route)
            }
            // NavDisplay includes the depth boundary. Drop the covered page only once the slide finishes.
            val transition = remember {
                object : NavTransition by NavTransitions.MiuixDefault {
                    override val opaqueDepth = 1f.nextDown()
                }
            }
            NavDisplay(backStack = backStack, transition = transition, onBack = back) {
                entry<Route.Main> { MainTabs(open, pager) }
                entry<Route.Detail> { Detail(it.name, back, open) { replay = true } }
            }
        }
    }

    @Composable private fun MainTabs(open: (String) -> Unit, pager: androidx.compose.foundation.pager.PagerState) {
        val scope = rememberCoroutineScope()
        val items = remember { listOf(
            GlassNavigationItem(MiuixIcons.Symbol.HomeScreen.toImageVector(), "主页", "主页"),
            GlassNavigationItem(MiuixIcons.Symbol.SettingsIcon.toImageVector(), "设置", "设置"),
        ) }
        val homeBackdrop = rememberLayerBackdrop()
        val settingsBackdrop = rememberLayerBackdrop()
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { index ->
                if (index == 0) Home(homeBackdrop) else Categories(open, settingsBackdrop)
            }
            GlassNavigationBar(items = items, selectedIndex = pager.targetPage,
                onSelect = { target -> if (pager.targetPage != target) scope.launch {
                    pager.animateScrollToPage(target, animationSpec = PagerNavigationSpringSpec)
                } }, backdrop = if (pager.targetPage == 0) homeBackdrop else settingsBackdrop,
                modifier = Modifier.align(Alignment.BottomCenter).width(184.dp),
                style = GlassDefaults.style(isSystemInDarkTheme()), defaultWindowInsetsPadding = true)
        }
    }

    private val pageLayer = staticCompositionLocalOf<LayerBackdrop?> { null }

    @Composable private fun Page(
        title: String,
        back: (() -> Unit)? = null,
        actions: @Composable (Float) -> Unit = {},
        backdrop: LayerBackdrop? = null,
        listContent: (@Composable (PaddingValues, LazyListState, ScrollBehavior) -> Unit)? = null,
        overlay: @Composable () -> Unit = {},
        content: LazyListScope.() -> Unit,
    ) {
        val surface = MiuixTheme.colorScheme.surface
        val layer = backdrop ?: rememberLayerBackdrop(backgroundColor = surface)
        val scroll = MiuixScrollBehavior()
        val list = rememberLazyListState()
        Scaffold(modifier = Modifier.fillMaxSize(), containerColor = surface,
            topBar = {
                PortalPageTopBar(
                    title = title,
                    onBack = back ?: this@PortalSettingsPage::back,
                    backdrop = layer,
                    listState = list,
                    expandable = true,
                    actions = actions,
                    scrollBehavior = scroll,
                )
            }) { padding ->
            CompositionLocalProvider(pageLayer provides layer) {
                if (listContent != null) listContent(padding, list, scroll)
                else LazyColumn(Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection)
                    .layerBackdrop(layer).background(MiuixTheme.colorScheme.surface), state = list,
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = padding.calculateTopPadding() + 12.dp,
                        bottom = padding.calculateBottomPadding() + if (back == null) 96.dp else 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
                overlay()
            }
        }
    }

    @Composable private fun Home(backdrop: LayerBackdrop) {
        val status = health?.let { if (systemAddon) it.copy(clientLoaded = true) else it }
        val version = remember { runCatching { packageManager.getPackageInfo(Config.HOST, 0).versionName }.getOrNull() }
        val rom = remember { runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "ro.mi.os.version.incremental") as String }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.DISPLAY }
        val dark = isSystemInDarkTheme()
        val colors = MiuixTheme.colorScheme
        Page("传送门增强", backdrop = backdrop) {
            item {
                val connected = status?.connected == true
                val checking = status == null
                val cardColor = when {
                    checking -> colors.surfaceContainer
                    connected && dark -> Color(0xFF1A3825)
                    connected -> Color(0xFFDFFAE4)
                    dark -> Color(0xFF381A1A)
                    else -> Color(0xFFFFE4E4)
                }
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.defaultColors(
                    color = cardColor, contentColor = colors.onSurfaceContainer,
                )) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                        if (!checking) Icon(
                            imageVector = if (connected) homeIcon(R.drawable.ic_status_connected)
                                ?: MiuixIcons.Symbol.CheckmarkWithCircleBottom.toImageVector()
                            else homeIcon(R.drawable.ic_status_disconnected) ?: MiuixIcons.Symbol.Error1.toImageVector(),
                            contentDescription = null,
                            modifier = Modifier.align(Alignment.BottomEnd).offset(27.dp, 31.dp).size(110.dp),
                            tint = if (connected) Color(0xFF36D167) else Color(0xFFF04444),
                        )
                        Column(Modifier.padding(16.dp, 14.dp, 84.dp, 14.dp)) {
                            Text(when {
                                checking -> "正在检测连接"
                                connected -> "运行正常"
                                else -> "组件未连接"
                            }, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(1.dp))
                            Text(com.taplus.enhance.BuildConfig.VERSION_NAME, fontSize = 15.sp)
                        }
                    }
                }
            }
            item { Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    InfoText(homeIcon(R.drawable.ic_aes) ?: MiuixIcons.Symbol.Keyboard.toImageVector(),
                        "AES 服务", connectionLabel(status?.serviceConnected, status?.serviceVersion))
                    InfoText(MiuixIcons.Symbol.Security2.toImageVector(), "附加模块", connectionLabel(status?.clientLoaded, status?.clientVersion))
                    InfoText(homeIcon(R.drawable.ic_lsposed) ?: MiuixIcons.Symbol.Link.toImageVector(),
                        "LSPosed 版本", lspVersion ?: "未检测到", 0.dp)
                }
            } }
            item { Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    InfoText(MiuixIcons.Symbol.PhoneBackupRestore.toImageVector(), "系统版本", rom)
                    InfoText(homeIcon(R.drawable.ic_android) ?: MiuixIcons.Symbol.Android.toImageVector(),
                        "Android 版本", "${Build.VERSION.RELEASE}  ·  API ${Build.VERSION.SDK_INT}")
                    InfoText(MiuixIcons.Symbol.Tags.toImageVector(), "传送门版本", version ?: "未检测到", 0.dp)
                }
            } }
        }
    }

    private fun connectionLabel(connected: Boolean?, version: String?) = when (connected) {
        true -> version ?: "版本未知"
        false -> "未连接"
        null -> "检测中"
    }

    @Composable private fun homeIcon(id: Int): ImageVector? = remember(id) {
        try {
            if (resources.getResourcePackageName(id) == Config.MODULE) ImageVector.vectorResource(null, resources, id)
            else null
        } catch (_: Exception) {
            null
        }
    }

    @Composable private fun InfoText(icon: ImageVector, title: String, content: String, bottom: androidx.compose.ui.unit.Dp = 24.dp) {
        Row(Modifier.fillMaxWidth().padding(bottom = bottom), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, modifier = Modifier.padding(end = 12.dp).size(24.dp))
            Column {
                Text(title, fontSize = MiuixTheme.textStyles.headline1.fontSize, fontWeight = FontWeight.Medium)
                Text(content, fontSize = MiuixTheme.textStyles.body2.fontSize, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }

    @Composable private fun Categories(open: (String) -> Unit, backdrop: LayerBackdrop) {
        Page("设置", backdrop = backdrop) {
            item { AppCard(Modifier.fillMaxWidth()) {
                ArrowPreference(title = "传送门功能", summary = "长按抓取、拖拽与识别", onClick = { open("传送门功能") })
                ArrowPreference(title = "应用黑名单",
                    enabled = remember(revision) { Pref.enabled(activity, Pref.ENABLE) },
                    onClick = {
                        activity.startActivity(Intent().setClassName(activity,
                            "com.miui.contentextension.setting.whitelist.BlacklistSettingActivity"))
                    })
                SystemToggle("复制文本触发", Pref.CLIP)
                val clipEnabled = remember(revision) { Pref.enabled(activity, Pref.CLIP) }
                AnimatedVisibility(
                    visible = clipEnabled,
                    enter = expandVertically(folmeSpring(0.9f, 0.38f), expandFrom = Alignment.Top),
                    exit = shrinkVertically(folmeSpring(0.9f, 0.38f), shrinkTowards = Alignment.Top),
                ) {
                    Column {
                        Toggle(Config.EDIT_CLIPBOARD)
                        ArrowPreference(title = "复制直达", summary = "应用直达与链接识别", onClick = { open("复制直达") })
                    }
                }
                ArrowPreference(title = "高级设置", summary = "任务保活、呼出限制与隐私", onClick = { open("高级设置") })
                ArrowPreference(title = "关于", onClick = { open("关于") })
            } }
        }
    }

    @Composable private fun Toggle(meta: SwitchMeta): Boolean {
        val checked = remember(revision, meta.key) { Config.globalString(this, meta.key)?.toBooleanStrictOrNull() ?: meta.default }
        val enabled = meta !in Pref.addon || systemAddon || health?.clientLoaded == true
        val title = if (meta == Config.APP_HOLD) "屏蔽手势（提前拦截）" else meta.title
        SwitchPreference(title = title, summary = meta.summary, enabled = enabled, checked = checked, onCheckedChange = { save(meta.key, it) })
        return checked
    }

    @Composable private fun SystemToggle(title: String, key: String) {
        val checked = remember(revision, key) { Pref.enabled(activity, key) }
        SwitchPreference(title = title, checked = checked, onCheckedChange = { save(key, it) })
    }

    @Composable private fun Choice(title: String, key: String, options: List<Int>, current: Int, label: (Int) -> String = { "$it ms" }) {
        GlassDropdownPreference(title = title, items = options.map(label), backdrop = pageLayer.current,
            selectedIndex = options.indexOf(current).coerceAtLeast(0), showValue = true,
            onSelectedIndexChange = { save(key, options[it]) })
    }

    @Composable private fun IntervalChoice(title: String, key: String) {
        val interval = remember(revision, key) { Config.pressInterval(this@PortalSettingsPage, key) }
        Choice(title, key, Config.DOUBLE_PRESS_CHOICES, interval)
    }

    @Composable private fun MouseButtonChoice(key: String) {
        val button = remember(revision, key) { Config.mouseButton(this@PortalSettingsPage, key) }
        Choice("鼠标按键", key, Config.MOUSE_BUTTONS, button) {
            when (it) {
                MotionEvent.BUTTON_PRIMARY -> "左键长按"
                MotionEvent.BUTTON_TERTIARY -> "中键长按"
                else -> "右键长按"
            }
        }
    }

    @Composable private fun GestureSettings(back: () -> Unit) {
        var selected by rememberSaveable { mutableIntStateOf(0) }
        val modes = remember(revision) { Config.captureModes(this@PortalSettingsPage) }
        val twoFinger = modes and Config.TWO_HOLD != 0
        val taps = modes and Config.TAPS
        val gestures = remember(modes) {
            fun option(flag: Int, label: String): DropdownItem {
                val checked = modes and flag != 0
                val group = if (flag and Config.HOLDS != 0) Config.HOLDS else Config.TAPS
                return DropdownItem(text = label, selected = checked, onClick = {
                    save(Pref.MODE, if (checked) modes xor flag else (modes and group.inv()) or flag)
                })
            }
            DropdownEntry(items = listOf(
                option(Config.SINGLE_HOLD, "单指长按"), option(Config.TWO_HOLD, "双指长按"),
                option(Config.DOUBLE_TAP, "双击"), option(Config.TRIPLE_TAP, "三击"),
                DropdownItem(text = "无", selected = modes == 0, onClick = { save(Pref.MODE, 0) }),
            ))
        }
        Page("传送门功能", back) {
            item(key = "demo") {
                key(modes) { FeatureDemo("传送门功能", modes) }
            }
            item(key = "tabs") {
                // The row is inside the page recording: use a surface sample, not the row itself.
                val surface = MiuixTheme.colorScheme.surface
                val backdrop = remember(surface) { GestureTabBackdrop(surface) }
                GlassSegmentedTabRow(
                    tabs = listOf("长按抓取", "长按拖拽", "附加模块"),
                    selectedIndex = selected,
                    onSelect = { selected = it },
                    backdrop = backdrop,
                    style = GlassDefaults.style(isSystemInDarkTheme()),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item(key = "settings") {
                AppCard(Modifier.fillMaxWidth().animateContentSize()) {
                    if (selected == 0) {
                        SystemToggle("传送门", Pref.ENABLE)
                        GlassDropdownPreference(title = "操作方式", entries = listOf(gestures),
                            backdrop = pageLayer.current, collapseOnSelection = false)
                        MouseButtonChoice(Config.CAPTURE_MOUSE_BUTTON)
                        if (twoFinger) {
                            Config.SWITCHES.filter { it.key in gestureKeys }.forEach { Toggle(it) }
                            IntervalChoice("双指按下间隔", Config.DOUBLE_PRESS_INTERVAL)
                        }
                        if (taps != 0) {
                            IntervalChoice(if (taps == Config.DOUBLE_TAP) "双击间隔" else "三击间隔", Config.TAP_INTERVAL)
                        }
                        val delay = remember(revision) { Config.nativeHoldDelay(this@PortalSettingsPage) }
                        Choice("普通抓取长按时间", Config.NATIVE_HOLD_DELAY, Config.NATIVE_HOLD_CHOICES, delay)
                        Config.SWITCHES.filter { it.key in captureKeys }.forEach { meta ->
                            val checked = Toggle(meta)
                            if (meta.key == Config.SCREEN_HOLD && checked) {
                                val extra = remember(revision) { Config.forceHoldExtra(this@PortalSettingsPage) }
                                Choice("强制抓取额外等待", Config.FORCE_HOLD_EXTRA, Config.FORCE_HOLD_EXTRA_CHOICES, extra) { "+$it ms" }
                            }
                        }
                        ArrowPreference(title = "无障碍文字抓取", onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
                    } else if (selected == 1) {
                        Toggle(SwitchMeta(Config.LONG_PRESS_DRAG, "长按拖拽", "与单指抓取互斥；鼠标按键相同时优先拖拽", false))
                        MouseButtonChoice(Config.DRAG_MOUSE_BUTTON)
                        val delay = remember(revision) { Config.dragHoldDelay(this@PortalSettingsPage) }
                        Choice("长按拖拽抓取时间", Config.DRAG_HOLD_DELAY, Config.NATIVE_HOLD_CHOICES, delay)
                    } else {
                        Pref.addon.forEach {
                            if (twoFinger || it != Config.APP_HOLD) Toggle(it)
                        }
                    }
                }
            }
        }
    }

    @Composable private fun CopyDirect(route: String, back: () -> Unit, open: (String) -> Unit) {
        val editor = rulePage.value
        val snapshot = catalog
        val customRows = editor.rules
        val sections = snapshot?.sections.orEmpty()
        val section = sections.firstOrNull { route == "copy:${it.key}" && it.opensPage }
            ?: sections.firstOrNull { route == "copy:${it.key}" }
        val customPageKey = route.takeIf { it.startsWith("custom:") }?.removePrefix("custom:")
        val pageKey = section?.key ?: customPageKey
        val pageRules = remember(customRows, pageKey) { customRows.filter { it.pageId == pageKey } }
        val repositoryRoute = route == "规则仓库"
        val customRulesRoute = route == "自定义规则"
        var menuOpen by remember { mutableStateOf(false) }
        var menuGrouped by remember { mutableStateOf(false) }
        var editorTarget by remember { mutableStateOf<Pair<RuleFormat.Entry?, Boolean>?>(null) }
        var deleteTarget by remember { mutableStateOf<RuleFormat.Entry?>(null) }
        var exportFile by remember { mutableStateOf<Boolean?>(null) }
        var mirrorEdit by remember { mutableStateOf(false) }
        val closeDialogs = { editorTarget = null; deleteTarget = null; exportFile = null; mirrorEdit = false; Unit }
        val dialogOpen = editorTarget != null || deleteTarget != null || exportFile != null || mirrorEdit

        if (menuOpen || dialogOpen) DisposableEffect(menuOpen) {
            dialogBack = if (menuOpen) ({ menuOpen = false }) else closeDialogs
            onDispose { dialogBack = null }
        }
        LaunchedEffect(route) {
            closeDialogs()
            editor.refresh()
            if (route == "规则仓库") {
                editor.refreshMirror()
                editor.loadRepository()
            }
        }
        val layer = rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
        val anchor = if (customRulesRoute) rememberGlassPopupAnchor() else null
        val title = section?.title ?: pageKey ?: route
        Box(Modifier.fillMaxSize()) {
            Page(title, back, backdrop = layer, actions = { alpha ->
                if (customRulesRoute || repositoryRoute) {
                    val size = GlassTopAppBarDefaults.ButtonSize
                    val grouped = alpha > 0f
                    val group = if (grouped && anchor != null) Modifier.glassPopupAnchor(anchor, size / 2, floating = true)
                        else Modifier
                    Box(group) {
                        if (grouped) {
                            val shape = GlassShape(size / 2)
                            // Only the glass mask belongs inside the bounded layer, not the outer shadow.
                            Box(Modifier.matchParentSize().glassShadow(shape, alpha = alpha).graphicsLayer {
                                compositingStrategy = CompositingStrategy.Offscreen
                            }.glassPanel(
                                backdrop = layer, shape = shape, alpha = alpha, shadow = null,
                                style = GlassDefaults.style(isSystemInDarkTheme()), shading = false,
                                material = GlassTopAppBarDefaults.buttonMaterial(), stroke = GlassTopAppBarDefaults.buttonStroke(),
                            ))
                        }
                        Row {
                            if (repositoryRoute) {
                                IconButton(onClick = { mirrorEdit = true }, modifier = Modifier.size(size)) {
                                    Icon(MiuixIcons.Symbol.SettingsIcon.toImageVector(), "镜像设置", Modifier.size(24.dp),
                                        tint = MiuixTheme.colorScheme.onSurface)
                                }
                                IconButton(onClick = { editor.openRepoSite() }, modifier = Modifier.size(size)) {
                                    Icon(MiuixIcons.Symbol.Link.toImageVector(), "打开仓库链接", Modifier.size(24.dp),
                                        tint = MiuixTheme.colorScheme.onSurface)
                                }
                            } else if (anchor != null) {
                                IconButton(onClick = { open("规则仓库") }, modifier = Modifier.size(size)) {
                                    Icon(MiuixIcons.Symbol.Download.toImageVector(), "规则仓库", Modifier.size(24.dp),
                                        tint = MiuixTheme.colorScheme.onSurface)
                                }
                                val button = Modifier.size(size)
                                val icon = Modifier.size(24.dp)
                                IconButton(
                                    onClick = { menuGrouped = grouped; menuOpen = true },
                                    modifier = if (grouped) button else button.glassPopupAnchor(anchor, size / 2, floating = false),
                                ) {
                                    Icon(MiuixIcons.Symbol.Add.toImageVector(), "规则操作",
                                        if (grouped) icon else icon.glassPopupAnchorContent(anchor),
                                        tint = MiuixTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
            }, listContent = if (repositoryRoute) ({ padding, list, scroll ->
                RuleRepoList(editor.repository, editor.rules, editor.loading, editor.refreshing, editor.failure,
                    onRefresh = { editor.loadRepository(manual = true) },
                    onDetails = { entry -> editorTarget = entry to true },
                    onInstall = { entry -> editor.install(entry) },
                    padding = padding, listState = list, scroll = scroll, backdrop = layer)
            }) else null, overlay = {
                editorTarget?.let { (row, readOnly) ->
                    CopyRuleEditorDialog(
                        activity = activity, existing = row, readOnly = readOnly,
                        onDismiss = { editorTarget = null },
                        onSave = { editor.saveRule(it) },
                        onDelete = if (row != null && !readOnly) ({
                            editorTarget = null; deleteTarget = row
                        }) else null,
                    )
                }
                deleteTarget?.let { row ->
                    CopyDeleteDialog(onDismiss = { deleteTarget = null }, onConfirm = { editor.delete(row) })
                }
                exportFile?.let { toFile ->
                    CopyExportDialog(rows = editor.rules, onDismiss = { exportFile = null },
                        onConfirm = { rows ->
                            if (toFile) editor.beginExportFile(rows) else editor.exportClipboard(rows)
                        })
                }
                if (mirrorEdit) CopyMirrorDialog(
                    initialUrl = editor.mirrorUrl, initialEnabled = editor.mirrorEnabled,
                    onDismiss = { mirrorEdit = false }, onSave = editor::saveMirror,
                )
            }) {
                if (route == "复制直达") {
                    item { CopyDirectRows(snapshot, editor, open) }
                } else if (customRulesRoute) {
                    if (editor.failure != null) item {
                        ArrowPreference(title = "重试", summary = editor.failure.orEmpty(), onClick = editor::refresh)
                    }
                    if (editor.rules.isEmpty()) item {
                        Box(Modifier.fillMaxWidth().padding(top = 72.dp), contentAlignment = Alignment.Center) {
                            Text("暂无自定义规则", fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface)
                        }
                    }
                    items(editor.rules, key = { it.id }) { entry ->
                        RuleCard(entry, "编辑", { editorTarget = entry to false },
                            onToggle = { on -> editor.toggle(entry, on) },
                            action = "删除", onAction = { deleteTarget = entry })
                    }
                } else {
                    val category = section
                    if (category != null) item {
                        AppCard(Modifier.fillMaxWidth()) {
                            RuleToggle(category.title, category.key, category.summary)
                        }
                    }
                    val apps = snapshot?.rules.orEmpty().filter {
                        it.section == pageKey && !it.onSecondary && it.key.isNotEmpty()
                    }.distinctBy { it.key }
                    if (apps.isNotEmpty()) {
                        item { CopyGroupTitle("支持打开的应用") }
                        item { AppCard(Modifier.fillMaxWidth()) {
                            apps.forEach { rule -> RuleToggle(rule.name, rule.key, null) }
                        } }
                    }
                    if (pageRules.isNotEmpty()) {
                        if (category != null) item { CopyGroupTitle("自定义规则") }
                        item { AppCard(Modifier.fillMaxWidth()) {
                            pageRules.forEach { row -> CustomRuleToggle(row, editor) }
                        } }
                    }
                    if (category == null && pageRules.isEmpty()) item {
                        Text("此页面没有可配置的规则", Modifier.padding(16.dp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
            }

            // Keep the menu outside the recorded layer, including during Miuix's exit transition.
            if (anchor != null) {
                fun export(toFile: Boolean) {
                    if (editor.rules.isEmpty()) Toast.makeText(activity, "没有可导出的规则", Toast.LENGTH_SHORT).show()
                    else exportFile = toFile
                }
                GlassIconDropdownMenu(
                    show = menuOpen, onDismissRequest = { menuOpen = false },
                    anchor = anchor, backdrop = layer,
                    anchorContent = {
                        Row {
                            val inset = if (menuGrouped) (GlassTopAppBarDefaults.ButtonSize - 24.dp) / 2 else 0.dp
                            if (menuGrouped) {
                                Icon(MiuixIcons.Symbol.Download.toImageVector(), null, Modifier.padding(inset).size(24.dp),
                                    tint = MiuixTheme.colorScheme.onSurface)
                            }
                            Icon(MiuixIcons.Symbol.Add.toImageVector(), null, Modifier.padding(inset).size(24.dp),
                                tint = MiuixTheme.colorScheme.onSurface)
                        }
                    },
                    entries = listOf(DropdownEntry(items = listOf(
                        DropdownItem(text = "添加规则", onClick = { editorTarget = null to false }),
                        DropdownItem(text = "从剪贴板导入", onClick = { editor.importClipboard() }),
                        DropdownItem(text = "导入本地 JSON", onClick = { editor.importFile() }),
                        DropdownItem(text = "导出到剪贴板", onClick = { export(false) }),
                        DropdownItem(text = "导出为本地 JSON", onClick = { export(true) }),
                    ))),
                )
            }
        }
    }

    @Composable private fun CopyDirectRows(
        snapshot: CopyDirectCatalog.Snapshot?, editor: CustomRulesPage, open: (String) -> Unit,
    ) {
        val sections = snapshot?.sections.orEmpty()
        val rows = linkedMapOf<String, @Composable () -> Unit>()
        fun page(key: String, title: String, route: String) {
            rows[key] = { ArrowPreference(title = title, onClick = { open(route) }) }
        }
        page("taplus_custom_rules_entry", "自定义规则", "自定义规则")
        sections.filter { it.opensPage }.forEach { page("taplus_cd_cat_${it.key}", it.title, "copy:${it.key}") }
        val builtIn = sections.map { it.key }.toSet()
        editor.rules.map { it.pageId }.distinct().filter { it.isNotEmpty() && it !in builtIn }.forEach {
            page("taplus_cd_custom_page_$it", it, "custom:$it")
        }
        val pages = rows.keys.toSet()
        sections.filterNot { it.opensPage }.forEach { section ->
            rows["taplus_cd_sw_${section.key}"] = {
                if (section.key == BrowserRouting.WEBSITE_ENABLED) BrowserPreference(section.title)
                else RuleToggle(section.title, section.key, section.summary)
            }
        }
        snapshot?.rules.orEmpty().filter { it.onSecondary && it.key.isNotEmpty() }.distinctBy { it.key }.forEach { rule ->
            rows["taplus_cd_app_${rule.key}"] = { RuleToggle(rule.name, rule.key) }
        }
        editor.rules.filter { it.pageId.isEmpty() && it.switchTitle.isNotEmpty() }.forEach { row ->
            rows["taplus_custom_rule_${row.id}"] = { CustomRuleToggle(row, editor) }
        }
        val prefs = remember { activity.getSharedPreferences("taplus_copy_direct_order", Context.MODE_PRIVATE) }
        val keys = rows.keys.toList()
        var order by remember(keys) {
            val saved = runCatching { JSONArray(prefs.getString("rows", "[]")) }.getOrDefault(JSONArray())
            val list = List(saved.length()) { saved.optString(it) }.distinct().filter { it in rows }.toMutableList()
            keys.filterNot(list::contains).forEach { key ->
                val index = when {
                    key == "taplus_custom_rules_entry" -> 0
                    key in pages -> list.indexOfLast { it in pages } + 1
                    else -> list.size
                }
                list.add(index, key)
            }
            mutableStateOf(list.toList())
        }
        val bounds = remember(keys) { mutableMapOf<String, ClosedFloatingPointRange<Float>>() }
        var dragging by remember(keys) { mutableStateOf<String?>(null) }
        var offset by remember { mutableFloatStateOf(0f) }
        val haptics = LocalHapticFeedback.current
        AppCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().pointerInput(order) {
                var start = 0f
                fun rowAt(y: Float) = bounds.entries.firstOrNull { y in it.value }?.key
                detectDragGesturesAfterLongPress(
                    onDragStart = { point ->
                        start = point.y
                        offset = 0f
                        dragging = rowAt(start)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onDragCancel = { dragging = null },
                    onDragEnd = {
                        val source = dragging
                        dragging = null
                        val target = rowAt(start + offset)
                        if (source != null && target != null && source != target) {
                            val moved = order.toMutableList()
                            moved.remove(source)
                            moved.add(order.indexOf(target), source)
                            order = moved
                            prefs.edit().putString("rows", JSONArray(moved).toString()).apply()
                        }
                    },
                ) { change, delta ->
                    change.consume()
                    offset += delta.y
                }
            }) {
                order.forEach { id -> key(id) {
                    val active = dragging == id
                    Box(Modifier.fillMaxWidth().onPlaced {
                        val top = it.positionInParent().y
                        bounds[id] = top..(top + it.size.height)
                    }.zIndex(if (active) 1f else 0f).graphicsLayer {
                        translationY = if (active) offset else 0f
                        alpha = if (active) 0.65f else 1f
                    }) { rows.getValue(id).invoke() }
                } }
            }
        }
    }

    @Composable private fun Detail(route: String, back: () -> Unit, open: (String) -> Unit, replay: () -> Unit) {
        if (route == "关于" || route == "检查更新" || route == "更新设置") {
            if (route != "关于") {
                UpdateContent(activity, rememberModuleIcon(), settings = route == "更新设置", onBack = back, onSettings = { open("更新设置") })
                return
            }
            fun browse(url: String) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                    .onFailure { Toast.makeText(this, "无法打开链接", Toast.LENGTH_SHORT).show() }
            }
            val privacyActivity = "com.miui.contentextension.setting.activity.PrivacyPolicyActivity"
            LaunchedEffect(activity) {
                withContext(Dispatchers.Default) {
                    runCatching {
                        activity.classLoader.loadClass(privacyActivity)
                        activity.classLoader.loadClass("com.miui.contentextension.setting.fragment.PrivacyPolicyFragment")
                    }
                }
            }
            AboutContent(getString(R.string.app_name), com.taplus.enhance.BuildConfig.VERSION_NAME,
                playing = resumed, onBack = back, onOpenUrl = ::browse,
                onUpdates = { open("检查更新") }) {
                BasicComponent(title = "查看隐私政策", onClick = {
                    activity.startActivity(Intent().setClassName(activity, privacyActivity))
                })
                BasicComponent(title = "重新观看欢迎动画", onClick = replay)
            }
            return
        }
        if (route == "传送门功能") {
            GestureSettings(back)
            return
        }
        if (route == "复制直达" || route == "自定义规则" || route == "规则仓库" ||
            route.startsWith("copy:") || route.startsWith("custom:")) {
            CopyDirect(route, back, open)
            return
        }
        Page(route, back) {
            item { AppCard(Modifier.fillMaxWidth()) {
                Config.SWITCHES.filterNot { it.key in gestureKeys || it.key in captureKeys }.forEach { Toggle(it) }
            } }
        }
    }

    @Composable private fun CopyGroupTitle(title: String) {
        SmallTitle(text = title, insideMargin = PaddingValues(start = 16.dp, top = 4.dp))
    }

    @Composable private fun BrowserPreference(title: String) {
        val choices by produceState<Map<String, String>>(emptyMap(), revision) {
            value = withContext(Dispatchers.IO) { BrowserRouting.browserChoices(activity) }
        }
        val current = remember(revision) { BrowserRouting.browserChoice(this) }
        val keys = remember(choices) { choices.keys.toList() }
        if (keys.isEmpty()) BasicComponent(title = title)
        else GlassDropdownPreference(title = title,
            items = choices.values.toList(), backdrop = pageLayer.current,
            selectedIndex = keys.indexOf(current.takeIf { it in choices } ?: BrowserRouting.SYSTEM_BROWSER).coerceAtLeast(0), showValue = true,
            onSelectedIndexChange = { index ->
                keys.getOrNull(index)?.let { choice ->
                    if (BrowserRouting.saveBrowserChoice(activity, choice)) revision++
                    else Toast.makeText(activity, "无法保存浏览器设置", Toast.LENGTH_SHORT).show()
                }
            })
    }

    @Composable private fun RuleToggle(title: String, key: String, summary: String? = null) {
        val checked = remember(revision, key) { Settings.Secure.getInt(contentResolver, key, 1) != 0 }
        SwitchPreference(title = title, summary = summary, checked = checked,
            onCheckedChange = { value ->
                val saved = runCatching {
                    Settings.Secure.putInt(contentResolver, key, if (value) 1 else 0)
                    true
                }.getOrDefault(false)
                if (saved) revision++
                else Toast.makeText(activity, "无法保存复制直达设置", Toast.LENGTH_SHORT).show()
            })
    }

    @Composable private fun CustomRuleToggle(row: RuleFormat.Entry, editor: CustomRulesPage) {
        SwitchPreference(title = row.switchTitle.ifEmpty { row.name }, checked = row.enabled,
            onCheckedChange = { editor.toggle(row, it) })
    }
}

private class GestureTabBackdrop(private val color: Color) : Backdrop {
    override val isCoordinatesDependent = false

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
        downscaleFactor: Float,
    ) = drawRect(color)
}
