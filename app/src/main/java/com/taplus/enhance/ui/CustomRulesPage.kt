package com.taplus.enhance.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewTreeObserver
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.remember
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taplus.enhance.config.Config
import com.taplus.enhance.copydirect.CopyDirectCatalog
import com.taplus.enhance.copydirect.CustomRules
import com.taplus.enhance.copydirect.RuleFormat
import com.taplus.enhance.copydirect.RuleRepository
import com.taplus.enhance.hooks.fieldDeep
import com.taplus.enhance.popup.ComposeOwners
import com.taplus.enhance.util.L
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Add
import top.yukonga.miuix.kmp.icon.extended.Download
import top.yukonga.miuix.kmp.icon.extended.Link
import top.yukonga.miuix.kmp.icon.extended.Settings
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Actions for the native DevModeFragment preference page. */
internal class CustomRulesPage(private val activity: Activity) {
    private val composeContext by lazy { activity.forModuleCompose() }
    private val loader = activity.classLoader
    private val clipboard get() = activity.getSystemService(ClipboardManager::class.java)
    private var toolbarSlot: View? = null
    private var menuLayer: FrameLayout? = null
    private var menuCompose: ComposeView? = null
    private val owners = ComposeOwners().also { it.create() }
    private var listCompose: ComposeView? = null
    private var repoLoad: java.util.concurrent.Future<*>? = null
    private var repoGeneration = 0
    private var positionListener: ViewTreeObserver.OnPreDrawListener? = null
    private var menuOpen by mutableStateOf(false)
    private var menuAnchorBounds by mutableStateOf<Rect?>(null)
    private var repoAnchorBounds by mutableStateOf<Rect?>(null)
    private var linkOnly = false
    private var mirrorBounds by mutableStateOf<Rect?>(null)
    private var mirrorEnabled by mutableStateOf(false)
    private var mirrorUrl = ""
    private lateinit var mirrorEdit: (Boolean) -> Unit
    private var mirrorLoad: (Boolean) -> Unit = {}
    private var rules by mutableStateOf<List<RuleFormat.Entry>>(emptyList())
    /** 下载图标回调：由 SettingsHook 指向「规则仓库」二级页。 */
    var onOpenRepo: (() -> Unit)? = null

    fun attach() {
        val bar = activity.javaClass.getMethod("getAppCompatActionBar").invoke(activity)
        val size = dp(44)
        val params = loader.loadClass("androidx.appcompat.app.ActionBar\$LayoutParams")
            .getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(size * 2, size, Gravity.END or Gravity.CENTER_VERTICAL) as ViewGroup.LayoutParams
        val slot = object : View(activity) {
            // The host measures EndView with its available width; reserve only the two hit boxes.
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                setMeasuredDimension(size * 2, size)
        }.apply { layoutParams = params }
        toolbarSlot = slot
        bar.javaClass.getMethod("setEndView", View::class.java).invoke(bar, slot)
        attachMenu(slot)
    }

    /** 规则仓库页右上角的浏览器链接。 */
    fun attachRepoLink() {
        val bar = activity.javaClass.getMethod("getAppCompatActionBar").invoke(activity)
        val size = dp(44)
        val params = loader.loadClass("androidx.appcompat.app.ActionBar\$LayoutParams")
            .getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .newInstance(size, size, Gravity.END or Gravity.CENTER_VERTICAL) as ViewGroup.LayoutParams
        val slot = object : View(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                setMeasuredDimension(size, size)
        }.apply { layoutParams = params }
        toolbarSlot = slot
        bar.javaClass.getMethod("setEndView", View::class.java).invoke(bar, slot)
        linkOnly = true
        attachMenu(slot)
    }

    fun dispose() {
        menuOpen = false
        positionListener?.let { listener -> toolbarSlot?.viewTreeObserver?.takeIf { it.isAlive }
            ?.removeOnPreDrawListener(listener) }
        positionListener = null
        toolbarSlot = null
        menuCompose?.disposeComposition()
        menuCompose = null
        menuLayer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        menuLayer = null
        mirrorBounds = null
        repoLoad?.cancel(true)
        repoLoad = null
        listCompose?.let { view ->
            view.disposeComposition()
            (view.parent as? ViewGroup)?.removeView(view)
        }
        listCompose = null
        owners.destroy()
    }

    fun edit(id: String) = attempt {
        val row = CustomRules.read(activity).firstOrNull { it.id == id }
        if (row != null) editor(row) else refresh()
    }

    fun refresh() {
        rules = CustomRules.read(activity)
    }

    private fun attempt(block: () -> Unit): Boolean = runCatching(block).onFailure {
        val error = it.cause ?: it
        L.w("Settings", "custom rule action failed: $error")
        notify(error.message ?: "操作失败")
    }.isSuccess

    private fun notify(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private fun importJson(text: String) {
        val rows = RuleFormat.decode(text)
        require(rows.isNotEmpty()) { "JSON 中没有规则" }
        CustomRules.merge(activity, rows)
        refresh()
        notify("已导入 ${rows.size} 条规则")
    }

    fun onFileResult(request: Int, result: Int, data: Intent?) {
        val export = activity.intent.getStringExtra(PENDING_EXPORT)
        if (request == EXPORT) activity.intent.removeExtra(PENDING_EXPORT)
        if (result != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        attempt {
            if (request == IMPORT) {
                importJson(checkNotNull(activity.contentResolver.openInputStream(uri)).use(RuleFormat::readText))
            } else {
                checkNotNull(activity.contentResolver.openOutputStream(uri, "wt")).use {
                    it.write(checkNotNull(export) { "导出已失效，请重新选择规则" }.toByteArray())
                }
                notify("已保存 JSON")
            }
        }
    }

    // ---------------- 规则卡片列表 ----------------

    fun attachList(container: FrameLayout) {
        mountList(container) {
            if (rules.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("暂无自定义规则", fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 12.dp, bottom = 12.dp)) {
                    items(rules, key = { it.id }) { entry ->
                        RuleCard(entry, "编辑", { edit(entry.id) }, onToggle = { on ->
                            attempt { CustomRules.setEnabled(activity, entry.id, on) }
                            refresh()
                        }, action = "删除", onAction = { confirmDelete(entry) })
                    }
                }
            }
        }
        refresh()
    }

    fun attachRepo(container: FrameLayout) {
        var entries by mutableStateOf(RuleRepository.cached(activity).associateBy { it.id })
        var loading by mutableStateOf(true)
        var refreshing by mutableStateOf(false)
        var failure by mutableStateOf<String?>(null)
        fun load(refresh: Boolean = false) {
            val generation = ++repoGeneration
            repoLoad?.cancel(false)
            val view = listCompose ?: return
            if (refresh) refreshing = true else loading = entries.isEmpty()
            failure = null
            repoLoad = RuleRepository.list(activity.applicationContext, onEntry = { entry ->
                if (generation == repoGeneration && listCompose === view && view.isAttachedToWindow) {
                    entries = entries + (entry.id to entry)
                    loading = false
                }
            }) { result ->
                if (generation == repoGeneration && listCompose === view && view.isAttachedToWindow) {
                    loading = false
                    refreshing = false
                    result.onSuccess { entries = RuleRepository.cached(activity).associateBy { it.id } }
                        .onFailure { failure = it.message ?: "网络错误" }
                }
            }
        }
        mirrorEnabled = Config.globalString(activity, Config.RULE_MIRROR_ENABLED) == "true"
        mirrorUrl = Config.globalString(activity, Config.RULE_MIRROR_URL).orEmpty()
        fun editMirror(enableOnSave: Boolean) = attempt {
            val input = android.widget.EditText(activity).apply {
                isSingleLine = true
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                hint = "https://"
                setText(mirrorUrl)
                setSelection(length())
            }
            val fields = FrameLayout(activity).apply {
                setPadding(dp(24), 0, dp(24), 0)
                addView(input, FrameLayout.LayoutParams(-1, -2))
            }
            val builder = dialogBuilder("镜像站地址")
            builder.javaClass.getMethod("setView", View::class.java).invoke(builder, fields)
            showDialog(builder, "保存") {
                val address = RuleRepository.mirrorAddress(input.text.toString())
                check(Config.putGlobalString(activity, Config.RULE_MIRROR_URL, address)) { "无法保存镜像设置" }
                mirrorUrl = address
                if (enableOnSave) {
                    check(Config.putGlobalString(activity, Config.RULE_MIRROR_ENABLED, "true")) { "无法保存镜像设置" }
                    mirrorEnabled = true
                }
                if (mirrorEnabled) mirrorLoad(true)
            }
        }
        mirrorEdit = { editMirror(it) }
        mirrorLoad = { enabled -> load(enabled) }
        mountList(container) {
            Column(Modifier.fillMaxSize()) {
                RuleRepoList(entries.values.toList(), rules, loading, refreshing, failure, { load(refresh = true) },
                    onDetails = { entry -> attempt { editor(entry, readOnly = true) } },
                    onInstall = { entry -> attempt {
                        val local = CustomRules.read(activity).firstOrNull { it.id == entry.id }
                        if (local == null || entry.version > local.version) {
                            CustomRules.merge(activity, listOf(entry.copy(enabled = local?.enabled ?: entry.enabled)))
                            refresh()
                        }
                    } })
            }
        }
        refresh()
        load()
    }

    private fun mountList(container: FrameLayout, content: @Composable () -> Unit) {
        listCompose?.let { (it.parent as? ViewGroup)?.removeView(it) }
        // The host lays out its list behind the native action bar. Mirror its visible bottom edge.
        repeat(container.childCount) { container.getChildAt(it).visibility = View.INVISIBLE }
        activity.window.decorView.setViewTreeLifecycleOwner(owners)
        val compose = ComposeView(composeContext).apply {
            setViewTreeLifecycleOwner(owners)
            setViewTreeViewModelStoreOwner(owners)
            setViewTreeSavedStateRegistryOwner(owners)
            setContent {
                PortalTheme {
                    // Let the host's page background show through, as it does behind the title.
                    Box(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) { content() }
                }
            }
        }
        container.addView(compose, FrameLayout.LayoutParams(-1, -1))
        listCompose = compose
        val bar = activity.javaClass.getMethod("getAppCompatActionBar").invoke(activity)
        val barView = bar?.javaClass?.getMethod("getActionBarView")?.invoke(bar) as? View
        if (barView != null) {
            val barBounds = Rect()
            val location = IntArray(2)
            val locationBar = IntArray(2)
            val listener = ViewTreeObserver.OnPreDrawListener {
                container.getLocationOnScreen(location)
                barView.getLocationOnScreen(locationBar)
                val top = if (barView.getLocalVisibleRect(barBounds)) {
                    (locationBar[1] + barBounds.bottom - location[1]).coerceAtLeast(0)
                } else 0
                if (compose.paddingTop != top) compose.setPadding(0, top, 0, 0)
                true
            }
            container.viewTreeObserver.addOnPreDrawListener(listener)
            compose.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    container.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
                }
            })
        }
    }

    private fun openRepoSite() = attempt {
        val browser = com.taplus.enhance.hooks.BubbleIcon.defaultBrowser(activity)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        browser?.let { intent.setPackage(it) }
        if (intent.resolveActivity(activity.packageManager) == null) {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPO_URL))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else activity.startActivity(intent)
    }

    private fun confirmDelete(entry: RuleFormat.Entry, after: () -> Unit = {}) = attempt {
        showDialog(dialogBuilder("删除规则？"), "删除") {
            CustomRules.remove(activity, entry.id)
            refresh()
            after()
        }
    }

    // ---------------- 工具栏 ----------------

    private fun attachMenu(slot: View) {
        val decor = activity.window.decorView as ViewGroup
        val layer = object : FrameLayout(activity) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN && !menuOpen &&
                    menuAnchorBounds?.contains(event.x.toInt(), event.y.toInt()) != true &&
                    repoAnchorBounds?.contains(event.x.toInt(), event.y.toInt()) != true &&
                    mirrorBounds?.let { b -> Rect(b.right - dp(150), b.top, b.right, b.bottom).contains(event.x.toInt(), event.y.toInt()) } != true) return false
                return super.dispatchTouchEvent(event)
            }
        }
        // WindowRecomposer resolves its lifecycle at DecorView, not at the nested ComposeView.
        decor.setViewTreeLifecycleOwner(owners)
        val compose = ComposeView(composeContext).apply {
            setViewTreeLifecycleOwner(owners)
            setViewTreeViewModelStoreOwner(owners)
            setViewTreeSavedStateRegistryOwner(owners)
            setContent {
                PortalTheme {
                    val anchor = rememberGlassPopupAnchor()
                    Box(Modifier.fillMaxSize()) {
                        menuAnchorBounds?.let { bounds ->
                            GlassIconButton(
                                onClick = { menuOpen = true },
                                modifier = Modifier.absoluteOffset { IntOffset(bounds.left, bounds.top) }.size(44.dp)
                                    .glassPopupAnchor(anchor, cornerRadius = 22.dp),
                                surfaceAlpha = 0f,
                            ) {
                                Icon(MiuixIcons.Regular.Add, "规则操作",
                                    Modifier.size(24.dp).glassPopupAnchorContent(anchor), tint = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                                                                        mirrorBounds?.let { bounds ->
                            val ovWidth = (bounds.width() / androidx.compose.ui.platform.LocalDensity.current.density).dp
                            Row(
                                modifier = Modifier.absoluteOffset { IntOffset(bounds.left, bounds.top) }
                                    .width(ovWidth).height(44.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.End,
                            ) {
                                GlassIconButton(onClick = { mirrorEdit(false) }, modifier = Modifier.size(40.dp), surfaceAlpha = 0f) {
                                    Icon(MiuixIcons.Regular.Settings, "镜像设置", Modifier.size(22.dp), tint = MiuixTheme.colorScheme.onSurface)
                                }
                                Text("镜像下载", color = MiuixTheme.colorScheme.onSurface, modifier = Modifier.padding(end = 4.dp))
                                Switch(checked = mirrorEnabled, onCheckedChange = { enabled ->
                                    if (enabled && runCatching { RuleRepository.mirrorAddress(mirrorUrl) }.isFailure) {
                                        mirrorEdit(true)
                                    } else if (attempt {
                                        check(Config.putGlobalString(activity, Config.RULE_MIRROR_ENABLED, enabled.toString())) { "无法保存镜像设置" }
                                    }) {
                                        mirrorEnabled = enabled
                                        mirrorLoad(true)
                                    }
                                })
                            }
                        }
                        repoAnchorBounds?.let { bounds ->
                            GlassIconButton(
                                onClick = { if (linkOnly) openRepoSite() else onOpenRepo?.invoke() },
                                modifier = Modifier.absoluteOffset { IntOffset(bounds.left, bounds.top) }.size(44.dp),
                                surfaceAlpha = 0f,
                            ) {
                                Icon(if (linkOnly) MiuixIcons.Regular.Link else MiuixIcons.Regular.Download,
                                    if (linkOnly) "在浏览器中打开仓库" else "云端规则仓库", Modifier.size(24.dp),
                                    tint = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                        if (!linkOnly) GlassIconDropdownMenu(
                            show = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            anchor = anchor,
                            backdrop = null,
                            anchorContent = { Icon(MiuixIcons.Regular.Add, null, Modifier.size(24.dp)) },
                            entries = listOf(DropdownEntry(items = listOf(
                                action("添加规则") { editor(null) },
                                action("从剪贴板导入") {
                                    importJson(clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                                        ?.getItemAt(0)?.text?.toString() ?: error("剪贴板没有规则文本"))
                                },
                                action("导入本地 JSON") {
                                    activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                                        .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json"), IMPORT)
                                },
                                action("导出到剪贴板") { chooseExport(toFile = false) },
                                action("导出为本地 JSON") { chooseExport(toFile = true) },
                            ))),
                        )
                    }
                }
            }
        }
        layer.addView(compose, FrameLayout.LayoutParams(-1, -1))
        decor.addView(layer, FrameLayout.LayoutParams(-1, -1))
        menuLayer = layer
        menuCompose = compose
        val slotLocation = IntArray(2)
        val layerLocation = IntArray(2)
        val titleLocation = IntArray(2)
        fun findTitle(v: View): TextView? {
            if (v is TextView && v.text?.toString()?.trim() == "规则仓库" && v.isShown) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) {
                findTitle(v.getChildAt(i))?.let { return it }
            }
            return null
        }

        positionListener = ViewTreeObserver.OnPreDrawListener {
            if (slot.isShown && slot.width > 0) {
                slot.getLocationInWindow(slotLocation)
                layer.getLocationInWindow(layerLocation)
                val x = slotLocation[0] - layerLocation[0]
                val y = slotLocation[1] - layerLocation[1]
                val half = slot.width / 2
                if (linkOnly) {
                    menuAnchorBounds = null
                    repoAnchorBounds = Rect(x, y, x + slot.width, y + slot.height)
                    val title = findTitle(decor)
                    if (title != null) {
                        title.getLocationInWindow(titleLocation)
                        val ty = titleLocation[1] - layerLocation[1] + (title.height - dp(40)) / 2
                        // Match the content row's full width; Arrangement.End docks the controls
                        // 16dp from the right, exactly like the earlier input-row version.
                        val left = dp(16)
                        val right = decor.width - layerLocation[0] - dp(16)
                        mirrorBounds = Rect(left, ty, right, ty + dp(44))
                    } else mirrorBounds = null
                } else {
                    repoAnchorBounds = Rect(x, y, x + half, y + slot.height)
                    menuAnchorBounds = Rect(x + half, y, x + slot.width, y + slot.height)
                    mirrorBounds = null
                }
            } else {
                menuAnchorBounds = null
                repoAnchorBounds = null
                mirrorBounds = null
            }
            true
        }.also { slot.viewTreeObserver.addOnPreDrawListener(it) }
    }

    private fun action(label: String, perform: () -> Unit) = DropdownItem(text = label, onClick = {
        menuOpen = false
        attempt(perform)
    })

    private fun ruleHeader(title: String, action: View) = FrameLayout(activity).apply {
        val label = TextView(activity).apply {
            id = android.R.id.title
            text = title
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            val style = resources.getIdentifier("Miuix.AppCompat.TextAppearance.DialogTitle", "style", context.packageName)
            if (style != 0) setTextAppearance(style)
            isAccessibilityHeading = true
        }
        addView(label, FrameLayout.LayoutParams(-1, -2, Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(48)
        })
        addView(action, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
    }
    private fun chooseExport(toFile: Boolean) {
            val rows = CustomRules.read(activity)
            if (rows.isEmpty()) { notify("没有可导出的规则"); return }
            val builder = dialogBuilder("选择要导出的规则")
            val selected = BooleanArray(rows.size)
            val items = rows.map { it.name as CharSequence }.toTypedArray()
            var allSelected by mutableStateOf(false)
            lateinit var list: ListView
            val listener = DialogInterface.OnMultiChoiceClickListener { _, index, checked ->
                selected[index] = checked
                allSelected = selected.all { it }
            }
            builder.javaClass.getMethod("setMultiChoiceItems", Array<CharSequence>::class.java,
                BooleanArray::class.java, DialogInterface.OnMultiChoiceClickListener::class.java)
                .invoke(builder, items, selected, listener)
            val selectAll = ComposeView(composeContext).apply {
                setViewTreeLifecycleOwner(owners)
                setViewTreeViewModelStoreOwner(owners)
                setViewTreeSavedStateRegistryOwner(owners)
                setContent {
                    PortalTheme {
                            com.taplus.enhance.popup.SelectAllIconButton(allSelected) {
                                val checked = !allSelected
                                selected.fill(checked)
                                rows.indices.forEach { list.setItemChecked(it, checked) }
                                allSelected = checked
                            }
                    }
                }
            }
            val header = ruleHeader("选择要导出的规则", selectAll)
            builder.javaClass.getMethod("setCustomTitle", View::class.java).invoke(builder, header)
            val dialog = showDialog(builder, "导出", prepare = { it.decorView.setViewTreeLifecycleOwner(owners) }) {
                val chosen = rows.filterIndexed { index, _ -> selected[index] }
                require(chosen.isNotEmpty()) { "请至少选择一条规则" }
                val json = RuleFormat.encode(chosen)
                if (toFile) {
                    activity.intent.putExtra(PENDING_EXPORT, json)
                    activity.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
                        .putExtra(Intent.EXTRA_TITLE, "taplus-custom-rules.json"), EXPORT)
                } else {
                    clipboard.setPrimaryClip(ClipData.newPlainText("传送门自定义规则", json))
                    notify("已复制 ${chosen.size} 条规则")
                }
            }
            list = dialog.javaClass.getMethod("getListView").invoke(dialog) as ListView
        }

        private fun editor(existing: RuleFormat.Entry?, readOnly: Boolean = false) {
            val row = existing ?: RuleFormat.Entry()
            val fields = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), 0, dp(20), dp(12))
            }
            val name = mutableStateOf(row.name)
            val pkg = mutableStateOf(row.pkg)
            val trigger = mutableStateOf(row.trigger)
            val extract = mutableStateOf(row.extract)
            val template = mutableStateOf(row.template)
            val pageName = CopyDirectCatalog.read(activity).sections.firstOrNull { it.key == row.pageId }?.title
                ?: row.pageId
            val pageId = mutableStateOf(pageName)
            val switchTitle = mutableStateOf(row.switchTitle)
            val author = mutableStateOf(row.author)
            val version = mutableStateOf(if (row.version > 0) row.version.toString() else "")
            val versionName = mutableStateOf(row.versionName)
            val desc = mutableStateOf(row.desc)
            val inputs = listOf(
                "规则名称" to name, "目标应用包名（可选）" to pkg, "匹配正则" to trigger,
                "提取正则（可选）" to extract, "跳转模板" to template,
                "设置页面（可选）" to pageId, "设置页开关标题" to switchTitle,
                "作者名（可选）" to author, "版本号" to version, "版本名" to versionName,
                "规则说明（可选）" to desc,
            )
            val form = ComposeView(composeContext).apply {
                setViewTreeLifecycleOwner(owners)
                setViewTreeViewModelStoreOwner(owners)
                setViewTreeSavedStateRegistryOwner(owners)
                setContent {
                    PortalTheme {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            inputs.forEach { (label, value) ->
                                TextField(value = value.value, onValueChange = { value.value = it }, label = label,
                                    singleLine = true, enabled = !readOnly, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
            fields.addView(form, LinearLayout.LayoutParams(-1, -2))
            val title = when {
                readOnly -> "规则参数"
                existing == null -> "添加规则"
                else -> "编辑规则"
            }
            val builder = dialogBuilder(title)
            val close = TextView(activity).apply {
                text = "×"
                textSize = 26f
                gravity = Gravity.CENTER
                contentDescription = "取消"
                val background = android.util.TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, background, true)) {
                    setBackgroundResource(background.resourceId)
                }
            }
            val header = ruleHeader(title, close)
            builder.javaClass.getMethod("setCustomTitle", View::class.java).invoke(builder, header)
            val scroll = EditorScrollView(activity).apply { addView(fields) }
            builder.javaClass.getMethod("setView", View::class.java).invoke(builder, scroll)
            val dialog = showDialog(builder, if (readOnly) "关闭" else "保存", prepare = { window ->
            window.decorView.setViewTreeLifecycleOwner(owners)
        }, negative = if (readOnly || existing == null) null else "删除") {
            if (readOnly) return@showDialog
            CustomRules.merge(activity, listOf(RuleFormat.validateWrite(row.copy(name = name.value, pkg = pkg.value,
                trigger = trigger.value, extract = extract.value, template = template.value,
                pageId = pageId.value, switchTitle = switchTitle.value, author = author.value,
                version = version.value.trim().ifEmpty { "0" }.toIntOrNull()
                    ?: throw IllegalArgumentException("版本号必须是非负整数"), versionName = versionName.value,
                desc = desc.value))))
            refresh()
        }
            dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            val topPanelId = activity.resources.getIdentifier("topPanel", "id", activity.packageName)
            dialog.findViewById<View>(topPanelId)?.apply {
                setPaddingRelative(paddingStart, paddingTop, paddingEnd, dp(4))
            }
            val stopAvoidance = fitEditorAboveKeyboard(dialog, scroll)
            dialog.setOnDismissListener {
                stopAvoidance()
                form.disposeComposition()
            }
            close.setOnClickListener { dialog.dismiss() }
            if (existing != null && !readOnly) {
                val delete = dialog.javaClass.getMethod("getButton", Int::class.javaPrimitiveType)
                    .invoke(dialog, DialogInterface.BUTTON_NEGATIVE) as Button
                delete.setOnClickListener {
                    confirmDelete(row) { dialog.dismiss() }
                }
            }
        }

        private class EditorScrollView(context: Context) : ScrollView(context) {
            var maxHeight = Int.MAX_VALUE
                set(value) {
                    if (field != value) {
                        field = value
                        requestLayout()
                    }
                }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                    else minOf(maxHeight, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, if (maxHeight == Int.MAX_VALUE) heightMeasureSpec
                    else MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            }
        }

        private fun fitEditorAboveKeyboard(dialog: Dialog, scroll: EditorScrollView): () -> Unit {
            if (Build.VERSION.SDK_INT < 30) return {}
            val decor = dialog.window?.decorView ?: return {}
            val panelId = activity.resources.getIdentifier("parentPanel", "id", activity.packageName)
            val panel = decor.findViewById<View>(panelId) ?: return {}
            val controller = dialog.fieldDeep("mAlert")?.get(dialog) ?: return {}
            val hostAvoidance = controller.fieldDeep("mEnableImmersiveDialogAvoidInputMethod") ?: return {}
            // Keep the native sheet, but replace its full-height IME translation for this editor only.
            hostAvoidance.setBoolean(controller, false)
            val position = IntArray(2)
            val observer = ViewTreeObserver.OnPreDrawListener {
                val insets = decor.rootWindowInsets ?: return@OnPreDrawListener true
                val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                if (ime == 0) {
                    scroll.maxHeight = Int.MAX_VALUE
                    if (panel.translationY < 0f) panel.translationY = 0f
                } else {
                    val safeTop = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top
                    val keyboardTop = decor.height - ime
                    val maxBody = (keyboardTop - safeTop - (panel.height - scroll.height)).coerceAtLeast(0)
                    if (scroll.height > maxBody || scroll.maxHeight != Int.MAX_VALUE) scroll.maxHeight = maxBody
                    panel.getLocationInWindow(position)
                    val panelTop = position[1] - panel.translationY
                    val overlap = (panelTop + panel.height - keyboardTop).coerceAtLeast(0f)
                    panel.translationY = -minOf(overlap, (panelTop - safeTop).coerceAtLeast(0f))
                }
                true
            }
            decor.viewTreeObserver.addOnPreDrawListener(observer)
            return { decor.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(observer) }
        }

        private fun dialogBuilder(title: String): Any {
            val type = loader.loadClass("miuix.appcompat.app.AlertDialog\$Builder")
            val builder = type.getConstructor(Context::class.java).newInstance(activity)
            type.getMethod("setTitle", CharSequence::class.java).invoke(builder, title)
            return builder
        }

        private fun showDialog(
            builder: Any, action: String, prepare: (android.view.Window) -> Unit = {},
            negative: String? = "取消", onAction: () -> Unit,
        ): Dialog {
            val type = builder.javaClass
            val args = arrayOf(CharSequence::class.java, DialogInterface.OnClickListener::class.java)
            if (negative != null) type.getMethod("setNegativeButton", *args).invoke(builder, negative, null)
            type.getMethod("setPositiveButton", *args).invoke(builder, action, null)
            val dialog = type.getMethod("create").invoke(builder) as Dialog
            dialog.window?.let(prepare)
            dialog.show()
            val button = dialog.javaClass.getMethod("getButton", Int::class.javaPrimitiveType)
                .invoke(dialog, DialogInterface.BUTTON_POSITIVE) as Button
            button.setOnClickListener { if (attempt(onAction)) dialog.dismiss() }
            return dialog
        }

        private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

        companion object {
            const val IMPORT = 0x5441
            const val EXPORT = 0x5442
            private const val PENDING_EXPORT = "taplus_pending_rules_export"
            private const val REPO_URL = "https://github.com/peacegm365/TaplusEnhance-modules"
        }
    }
