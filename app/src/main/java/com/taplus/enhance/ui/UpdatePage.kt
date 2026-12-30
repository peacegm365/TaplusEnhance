package com.taplus.enhance.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.taplus.enhance.R
import com.taplus.enhance.update.UpdateMonitor
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Both routes use the existing host AboutActivity and its lifecycle/back stack. */
@Composable
internal fun UpdateContent(
    activity: Activity, icon: ImageBitmap,
    settings: Boolean = activity.intent.getBooleanExtra(UpdateMonitor.EXTRA_SETTINGS, false),
    onBack: () -> Unit = { activity.finish() },
    onSettings: () -> Unit = {
        activity.startActivity(UpdateMonitor.pageIntent(activity).putExtra(UpdateMonitor.EXTRA_SETTINGS, true))
    },
) {
    val context = LocalContext.current
    val list = rememberLazyListState()
    val scroll = MiuixScrollBehavior()
    val backdrop = if (isRuntimeShaderSupported()) rememberLayerBackdrop() else null
    val snackbar = remember { SnackbarHostState() }
    var testing by remember { mutableStateOf(UpdateMonitor.acceptsTesting(activity)) }
    var message by remember { mutableStateOf<String?>(null) }
    val release = UpdateMonitor.release
    val checking = UpdateMonitor.checking
    val current = remember { UpdateMonitor.installedVersionCode(activity) ?: com.taplus.enhance.BuildConfig.VERSION_CODE.toLong() }
    val newer = release?.let { UpdateMonitor.isNewer(it, current) } == true
    val notesTitle = stringResource(R.string.update_notes)
    val notes = remember(release?.notes, notesTitle) { releaseSections(release?.notes.orEmpty(), notesTitle) }
    val saveFailed = stringResource(R.string.update_save_failed)
    val openFailed = stringResource(R.string.update_open_failed)
    fun open(url: String) {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        }.onFailure { message = openFailed }
    }
    LaunchedEffect(Unit) { if (!settings) UpdateMonitor.check(activity) }
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        snackbar.showSnackbar(text)
        message = null
    }
    val surface = MiuixTheme.colorScheme.surface
    BoxWithConstraints(Modifier.fillMaxSize().background(surface)) {
        val wide = maxWidth >= 840.dp || (maxWidth >= 600.dp && maxHeight / maxWidth < 1.2f)
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                PortalPageTopBar(
                    title = stringResource(if (settings) R.string.update_settings else R.string.update_title),
                    expandable = !settings || !wide,
                    backdrop = backdrop,
                    listState = list,
                    scrollBehavior = scroll,
                    onBack = onBack,
                    actions = { if (!settings) UpdateMenu(backdrop, onSettings) },
                )
            },
            bottomBar = {
                if (!settings) Column(
                    Modifier.fillMaxWidth().background(surface).navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    UpdateActionButton(
                        text = stringResource(when {
                            checking -> R.string.update_checking
                            newer -> R.string.update_download_main
                            else -> R.string.update_check
                        }),
                        backdrop = backdrop,
                        onClick = {
                            if (newer && release != null) open(release.apkUrl ?: release.pageUrl)
                            else UpdateMonitor.check(activity, force = true)
                        },
                        enabled = !checking,
                        primary = newer,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (newer && release?.addonUrl != null) TextButton(
                        text = stringResource(R.string.update_download_addon), onClick = { open(release.addonUrl) },
                    )
                }
            },
            snackbarHost = { SnackbarHost(state = snackbar) },
        ) { padding ->
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .background(surface).nestedScroll(scroll.nestedScrollConnection),
                contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 16.dp),
            ) {
                if (settings) {
                    item(key = "testing") {
                        Card(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                            BasicComponent(title = stringResource(R.string.update_accept_testing),
                                summary = stringResource(R.string.update_accept_testing_summary),
                                onClick = {
                                    val next = !testing
                                    if (UpdateMonitor.setAcceptsTesting(activity, next)) testing = next else message = saveFailed
                                },
                                endActions = {
                                    Switch(checked = testing, onCheckedChange = { next ->
                                        if (UpdateMonitor.setAcceptsTesting(activity, next)) testing = next else message = saveFailed
                                    })
                                })
                        }
                    }
                } else {
                    item(key = "version") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Image(icon, null, Modifier.size(80.dp).clip(RoundedCornerShape(20.dp)))
                            Text(stringResource(R.string.app_name), style = MiuixTheme.textStyles.title1,
                                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                            Text(release?.version ?: stringResource(R.string.update_unknown),
                                style = MiuixTheme.textStyles.title4, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            val status = when {
                                checking -> R.string.update_checking
                                UpdateMonitor.error != null -> R.string.update_check_failed
                                release == null -> R.string.update_empty
                                newer -> R.string.update_available
                                release.versionCode < current -> R.string.update_ahead
                                else -> R.string.update_current
                            }
                            if (checking) CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            Text(UpdateMonitor.error ?: stringResource(status), style = MiuixTheme.textStyles.body2,
                                color = if (UpdateMonitor.error != null) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        }
                    }
                    itemsIndexed(notes, key = { index, _ -> "notes-$index" }) { _, section ->
                        // The supplied system updater places each changelog heading inside its card.
                        Card(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                            insideMargin = PaddingValues(16.dp)) {
                            Text(section.first, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 16.dp))
                            SelectionContainer {
                                Text(section.second.ifBlank { context.getString(R.string.update_notes_empty) },
                                    style = MiuixTheme.textStyles.paragraph)
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun releaseSections(notes: String, fallbackTitle: String): List<Pair<String, String>> {
    if (notes.isBlank()) return emptyList()
    val sections = mutableListOf<Pair<String, String>>()
    var title = fallbackTitle
    val body = StringBuilder()
    fun appendSection() {
        if (body.isNotBlank()) sections += title to body.toString().trim()
        body.setLength(0)
    }
    for (line in notes.lineSequence()) {
        val heading = Regex("^#{1,6}\\s+(.+?)\\s*#*\\s*$").matchEntire(line)
        if (heading != null) {
            appendSection()
            title = heading.groupValues[1]
        } else body.appendLine(line)
    }
    appendSection()
    return sections
}
