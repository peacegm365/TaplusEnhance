package com.taplus.enhance.ui

import com.taplus.enhance.compose.forModuleCompose
import com.taplus.enhance.compose.PortalTheme

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taplus.enhance.R
import com.taplus.enhance.compose.ComposeOwners
import com.taplus.enhance.util.L
import com.taplus.enhance.update.UpdateMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The Compose surface covers the whole window, including the host's native action bar. */
@Suppress("DEPRECATION")
internal class AboutPage(private val activity: Activity) {
    private val appName = hostView<TextView>("tv_app_name").text.toString()
    private val version = hostView<TextView>("tv_version").text.toString()
    private val icon by lazy {
        val drawable = requireNotNull(hostView<ImageView>("icon").drawable)
        val size = (88 * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        drawable.toBitmap(size, size).asImageBitmap()
    }
    private val window = activity.window
    private val decor = window.decorView as ViewGroup
    private val originalChildren = (0 until decor.childCount).map { decor.getChildAt(it) to decor.getChildAt(it).visibility }
    private val originalSystemUi = decor.systemUiVisibility
    private val originalWindowFlags = window.attributes.flags
    private val originalStatusColor = window.statusBarColor
    private val originalNavigationColor = window.navigationBarColor
    private val originalStatusContrast = if (android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else false
    private val originalNavigationContrast = if (android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced else false
    private val bars = WindowCompat.getInsetsController(window, decor)
    private val originalLightStatus = bars.isAppearanceLightStatusBars
    private val originalLightNavigation = bars.isAppearanceLightNavigationBars
    private val ownerTag = androidx.lifecycle.runtime.R.id.view_tree_lifecycle_owner
    // The host and module AndroidX owners come from different ClassLoaders.
    private val previousOwner = decor.getTag(ownerTag)
    private val owners = ComposeOwners()
    private var ownersCreated = false
    private var playing by mutableStateOf(false)
    private var compose: ComposeView? = null

    fun mount() {
        try {
            owners.create()
            ownersCreated = true
            owners.moveTo(Lifecycle.State.CREATED)
            decor.setViewTreeLifecycleOwner(owners)
            val content = ComposeView(activity.forModuleCompose()).apply {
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
                        AboutNavigation(activity) {
                            if (activity.intent.getBooleanExtra(UpdateMonitor.EXTRA_PAGE, false)) {
                                UpdateContent(activity, icon)
                            } else {
                                AboutContent(appName, version, playing,
                                    onBack = activity::finish, onOpenUrl = ::openUrl,
                                    onUpdates = { activity.startActivity(UpdateMonitor.pageIntent(activity)) })
                            }
                        }
                    }
                }
            }
            compose = content
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION)
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
            originalChildren.forEach { (view, _) -> view.visibility = View.INVISIBLE }
            decor.addView(content, ViewGroup.LayoutParams(-1, -1))
            content.requestApplyInsets()
        } catch (error: Throwable) {
            dispose()
            throw error
        }
    }

    fun moveTo(state: Lifecycle.State) {
        owners.moveTo(state)
        playing = state.isAtLeast(Lifecycle.State.STARTED)
    }

    fun dispose() {
        playing = false
        compose?.let { content ->
            content.disposeComposition()
            decor.removeView(content)
        }
        compose = null
        if (ownersCreated) {
            owners.destroy()
            ownersCreated = false
        }
        if (decor.getTag(ownerTag) === owners) decor.setTag(ownerTag, previousOwner)
        originalChildren.forEach { (view, visibility) -> view.visibility = visibility }
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.setFlags(originalWindowFlags, -1)
        window.statusBarColor = originalStatusColor
        window.navigationBarColor = originalNavigationColor
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = originalStatusContrast
            window.isNavigationBarContrastEnforced = originalNavigationContrast
        }
        decor.systemUiVisibility = originalSystemUi
        bars.isAppearanceLightStatusBars = originalLightStatus
        bars.isAppearanceLightNavigationBars = originalLightNavigation
    }

    private fun openUrl(url: String) {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE))
        }.onFailure {
            L.w("About", "open link: $it")
            Toast.makeText(activity, "无法打开链接", Toast.LENGTH_SHORT).show()
        }
    }

    private inline fun <reified T : View> hostView(name: String): T {
        val id = activity.resources.getIdentifier(name, "id", activity.packageName)
        return activity.findViewById<View>(id) as? T ?: error("About view missing: $name")
    }
}

@Composable
internal fun rememberModuleIcon(): androidx.compose.ui.graphics.ImageBitmap {
    val resources = LocalContext.current.resources
    // Resolve the vector gradients against the module APK, not the host theme.
    return remember(resources) { requireNotNull(resources.getDrawable(R.drawable.ic_module, null)).toBitmap().asImageBitmap() }
}

@Composable
internal fun ModuleIcon(description: String, modifier: Modifier) {
    Image(rememberModuleIcon(), description, modifier.clip(RoundedCornerShape(25)))
}

@Composable
internal fun AboutContent(
    appName: String,
    version: String,
    playing: Boolean,
    onBack: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onUpdates: () -> Unit,
    projectActions: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    val current by produceState<Long?>(null, context) {
        value = withContext(Dispatchers.IO) { UpdateMonitor.installedVersionCode(context) }
    }
    val update = UpdateMonitor.release?.takeIf { UpdateMonitor.isNewer(it, current) }
    LaunchedEffect(Unit) { UpdateMonitor.check(context) }
    val listState = rememberLazyListState()
    val scrollBehavior = MiuixScrollBehavior()
    val scrollProgress = remember {
        derivedStateOf {
            if (listState.firstVisibleItemIndex > 0) 1f else {
                val spacer = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "logoSpacer" }
                if (spacer == null || spacer.size == 0) 0f
                else (listState.firstVisibleItemScrollOffset.toFloat() / spacer.size).coerceIn(0f, 1f)
            }
        }
    }
    val backdrop = if (isRuntimeShaderSupported()) rememberLayerBackdrop() else null
    Box(Modifier.fillMaxSize()) {
        AboutBackground(
            Modifier.fillMaxSize().then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier),
            playing,
        )
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                PortalPageTopBar(
                    title = "关于",
                    onBack = onBack,
                    backdrop = backdrop,
                    listState = listState,
                    titleColor = MiuixTheme.colorScheme.onSurface.copy(
                        alpha = ((scrollProgress.value - 0.35f) / 0.65f).coerceIn(0f, 1f)),
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { innerPadding ->
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = innerPadding.calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr),
                    end = innerPadding.calculateRightPadding(androidx.compose.ui.unit.LayoutDirection.Ltr),
                    top = innerPadding.calculateTopPadding(),
                    bottom = innerPadding.calculateBottomPadding() + 12.dp,
                ),
            ) {
                item(key = "logoSpacer") {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClickLabel = stringResource(R.string.update_title),
                                role = Role.Button,
                                onClick = onUpdates,
                            )
                            .padding(top = 52.dp, bottom = 64.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ModuleIcon(appName, Modifier.size(88.dp))
                        Text(appName, fontSize = 35.sp, fontWeight = FontWeight.Bold,
                            color = MiuixTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(top = 12.dp, bottom = 5.dp).graphicsLayer {
                                val progress = ((scrollProgress.value - 0.20f) / 0.15f).coerceIn(0f, 1f)
                                alpha = 1f - progress
                                scaleX = 1f - progress * 0.05f
                                scaleY = scaleX
                            })
                        Text(version, fontSize = 14.sp, textAlign = TextAlign.Center,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.fillMaxWidth().graphicsLayer {
                                alpha = 1f - ((scrollProgress.value - 0.05f) / 0.15f).coerceIn(0f, 1f)
                            })
                        if (update != null) UpdateActionButton(
                            text = "检测到新版本",
                            modifier = Modifier.padding(top = 16.dp),
                            backdrop = backdrop,
                            onClick = onUpdates,
                        )
                    }
                }
                item(key = "project") {
                    Column(Modifier.fillMaxWidth()) {
                        val titleMargin = PaddingValues(start = 28.dp, top = 20.dp, end = 16.dp, bottom = 8.dp)
                        SmallTitle(text = "关于项目", insideMargin = titleMargin)
                        PortalPageCard(backdrop, Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                            BasicComponent(
                                title = "项目地址",
                                summary = "github.com/peacegm365/TaplusEnhance",
                                onClick = { onOpenUrl("https://github.com/peacegm365/TaplusEnhance") },
                            )
                            projectActions()
                        }
                        SmallTitle(text = stringResource(R.string.about_open_source_licenses), insideMargin = titleMargin)
                    }
                }
                itemsIndexed(openSourceLicenses, key = { _, entry -> entry.name }) { index, entry ->
                    val top = if (index == 0) 16.dp else 0.dp
                    val bottom = if (index == openSourceLicenses.lastIndex) 16.dp else 0.dp
                    PortalPageCard(backdrop, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        shape = RoundedCornerShape(top, top, bottom, bottom)) {
                        OpenSourceLicenseRow(entry, onOpenUrl)
                    }
                }
            }
        }
    }
}
