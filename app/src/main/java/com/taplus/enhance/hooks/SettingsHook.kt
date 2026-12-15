package com.taplus.enhance.hooks

import android.app.Activity
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.util.AttributeSet
import android.view.DragEvent
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.CompoundButton
import android.widget.FrameLayout
import com.taplus.enhance.accessibility.CaptureRequest
import com.taplus.enhance.config.Config
import com.taplus.enhance.config.SwitchMeta
import com.taplus.enhance.copydirect.CopyDirectCatalog
import com.taplus.enhance.copydirect.CustomRules
import com.taplus.enhance.copydirect.RuleFormat
import com.taplus.enhance.ui.CustomRulesPage
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import io.github.libxposed.api.XposedInterface
import java.util.Collections
import java.util.WeakHashMap
import org.json.JSONArray

/**
 * 设置页接管：全部用宿主原生 androidx.preference 控件，不自绘 UI、不加 Activity。
 *
 * 「开发者模式」入口改名「模块设置」并保持常显；页内隐藏原生开发者开关，
 * 保留 preview / staging，隐藏 Server OCR 开关但不改写其值。
 *
 * 每个开关用 (Context, AttributeSet) 构造一个全新 Preference 实例，再反射写唯一 mKey ——
 * 绝不对模板做浅拷贝：浅拷贝会共享 mKey、mId 以及宿主内部类的 this$0，
 * 导致开关联动、stable id 冲突和点击时崩到宿主的监听器。
 */
object SettingsHook {
    private const val FRAG = "com.miui.contentextension.setting.fragment.MainSettingsFragment"
    private const val DEV_FRAG = "com.miui.contentextension.setting.fragment.DevModeFragment"
    private const val DEV_ACT = "com.miui.contentextension.setting.activity.DevModeActivity"

    private const val ANDX_CATEGORY = "androidx.preference.PreferenceCategory"
    private const val MIUIX_CATEGORY = "miuix.preference.PreferenceCategory"
    private const val ANDX_CHECKBOX = "androidx.preference.CheckBoxPreference"
    private const val MIUIX_CHECKBOX = "miuix.preference.CheckBoxPreference"
    private const val MIUIX_TEXTPREF = "miuix.preference.TextPreference"
    private const val ANDX_TEXTPREF = "androidx.preference.Preference"
    private const val CHANGE_LISTENER = "androidx.preference.Preference\$OnPreferenceChangeListener"
    private const val CLICK_LISTENER = "androidx.preference.Preference\$OnPreferenceClickListener"

    private const val TITLE = "模块设置"
    private const val ADDON_TITLE = "附加模块"
    private const val DEV_PREF_KEY = "developer_mode_pref"

    private val injected =
        Collections.synchronizedMap(WeakHashMap<Any, MutableList<Any>>())
    private val hostCategory = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val prefClass = Collections.synchronizedMap(WeakHashMap<Any, Class<*>>())

    private var checkboxCls: Class<*>? = null
    private var changeListener: Class<*>? = null
    private var textPrefCls: Class<*>? = null
    private var hostLoader: ClassLoader? = null

    private val pages = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    private fun installClipboardEditor(api: XposedInterface, cl: ClassLoader) {
        val splash = cl.cls("com.miui.contentextension.text.floatview.TaplusSplashFloatView") ?: return
        val showEditor = splash.method("showEditorCards") ?: return
        val clipboardCard = splash.field("mClipboardCard") ?: return
        val loadingCard = splash.field("mLoadingCard") ?: return
        val showClipboard = splash.method("showClipboardFloatView") ?: return
        val startLoading = splash.method("lambda\$initView\$0") ?: return
        val isClipboard = splash.field("mIsClipboardView") ?: return
        val hide = splash.method("hideSplashFloatView", BOOL) ?: return
        val base = cl.cls("com.miui.contentextension.text.floatview.BaseFloatView") ?: return
        val context = base.field("mContext") ?: return
        val finishing = base.field("mIsFinishing") ?: return

        fun editorEnabled(popup: Any): Boolean {
            if (Runtime.retired) return true
            val setting = Config.EDIT_CLIPBOARD
            return Config.globalString(context.get(popup) as? Context, setting.key)
                ?.toBooleanStrictOrNull() ?: setting.default
        }

        api.hook(startLoading).intercept { chain ->
            val popup = chain.getThisObject() ?: return@intercept chain.proceed()
            if (!isClipboard.getBoolean(popup) || editorEnabled(popup)) return@intercept chain.proceed()
            if (!finishing.getBoolean(popup)) {
                // Start the clipboard cards directly, without the loading card's entrance animation.
                showClipboard.invoke(popup)
                L.i("Settings", "clipboard loading skipped")
            }
            null
        }
        api.hook(showEditor).intercept { chain ->
            val popup = chain.getThisObject() ?: return@intercept chain.proceed()
            if (editorEnabled(popup)) return@intercept chain.proceed()
            val card = clipboardCard.get(popup) as? View ?: return@intercept chain.proceed()
            val loading = loadingCard.get(popup) as? View ?: return@intercept chain.proceed()
            card.visibility = View.GONE
            loading.visibility = View.GONE

            // Allow asynchronous recommendations to populate the window before releasing an empty task.
            val root = loading.rootView
            val ctx = root.context
            val nerGroup = root.findViewById<android.view.ViewGroup>(
                ctx.resources.getIdentifier("ner_group", "id", ctx.packageName)
            )
            loading.postDelayed({
                if (Runtime.retired || !loading.isAttachedToWindow) return@postDelayed
                runCatching {
                    val hasNativeCards = listOf("mDeviceRecommendCards", "mRecommendCards").any { field ->
                        (popup.fieldDeep(field)?.get(popup) as? List<*>)?.isNotEmpty() == true
                    }
                    if (nerGroup?.childCount == 0 && !hasNativeCards) hide.invoke(popup, true)
                }.onFailure { L.w("Settings", "dismiss empty clipboard window: ${it.cause ?: it}") }
            }, 6000L)
            null
        }
    }

    internal fun hasLivePage(): Boolean = pages.any { !it.isDestroyed }

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        checkboxCls = cl.cls(MIUIX_CHECKBOX) ?: cl.cls(ANDX_CHECKBOX)
        textPrefCls = cl.cls(MIUIX_TEXTPREF) ?: cl.cls(ANDX_TEXTPREF)
        hostLoader = cl
        if (Config.addonAvailable()) runCatching { AesHealth.install(api, cl) }
            .onFailure { L.w("Settings", "AES health hook: $it") }
        changeListener = cl.cls(CHANGE_LISTENER)
        val hasCategory = cl.cls(MIUIX_CATEGORY) != null || cl.cls(ANDX_CATEGORY) != null
        if (checkboxCls == null || changeListener == null || !hasCategory) {
            L.w("Settings", "preference classes missing")
            return
        }

        val main = cl.cls(FRAG) ?: run { L.w("Settings", "MainSettingsFragment missing"); return }
        main.methodAny("adjustIfShowDevPref")?.let { m ->
            api.hook(m).intercept { chain ->
                renameDevEntry(chain.getThisObject())
                reAddDevEntry(chain.getThisObject())
                null
            }
            L.i("Settings", "adjustIfShowDevPref hooked")
        }
        main.methodAny("changeDevPrefStatus")?.let { m ->
            api.hook(m).intercept { chain ->
                renameDevEntry(chain.getThisObject())
                reAddDevEntry(chain.getThisObject())
                null
            }
            L.i("Settings", "changeDevPrefStatus hooked")
        }
        main.methodAny("onResume")?.let { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                renameDevEntry(chain.getThisObject())
                updateClipboardRows(chain.getThisObject())
                null
            }
            L.i("Settings", "MainSettingsFragment.onResume hooked")
        }
        main.method("setClipboardEnable", BOOL)?.let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                updateClipboardRows(chain.getThisObject())
                result
            }
        }
        installClipboardEditor(api, cl)
        main.methodAny("onCreatePreferences")?.let { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val self: Any = chain.getThisObject() ?: return@intercept null
                if (Config.addonAvailable()) runCatching { addRuntimeStatus(self) }
                    .onFailure { L.w("Settings", "runtime status row: $it") }
                runCatching { injectCopyDirectMenu(self) }
                    .onFailure { L.w("Settings", "copyDirect menu inject failed: $it") }
                null
            }
            L.i("Settings", "MainSettingsFragment.onCreatePreferences hooked")
        }
        // 复制直达入口改用宿主 Preference 点击监听（见 bindClick），
        // 不再依赖 onNavigateToScreen —— 它由父类 PreferenceFragmentCompat 声明，methodAny 查不到。

        cl.cls(DEV_ACT)?.methodAny("onDestroy")?.let { method ->
            api.hook(method).intercept { chain ->
                val act = chain.getThisObject() as? Activity
                customPages.remove(act)?.dispose()
                refreshPages.remove(act)
                chain.proceed()
            }
        }
        cl.cls("miuix.appcompat.app.AppCompatActivity")?.method("onPostResume")?.let { method ->
            api.hook(method).intercept { chain ->
                val result = chain.proceed()
                refreshPages[chain.getThisObject() as? Activity]?.let { refresh ->
                    runCatching(refresh).onFailure { L.w("Settings", "refresh settings: $it") }
                }
                result
            }
        }
        val holder = cl.cls("androidx.preference.PreferenceViewHolder")
        val adapter = cl.cls("miuix.preference.PreferenceGroupAdapter")
        val slider = cl.cls("miuix.slidingwidget.widget.SlidingButton")
        val helperField = slider?.field("mHelper")
        val animateToggle = cl.cls("miuix.slidingwidget.widget.SlidingButtonHelper")?.method("animateToggle")
        val customButtons = Collections.newSetFromMap(WeakHashMap<CompoundButton, Boolean>())
        if (holder != null && adapter != null) {
            val getItem = adapter.getMethod("getItem", INT)
            val itemView = holder.getField("itemView")
            adapter.method("onBindViewHolder", holder, INT)?.let { method ->
                api.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val pref = getItem.invoke(chain.getThisObject(), chain.getArg(1))
                    val key = pref.callNoArgs("getKey") as? String
                    val ruleId = key?.takeIf { it.startsWith(CUSTOM_RULE_PREF) }?.removePrefix(CUSTOM_RULE_PREF)
                    val row = itemView.get(chain.getArg(0)) as View
                    val button = row.findViewById<CompoundButton>(android.R.id.checkbox)
                    if (button != null) {
                        val edit = pref?.let(customRuleEdits::get)
                        if (ruleId != null && edit != null) {
                            customButtons.add(button)
                            button.isClickable = true
                            button.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            button.contentDescription = pref.callNoArgs("getTitle") as? CharSequence
                            row.accessibilityDelegate = null
                            row.setOnTouchListener { view, event ->
                                if (event.actionMasked == MotionEvent.ACTION_DOWN) view.isPressed = true
                                false
                            }
                            row.setOnClickListener {
                                it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                edit(ruleId)
                            }
                        } else {
                            if (customButtons.remove(button)) {
                                button.isClickable = false
                                button.contentDescription = null
                            }
                            if (row.isClickable && slider?.isInstance(button) == true && helperField != null && animateToggle != null) {
                                // Use the same slider transition (including MIUI haptics) as a tap on the thumb.
                                row.setOnClickListener {
                                    if (button.isEnabled) animateToggle.invoke(helperField.get(button))
                                }
                            }
                        }
                    }
                    val sortable = pref?.let(secondaryDragRows::get)
                    val previousSort = secondaryBoundViews.remove(row)
                    if (sortable != null || previousSort != null) {
                        // A stationary hold belongs to the native portal recognizer. Starting Android
                        // drag-and-drop from onLongClick cancels its still-pending touch stream.
                        row.setOnLongClickListener(null)
                        row.isLongClickable = false
                        row.setOnTouchListener(sortable?.let(::sortTouchListener))
                        row.setOnDragListener(sortable?.let { target -> View.OnDragListener { view, event ->
                            val source = event.localState as? SecondaryDragRow
                            if (source == null || source.move !== target.move) false else when (event.action) {
                                DragEvent.ACTION_DRAG_STARTED -> true
                                DragEvent.ACTION_DRAG_ENTERED -> { view.alpha = if (source.key != target.key) 0.65f else 1f; true }
                                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> { view.alpha = 1f; true }
                                DragEvent.ACTION_DROP -> {
                                    view.alpha = 1f
                                    target.move(source.key, target.key)
                                    true
                                }
                                else -> true
                            }
                        } })
                        row.alpha = 1f
                        if (sortable != null) secondaryBoundViews[row] = sortable
                    }
                    result
                }
            }
        }
        cl.cls("androidx.fragment.app.FragmentActivity")
            ?.method("onActivityResult", INT, INT, android.content.Intent::class.java)?.let { method ->
                api.hook(method).intercept { chain ->
                    val page = customPages[chain.getThisObject() as? android.app.Activity]
                    val request = chain.getArg(0) as? Int
                    if (page != null && (request == CustomRulesPage.IMPORT || request == CustomRulesPage.EXPORT)) {
                        page.onFileResult(request, chain.getArg(1) as Int, chain.getArg(2) as? android.content.Intent)
                        null
                    } else chain.proceed()
                }
            }

        cl.cls(DEV_ACT)?.methodAny("onCreate")?.let { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val act = chain.getThisObject()
                if (act is Activity) pages.add(act)
                if (act is android.app.Activity && act.intent.getStringExtra(EXTRA_COPY_PAGE) == EXTRA_COPY_VALUE &&
                    copyDirectCategory(act) == RuleFormat.PAGE) {
                    setTitle(act, "自定义规则")
                    runCatching {
                        customPages.getOrPut(act) { CustomRulesPage(act) }.apply {
                            onOpenRepo = {
                                act.startActivity(android.content.Intent(act, act.javaClass)
                                    .putExtra("action_bar_title", "规则仓库")
                                    .putExtra(EXTRA_COPY_PAGE, EXTRA_COPY_VALUE)
                                    .putExtra(EXTRA_COPY_CATEGORY, CATEGORY_RULE_REPO))
                            }
                        }.attach()
                    }.onFailure { L.w("Settings", "custom rules toolbar unavailable: $it") }
                    return@intercept null
                }
                if (act is android.app.Activity && act.intent.getStringExtra(EXTRA_COPY_PAGE) == EXTRA_COPY_VALUE &&
                    copyDirectCategory(act) == CATEGORY_RULE_REPO) {
                    setTitle(act, "规则仓库")
                    runCatching { customPages.getOrPut(act) { CustomRulesPage(act) }.attachRepoLink() }
                    .onFailure { L.w("Settings", "rule repo toolbar unavailable: $it") }
                    return@intercept null
                }
                val title = runCatching {
                    val intent = act.javaClass.getMethod("getIntent").invoke(act)
                    val v = intent.javaClass.getMethod("getStringExtra", String::class.java)
                        .invoke(intent, EXTRA_COPY_PAGE) as? String
                    if (EXTRA_COPY_VALUE == v) {
                        if (copyDirectCategory(act) == CATEGORY_RULE_REPO) "规则仓库"
                        else copyDirectCategory(act)?.let { key ->
                            (act as? Context)?.let { ctx ->
                                CopyDirectCatalog.read(ctx).sections.firstOrNull { it.key == key && it.opensPage }?.title
                                    ?: key.takeIf { id -> CustomRules.read(ctx).any { it.pageId == id } }
                            }
                        } ?: "复制直达"
                    } else TITLE
                }.getOrDefault(TITLE)
                setTitle(act, title)
                null
            }
            L.i("Settings", "DevModeActivity.onCreate hooked")
        }
        cl.cls("miuix.preference.PreferenceFragment")?.method("onViewCreated", View::class.java, Bundle::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed()
                val frag = chain.getThisObject() ?: return@intercept result
                val act = frag.callNoArgs("getActivity") as? Activity ?: return@intercept result
                if (act.intent.getStringExtra(EXTRA_COPY_PAGE) != EXTRA_COPY_VALUE) return@intercept result
                val rootView = chain.getArg(0) as? View ?: return@intercept result
                val container = rootView as? FrameLayout
                    ?: rootView.findViewById<View>(android.R.id.list_container) as? FrameLayout
                    ?: return@intercept result
                runCatching {
                    when (copyDirectCategory(act)) {
                        RuleFormat.PAGE -> customPages.getOrPut(act) { CustomRulesPage(act) }.attachList(container)
                        CATEGORY_RULE_REPO -> customPages.getOrPut(act) { CustomRulesPage(act) }.attachRepo(container)
                        else -> Unit
                    }
                }.onFailure { L.w("Settings", "rule page view: $it") }
                result
            }
        }
        cl.cls(DEV_FRAG)?.methodAny("onCreatePreferences")?.let { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val self: Any = chain.getThisObject() ?: return@intercept null
                runCatching { ensureDevPage(self) }
                    .onFailure { L.w("Settings", "dev page inject failed: $it") }
                null
            }
            L.i("Settings", "DevModeFragment.onCreatePreferences hooked")
        }
    }

    // ---------------- 主设置页入口 ----------------

    private fun entries(main: Any?): Any? =
        main.fieldDeep("mDevPreference")?.let { runCatching { it.get(main) }.getOrNull() }

    private fun renameDevEntry(main: Any?) {
        val dev = entries(main) ?: return
        setAny(dev, "setTitle", CharSequence::class.java, TITLE)
        setAny(dev, "setSummary", CharSequence::class.java, null)
        setAny(dev, "setVisible", BOOL, true)
    }

    private fun reAddDevEntry(main: Any?) {
        if (main == null) return
        val cat = main.fieldDeep("mCommonSettingsCategory")
            ?.let { runCatching { it.get(main) }.getOrNull() }
        val dev = entries(main)
        if (cat != null && dev != null) addPref(cat, dev)
    }

    // ---------------- 模块设置页 ----------------

    /** intent extra：标记 DevModeActivity 这次承载的是「复制直达」页 */
    private const val EXTRA_COPY_PAGE = "taplus_page"
    private const val EXTRA_COPY_VALUE = "copydirect"
    /** 三级页分类标识（section.key） */
    private const val EXTRA_COPY_CATEGORY = "taplus_category"
    /** 规则仓库二级页的 category 标识 */
    private const val CATEGORY_RULE_REPO = "taplus_rule_repo"
    private val customPages = WeakHashMap<Activity, CustomRulesPage>()
    private val refreshPages = WeakHashMap<Activity, () -> Unit>()
    private val customRuleEdits = WeakHashMap<Any, (String) -> Unit>()
    private data class SecondaryDragRow(val key: String, val move: (String, String) -> Unit)
    private fun sortTouchListener(entry: SecondaryDragRow): View.OnTouchListener {
        var tracking = false
        var ready = false
        var downX = 0f
        var downY = 0f
        var arm: Runnable? = null
        return View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tracking = true
                    ready = false
                    downX = event.rawX
                    downY = event.rawY
                    arm?.let(view::removeCallbacks)
                    val task = Runnable {
                        if (tracking && view.isAttachedToWindow && view.isPressed && secondaryBoundViews[view] === entry) {
                            // Keep the next move with the row rather than starting a list scroll.
                            ready = true
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    arm = task
                    view.postDelayed(task, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> if (tracking) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    val slop = ViewConfiguration.get(view.context).scaledTouchSlop
                    if (dx * dx + dy * dy > slop * slop) {
                        tracking = false
                        val armed = ready
                        if (armed) view.parent?.requestDisallowInterceptTouchEvent(false)
                        ready = false
                        if (armed && view.startDragAndDrop(ClipData.newPlainText("排序", ""),
                                View.DragShadowBuilder(view), entry, 0)) {
                            view.isPressed = false
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            return@OnTouchListener true
                        }
                    }
                }
                else -> {
                    tracking = false
                    arm?.let(view::removeCallbacks)
                    if (ready) view.parent?.requestDisallowInterceptTouchEvent(false)
                    ready = false
                }
            }
            false
        }
    }

    private val secondaryDragRows = WeakHashMap<Any, SecondaryDragRow>()
    private val secondaryBoundViews = WeakHashMap<View, SecondaryDragRow>()
    private const val CUSTOM_RULE_PREF = "taplus_custom_rule_"

    private fun copyDirectCategory(act: Any): String? = runCatching {
        val intent = act.javaClass.getMethod("getIntent").invoke(act)
        intent.javaClass.getMethod("getStringExtra", String::class.java)
            .invoke(intent, EXTRA_COPY_CATEGORY) as? String
    }.getOrNull()

    private fun isCopyDirectPage(frag: Any): Boolean = runCatching {
        val act = frag.callNoArgs("getActivity") ?: return false
        val intent = act.javaClass.getMethod("getIntent").invoke(act)
        val extra = intent.javaClass.getMethod("getStringExtra", String::class.java)
            .invoke(intent, EXTRA_COPY_PAGE) as? String
        EXTRA_COPY_VALUE == extra
    }.getOrDefault(false)

    private fun ensureDevPage(frag: Any) {
        val ctx = prefContext(frag) ?: return
        val root = frag.callNoArgs("getPreferenceScreen") ?: return
        val activity = frag.callNoArgs("getActivity") as? Activity ?: return
        if (isCopyDirectPage(frag)) {
            val act = frag.callNoArgs("getActivity")
            injectCopyDirectIntoDev(ctx, frag, root, act?.let { copyDirectCategory(it) })
            return
        }
        setAny(root, "setTitle", CharSequence::class.java, TITLE)

        // 保留的环境开关加上用途说明（setSummary 可能被宿主 onBind 覆盖，onResume 里会再设一次）
        val nativeSummaries = mapOf(
            "server_preview_pref" to "环境云端接口指向预览服务器，可能不稳定。",
            "server_staging_pref" to "环境云端接口指向预发布服务器，可能不稳定。",
        )
        for ((key, summary) in nativeSummaries) {
            findPref(frag, key)?.let { setAny(it, "setSummary", CharSequence::class.java, summary) }
        }

        val tpl = findPref(frag, "server_preview_pref") ?: run {
            L.w("Settings", "server_preview_pref missing, skip inject")
            return
        }
        (tpl.callNoArgs("getParent"))?.let { hostCategory[frag] = it }
        prefClass[frag] = tpl.javaClass

        // 保留的原生项排在最前
        for (key in arrayOf(
            "server_preview_pref", "server_staging_pref",
        )) {
            findPref(frag, key)?.let { setAny(it, "setOrder", INT, -1000) }
        }
        hideDevSwitch(frag)
        findPref(frag, "ocr_use_server_pref")?.let { setAny(it, "setVisible", BOOL, false) }

        val cat = hostCategory[frag] ?: run { L.w("Settings", "host category missing"); return }
        if (injected[frag] == null) {
            setAny(cat, "setTitle", CharSequence::class.java, "主模块")
            injected[frag] = addSwitches(ctx, cat, prefClass[frag]!!)
            if (Config.addonAvailable()) addAddonGroup(ctx, activity, root, cat.javaClass, tpl.javaClass)
            L.i("Settings", "module switches embedded")
        }
    }

    private fun addAddonGroup(ctx: Context, activity: Activity, root: Any, categoryClass: Class<*>, cls: Class<*>) {
        val category = newPref(categoryClass, ctx) ?: return
        setAny(category, "setTitle", CharSequence::class.java, ADDON_TITLE)
        setAny(category, "setVisible", BOOL, false)
        if (!addPref(root, category)) return
        for (option in listOf(Config.APP_HOLD, Config.LAYOUT, Config.FORMAT_CONVERSION, Config.STICKER_FRAME_CAPTURE)) {
            val row = newPref(cls, ctx) ?: continue
            setKey(row, option.key)
            setAny(row, "setTitle", CharSequence::class.java, option.title)
            setAny(row, "setSummary", CharSequence::class.java, option.summary)
            setAny(row, "setPersistent", BOOL, false)
            val saved = Config.globalString(ctx, option.key)?.toBooleanStrictOrNull() ?: option.default
            setAny(row, "setChecked", BOOL, saved)
            if (!addPref(category, row)) continue
            if (option == Config.FORMAT_CONVERSION) {
                val format = addAnimationFormat(ctx, category, saved)
                bindChangeListener(cls, row, option) { enabled -> setAny(format, "setVisible", BOOL, enabled) }
            } else bindChangeListener(cls, row, option)
        }
        val group = java.lang.ref.WeakReference(category)
        AesHealth.observe(activity) { status ->
            group.get()?.let { setAny(it, "setVisible", BOOL, status.clientLoaded) }
        }
    }

    private fun hideDevSwitch(frag: Any) {
        val pref = findPref(frag, DEV_PREF_KEY) ?: run {
            L.w("Settings", "dev switch not found by key $DEV_PREF_KEY")
            return
        }
        val parent = pref.callNoArgs("getParent")
        if (parent != null && removePref(parent, pref)) {
            L.i("Settings", "dev switch removed")
            return
        }
        setAny(pref, "setVisible", BOOL, false)
    }

    private fun addSwitches(ctx: Context, cat: Any, cls: Class<*>): MutableList<Any> {
        val added = ArrayList<Any>()
        var order = 0
        for (meta in Config.SWITCHES) {
            val pref = newPref(cls, ctx) ?: continue
            setKey(pref, meta.key)
            setAny(pref, "setTitle", CharSequence::class.java, meta.title)
            setAny(pref, "setSummary", CharSequence::class.java, meta.summary)
            setAny(pref, "setPersistent", BOOL, false)
            setAny(pref, "setChecked", BOOL, Config.get(ctx, meta.key))
            setAny(pref, "setOrder", INT, order++)
            bindChangeListener(cls, pref, meta)
            if (!addPref(cat, pref)) continue
            added.add(pref)
            if (meta.key == Config.SCREEN_HOLD) {
                addHoldDelay(ctx, cat, order++, extra = false)
                addHoldDelay(ctx, cat, order++, extra = true)
                if (android.os.Build.VERSION.SDK_INT >= 34) addAccessibilityEntry(ctx, cat, order++)
            }
        }
        L.i("Settings", "embedded ${added.size} switches")
        return added
    }

    private fun addAnimationFormat(ctx: Context, category: Any, enabled: Boolean): Any? {
        val cls = hostLoader?.cls("miuix.preference.DropDownPreference") ?: return null
        val pref = newPref(cls, category.callNoArgs("getContext") as? Context ?: ctx) ?: return null
        val listener = changeListener ?: return null
        return runCatching {
            val formats = Config.ANIMATION_FORMATS
            val textArray = Array<CharSequence>::class.java
            setKey(pref, Config.ANIMATION_FORMAT)
            setFieldDeep(pref, "mPersistent", false)
            setFieldDeep(pref, "mCardEnable", true)
            setAny(pref, "setTitle", CharSequence::class.java, "动图格式")
            setAny(pref, "setVisible", BOOL, enabled)
            cls.getMethod("setEntries", textArray).invoke(pref, formats.values.toTypedArray<CharSequence>())
            cls.getMethod("setEntryValues", textArray).invoke(pref, formats.keys.toTypedArray<CharSequence>())
            cls.getMethod("setValue", String::class.java).invoke(pref, Config.animationFormat(ctx))
            val handler = java.lang.reflect.Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { _, _, args ->
                val value = args?.getOrNull(1) as? String
                value != null && value in formats && Config.putGlobalString(ctx, Config.ANIMATION_FORMAT, value)
            }
            cls.getMethod("setOnPreferenceChangeListener", listener).invoke(pref, handler)
            pref.takeIf { addPref(category, it) }
        }.onFailure { L.w("Settings", "animation format dropdown: ${it.cause ?: it}") }.getOrNull()
    }

    private fun addBrowserChoice(ctx: Context, parent: Any, key: String, title: String): Any? {
        val cls = hostLoader?.cls("miuix.preference.DropDownPreference") ?: return null
        val pref = newPref(cls, parent.callNoArgs("getContext") as? Context ?: ctx) ?: return null
        val listener = changeListener ?: return null
        return runCatching {
            val choices = BubbleIcon.browserChoices(ctx)
            val selected = BubbleIcon.browserChoice(ctx).takeIf { it in choices } ?: BubbleIcon.SYSTEM_BROWSER
            val textArray = Array<CharSequence>::class.java
            setKey(pref, key)
            setFieldDeep(pref, "mPersistent", false)
            setFieldDeep(pref, "mCardEnable", true)
            cls.getMethod("setTitle", CharSequence::class.java).invoke(pref, title)
            cls.getMethod("setEntries", textArray).invoke(pref, choices.values.toTypedArray<CharSequence>())
            cls.getMethod("setEntryValues", textArray).invoke(pref, choices.keys.toTypedArray<CharSequence>())
            cls.getMethod("setValue", String::class.java).invoke(pref, selected)
            val handler = java.lang.reflect.Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { _, _, args ->
                val value = args?.getOrNull(1) as? String
                value != null && value in choices && BubbleIcon.saveBrowserChoice(ctx, value)
            }
            cls.getMethod("setOnPreferenceChangeListener", listener).invoke(pref, handler)
            pref.takeIf { addPref(parent, it) }
        }.onFailure { L.w("Settings", "browser dropdown: ${it.cause ?: it}") }.getOrNull()
    }

    private fun addAccessibilityEntry(ctx: Context, category: Any, order: Int) {
        val cls = textPrefCls ?: return
        val row = newPref(cls, category.callNoArgs("getContext") as? Context ?: ctx) ?: return
        setKey(row, "taplus_accessibility_entry")
        setAny(row, "setTitle", CharSequence::class.java, "无障碍文字抓取")
        fun refresh() {
            val enabled = runCatching { CaptureRequest.enabled(ctx) }.getOrDefault(false)
            val summary = if (enabled) "已开启。普通抓取未命中时读取触点原文，开启「强制抓取」后可回退到 OCR"
                else "未开启。点此进入系统辅助功能，在「已下载的应用」中开启「传送门增强 · 文字抓取」"
            setAny(row, "setSummary", CharSequence::class.java, summary)
        }
        refresh()
        if (ctx is Activity) refreshPages[ctx] = ::refresh
        setAny(row, "setPersistent", BOOL, false)
        setAny(row, "setOrder", INT, order)
        bindClick(cls, row) {
            runCatching {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        }
        addPref(category, row)
    }

    private fun addHoldDelay(ctx: Context, category: Any, order: Int, extra: Boolean): Any? {
        val cls = hostLoader?.cls("miuix.preference.DropDownPreference") ?: return null
        val themedContext = category.callNoArgs("getContext") as? Context ?: ctx
        val pref = newPref(cls, themedContext) ?: return null
        val listener = changeListener ?: return null
        return runCatching {
            val key = if (extra) Config.FORCE_HOLD_EXTRA else Config.NATIVE_HOLD_DELAY
            val choices = if (extra) Config.FORCE_HOLD_EXTRA_CHOICES else Config.NATIVE_HOLD_CHOICES
            val labels = choices.map { if (extra) "+$it ms" else "$it ms" }.toTypedArray<CharSequence>()
            val values = choices.map { it.toString() }.toTypedArray<CharSequence>()
            val text = CharSequence::class.java
            val textArray = Array<CharSequence>::class.java
            setKey(pref, key)
            setFieldDeep(pref, "mPersistent", false)
            cls.getMethod("setTitle", text).invoke(pref, if (extra) "强制抓取长按时间" else "普通抓取长按时间")
            cls.getMethod("setSummary", text).invoke(pref, if (extra) "普通抓取之后的额外等待时间" else "设置按住多久后读取应用内容")
            cls.getMethod("setOrder", INT).invoke(pref, order)
            cls.getMethod("setEntries", textArray).invoke(pref, labels)
            cls.getMethod("setEntryValues", textArray).invoke(pref, values)
            cls.getMethod("setValue", String::class.java).invoke(pref, (if (extra) Config.forceHoldExtra(ctx) else Config.nativeHoldDelay(ctx)).toString())
            val handler = java.lang.reflect.Proxy.newProxyInstance(
                listener.classLoader, arrayOf(listener),
            ) { _, _, args ->
                val ms = (args?.getOrNull(1) as? String)?.toIntOrNull()
                if (ms == null || ms !in choices) false
                else {
                    if (!Config.putGlobalString(ctx, key, ms.toString())) return@newProxyInstance false
                    if (!extra) Config.syncNativeHold(ctx)
                    true
                }
            }
            cls.getMethod("setOnPreferenceChangeListener", listener).invoke(pref, handler)
            // Like operation_mode_pref, this is a category child, not a standalone screen row.
            // Programmatically created BasePreference also needs its own card style enabled.
            setFieldDeep(pref, "mCardEnable", true)
            if (!addPref(category, pref)) return null
            L.i("Settings", "hold delay dropdown added to developer category")
            pref
        }.onFailure {
            L.w("Settings", "hold delay dropdown: ${it.cause ?: it}")
        }.getOrNull()
    }

    private fun addRuntimeStatus(fragment: Any) {
        val key = "taplus_aes_health"
        if (findPref(fragment, key) != null) return
        val cls = textPrefCls ?: return
        val activity = fragment.callNoArgs("getActivity") as? Activity ?: return
        val category = fragment.fieldDeep("mCommonSettingsCategory")?.get(fragment) ?: return
        val themedContext = category.callNoArgs("getContext") as? Context ?: activity
        val pref = newPref(cls, themedContext) ?: return
        val text = CharSequence::class.java
        val title = "运行状态"
        val checking = "正在检查…"
        setKey(pref, key)
        setAny(pref, "setTitle", text, title)
        setAny(pref, "setSummary", text, checking)
        setAny(pref, "setPersistent", BOOL, false)
        setFieldDeep(pref, "mCardEnable", true)
        (entries(fragment)?.callNoArgs("getOrder") as? Int)?.let { setAny(pref, "setOrder", INT, it) }
        var details = checking
        var messageView: java.lang.ref.WeakReference<android.widget.TextView>? = null
        bindClick(cls, pref) {
            runCatching {
                val type = activity.classLoader.loadClass("miuix.appcompat.app.AlertDialog\$Builder")
                val builder = type.getConstructor(Context::class.java).newInstance(activity)
                type.getMethod("setTitle", text).invoke(builder, title)
                type.getMethod("setMessage", text).invoke(builder, details)
                type.getMethod("setPositiveButton", text, android.content.DialogInterface.OnClickListener::class.java)
                    .invoke(builder, "确定", null)
                val dialog = type.getMethod("create").invoke(builder) as android.app.Dialog
                dialog.show()
                (dialog.callNoArgs("getMessageView") as? android.widget.TextView)?.let {
                    messageView = java.lang.ref.WeakReference(it)
                }
            }.onFailure { L.w("Settings", "runtime status dialog: $it") }.isSuccess
        }
        if (!addPref(category, pref)) return
        val row = java.lang.ref.WeakReference(pref)
        AesHealth.observe(activity) { status ->
            details = status.details()
            row.get()?.let { setAny(it, "setSummary", text, status.summary) }
            messageView?.get()?.text = details
        }
    }

    private const val COPY_DIRECT_PREF = "taplus_copy_direct_entry"

    private fun updateClipboardRows(frag: Any?) {
        if (frag == null) return
        val trigger = findPref(frag, "enable_clipboard_pref") ?: return
        val visible = trigger.callNoArgs("isVisible") == true && trigger.callNoArgs("isChecked") == true
        for (key in listOf(Config.EDIT_CLIPBOARD.key, COPY_DIRECT_PREF)) {
            findPref(frag, key)?.let { setAny(it, "setVisible", BOOL, visible) }
        }
    }

    private fun injectCopyDirectMenu(frag: Any) {
        (frag.callNoArgs("getActivity") as? Activity)?.let { pages.add(it) }
        val ctx = prefContext(frag) ?: return
        val clipboard = findPref(frag, "enable_clipboard_pref") ?: return
        if (findPref(frag, COPY_DIRECT_PREF) != null) {
            updateClipboardRows(frag)
            return
        }
        val parent = clipboard.callNoArgs("getParent") ?: return
        val editorCls = checkboxCls ?: return
        val editor = newPref(editorCls, ctx) ?: return
        val meta = Config.EDIT_CLIPBOARD
        val cls = textPrefCls ?: return
        val row = newPref(cls, ctx) ?: return
        val order = (clipboard.callNoArgs("getOrder") as? Int) ?: 0
        val count = (parent.callNoArgs("getPreferenceCount") as? Int) ?: 0
        val getChild = parent.javaClass.getMethod("getPreference", INT)
        for (index in count - 1 downTo 0) {
            val child = getChild.invoke(parent, index) ?: continue
            val childOrder = child.callNoArgs("getOrder") as? Int ?: continue
            if (childOrder > order && childOrder <= Int.MAX_VALUE - 2) {
                setAny(child, "setOrder", INT, childOrder + 2)
            }
        }
        val visible = clipboard.callNoArgs("isVisible") == true && clipboard.callNoArgs("isChecked") == true
        setKey(editor, meta.key)
        setAny(editor, "setTitle", CharSequence::class.java, meta.title)
        setAny(editor, "setSummary", CharSequence::class.java, meta.summary)
        setAny(editor, "setPersistent", BOOL, false)
        setAny(editor, "setChecked", BOOL, Config.get(ctx, meta.key))
        setAny(editor, "setOrder", INT, order + 1)
        setAny(editor, "setVisible", BOOL, visible)
        bindChangeListener(editorCls, editor, meta)
        addPref(parent, editor)

        setKey(row, COPY_DIRECT_PREF)
        setAny(row, "setTitle", CharSequence::class.java, "复制直达")
        setAny(row, "setPersistent", BOOL, false)
        setAny(row, "setOrder", INT, order + 2)
        setAny(row, "setVisible", BOOL, visible)
        val activity = frag.callNoArgs("getActivity") as? Context
        bindClick(cls, row) {
            val dev = hostLoader?.cls(DEV_ACT) ?: return@bindClick false
            runCatching {
                InvokeHook.beforeCopyDirectPage(activity ?: ctx)
                (activity ?: ctx).startActivity(android.content.Intent(activity ?: ctx, dev)
                    .putExtra("action_bar_title", "复制直达").putExtra(EXTRA_COPY_PAGE, EXTRA_COPY_VALUE))
            }.onFailure { L.w("Settings", "open copy direct: $it") }.isSuccess
        }
        if (addPref(parent, row)) L.i("Settings", "copy direct entry embedded")
    }

    /**
     * 复制直达二级/三级页（使用宿主原生 preference 控件）。
     * 二级页：分类入口与浏览器下拉选项，点击 -> 新开 DevModeActivity（宿主原生转场动画 + 返回栈）。
     * 三级页：分类总开关 + 「支持打开的应用」App 开关，不显示图标。
     */
    private fun injectCopyDirectIntoDev(ctx: Context, frag: Any, root: Any, categoryKey: String?) {
        val tpl = findPref(frag, "server_preview_pref")
        val parent = tpl?.callNoArgs("getParent") ?: root
        val boxCls = tpl?.javaClass
            ?: hostLoader?.cls(MIUIX_CHECKBOX) ?: hostLoader?.cls(ANDX_CHECKBOX) ?: run {
                L.w("Settings", "copy direct: checkbox class missing"); return
            }
        val catCls = tpl?.callNoArgs("getParent")?.javaClass
            ?: hostLoader?.cls(MIUIX_CATEGORY) ?: hostLoader?.cls(ANDX_CATEGORY) ?: run {
                L.w("Settings", "copy direct: category class missing"); return
            }

        // 清掉宿主原生 inflate 的项（开发者模式/preview/staging/OCR）
        for (k in arrayOf("developer_mode_pref", "server_preview_pref", "server_staging_pref", "ocr_use_server_pref")) {
            val p = findPref(frag, k) ?: continue
            val pg = p.callNoArgs("getParent") ?: continue
            removePref(pg, p)
        }

        if (categoryKey == CATEGORY_RULE_REPO) return
        if (categoryKey == RuleFormat.PAGE) {
            val act = frag.callNoArgs("getActivity") as? Activity ?: return
            val page = customPages.getOrPut(act) { CustomRulesPage(act) }
            refreshPages[act] = page::refresh
            return
        }
        val catalog = CopyDirectCatalog.read(ctx)
        if (categoryKey == null) {
            setAny(root, "setTitle", CharSequence::class.java, "复制直达")
            val act = frag.callNoArgs("getActivity") as? Activity ?: return
            val entryClass = textPrefCls ?: boxCls
            val prefs = ctx.getSharedPreferences("taplus_copy_direct_order", Context.MODE_PRIVATE)
            var last: List<RuleFormat.Entry>? = null
            val refresh: () -> Unit = refresh@{
                val custom = CustomRules.read(ctx).filter { it.pageId.isNotEmpty() || it.switchTitle.isNotEmpty() }
                if (custom == last) return@refresh
                last = custom
                clearPrefs(parent)
                val rows = linkedMapOf<String, Any>()
                val pageKeys = linkedSetOf<String>()
                fun page(key: String, title: String, id: String): Any? {
                    val row = newPref(entryClass, ctx) ?: return null
                    setKey(row, key)
                    setAny(row, "setTitle", CharSequence::class.java, title)
                    setAny(row, "setPersistent", BOOL, false)
                    bindClick(entryClass, row) { openCopyDirectPage(act, id) }
                    return row
                }
                page("taplus_custom_rules_entry", "自定义规则", RuleFormat.PAGE)?.let { row ->
                    rows["taplus_custom_rules_entry"] = row
                    pageKeys.add("taplus_custom_rules_entry")
                }
                catalog.sections.filter { it.opensPage }.forEach { category ->
                    val key = "taplus_cd_cat_${category.key}"
                    page(key, category.title, category.key)?.let { rows[key] = it; pageKeys.add(key) }
                }
                val builtIn = catalog.sections.map { it.key }.toSet()
                custom.map { it.pageId }.filter { it.isNotEmpty() && it !in builtIn }.distinct().forEach { id ->
                    val key = "taplus_cd_custom_page_$id"
                    page(key, id, id)?.let { rows[key] = it; pageKeys.add(key) }
                }
                catalog.sections.filterNot { it.opensPage }.forEach { category ->
                    val key = "taplus_cd_sw_${category.key}"
                    val row = if (category.key == BubbleIcon.WEBSITE_ENABLED) {
                        addBrowserChoice(ctx, parent, key, category.title)
                    } else addDirectPref(ctx, parent, boxCls, key, category.title, category.summary, category.key, 0)
                    if (row != null) rows[key] = row
                }
                catalog.rules.filter { it.onSecondary && it.key.isNotEmpty() }.distinctBy { it.key }.forEach { app ->
                    val key = "taplus_cd_app_${app.key}"
                    addDirectPref(ctx, parent, boxCls, key, app.name, null, app.key, 0)?.let { rows[key] = it }
                }
                custom.filter { it.pageId.isEmpty() }.forEach { row ->
                    addCustomRulePref(ctx, parent, boxCls, row, row.switchTitle)?.let { rows[CUSTOM_RULE_PREF + row.id] = it }
                }
                val order = runCatching {
                    val saved = JSONArray(prefs.getString("rows", "[]"))
                    List(saved.length()) { saved.getString(it) }.distinct().filter { it in rows }.toMutableList()
                }.getOrElse { mutableListOf() }
                rows.keys.filterNot(order::contains).forEach { key ->
                    val index = when {
                        key == "taplus_custom_rules_entry" -> 0
                        key in pageKeys -> order.indexOfLast { it in pageKeys } + 1
                        else -> order.size
                    }
                    order.add(index, key)
                }
                fun applyOrder() = order.forEachIndexed { i, key -> setAny(rows[key], "setOrder", INT, i) }
                val move: (String, String) -> Unit = { source, target ->
                    val index = order.indexOf(target)
                    if (source != target && index >= 0 && order.remove(source)) {
                        order.add(index, source)
                        prefs.edit().putString("rows", JSONArray(order).toString()).apply()
                        applyOrder()
                    }
                }
                rows.forEach { (key, row) ->
                    secondaryDragRows[row] = SecondaryDragRow(key, move)
                    if (key in pageKeys) addPref(parent, row)
                }
                applyOrder()
            }
            refreshPages[act] = refresh
            refresh()
            L.i("Settings", "copy direct category entries embedded")
            return
        }

        val category = catalog.sections.firstOrNull { it.key == categoryKey && it.opensPage }
        val customRows = CustomRules.read(ctx).filter { it.pageId == categoryKey }
        val title = category?.title ?: categoryKey.takeIf { customRows.isNotEmpty() } ?: return
        setAny(root, "setTitle", CharSequence::class.java, title)
        if (category != null) {
            // 三级页：分类总开关（单独一张卡片）
            val swGroup = newPref(catCls, ctx) ?: return
            addPref(parent, swGroup)
            addDirectPref(ctx, swGroup, boxCls, "taplus_cd_sw_${category.key}",
                category.title, category.summary, category.key, 0)

            // 三级页：「支持打开的应用」App 开关（单独一张卡片，无图标）
            val appGroup = newPref(catCls, ctx) ?: return
            setAny(appGroup, "setTitle", CharSequence::class.java, "支持打开的应用")
            addPref(parent, appGroup)
            val apps = catalog.rules.filter { it.section == category.key && !it.onSecondary && it.key.isNotEmpty() }.distinctBy { it.key }
            apps.forEachIndexed { idx, app ->
                addDirectPref(ctx, appGroup, boxCls, "taplus_cd_app_${app.key}",
                    app.name, null, app.key, idx)
            }
            L.i("Settings", "copy direct category embedded (${category.title}, ${apps.size} apps)")
        }
        if (customRows.isNotEmpty()) {
            val group = newPref(catCls, ctx) ?: return
            if (category != null) setAny(group, "setTitle", CharSequence::class.java, "自定义规则")
            addPref(parent, group)
            customRows.forEach { addCustomRulePref(ctx, group, boxCls, it, it.switchTitle.ifEmpty { it.name }) }
        }
    }

    private fun openCopyDirectPage(act: Activity, id: String): Boolean = runCatching {
        val dev = checkNotNull(hostLoader?.cls(DEV_ACT))
        act.startActivity(android.content.Intent(act, dev).putExtra("action_bar_title", "复制直达")
            .putExtra(EXTRA_COPY_PAGE, EXTRA_COPY_VALUE).putExtra(EXTRA_COPY_CATEGORY, id))
    }.onFailure { L.w("Settings", "open copy direct page: $it") }.isSuccess

    private fun addCustomRulePref(
        ctx: Context, group: Any, cls: Class<*>, row: RuleFormat.Entry, title: String, edit: ((String) -> Unit)? = null,
    ): Any? {
        val pref = newPref(cls, ctx) ?: return null
        setKey(pref, CUSTOM_RULE_PREF + row.id)
        if (edit != null) customRuleEdits[pref] = edit
        setAny(pref, "setTitle", CharSequence::class.java, title)
        setAny(pref, "setPersistent", BOOL, false)
        setAny(pref, "setChecked", BOOL, row.enabled)
        changeListener?.let { listener ->
            val proxy = java.lang.reflect.Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { _, _, args ->
                runCatching {
                    CustomRules.setEnabled(ctx, row.id, args[1] as Boolean)
                }.onFailure { L.w("Settings", "custom rule switch: $it") }.isSuccess
            }
            setOn(cls, pref, "setOnPreferenceChangeListener", listener, proxy)
        }
        return pref.takeIf { addPref(group, it) }
    }

    private fun addDirectPref(
        ctx: Context, group: Any, cls: Class<*>, key: String, label: String,
        summary: String?, secureKey: String, order: Int,
    ): Any? {
        val pref = newPref(cls, ctx) ?: return null
        setKey(pref, key)
        setAny(pref, "setTitle", CharSequence::class.java, label)
        if (summary != null) setAny(pref, "setSummary", CharSequence::class.java, summary)
        setAny(pref, "setPersistent", BOOL, false)
        setAny(pref, "setOrder", INT, order)
        val checked = runCatching {
            android.provider.Settings.Secure.getInt(ctx.contentResolver, secureKey, 1) != 0
        }.getOrDefault(true)
        setAny(pref, "setChecked", BOOL, checked)
        bindSecureChangeListener(cls, pref, secureKey)
        return pref.takeIf { addPref(group, it) }
    }

    /** Secure 开关切换 → 写 Settings.Secure（与 aicr 复制直达设置共用） */
    private fun bindSecureChangeListener(startCls: Class<*>, pref: Any, key: String) {
        val lc = changeListener ?: return
        val handler = java.lang.reflect.Proxy.newProxyInstance(
            lc.classLoader, arrayOf(lc),
        ) { _, _, args ->
            val v = args[1] as? Boolean ?: false
            runCatching {
                android.provider.Settings.Secure.putInt(
                    Runtime.ctx()?.contentResolver, key, if (v) 1 else 0,
                )
            }.onFailure { L.w("Settings", "secure put $key: $it") }
            L.i("Settings", "copyDirect $key -> $v")
            true
        }
        setOn(startCls, pref, "setOnPreferenceChangeListener", lc, handler)
    }

    /** 整行点击 -> 打开二级页（与「应用黑名单」用宿主 OnPreferenceClickListener 同款） */
    private fun bindClick(startCls: Class<*>, pref: Any, onClick: () -> Boolean) {
        val lc = hostLoader?.cls(CLICK_LISTENER) ?: run {
            L.w("Settings", "OnPreferenceClickListener missing")
            return
        }
        val handler = java.lang.reflect.Proxy.newProxyInstance(
            lc.classLoader, arrayOf(lc),
        ) { _, _, _ -> onClick() }
        setOn(startCls, pref, "setOnPreferenceClickListener", lc, handler)
    }

    private fun prefContext(fragment: Any): Context? =
        (fragment.callNoArgs("getContext") as? Context)
            ?: (fragment.callNoArgs("requireContext") as? Context)
            ?: Runtime.of(fragment)

    // ---------------- 监听 ----------------

    private fun bindChangeListener(startCls: Class<*>, pref: Any, meta: SwitchMeta, onSaved: ((Boolean) -> Unit)? = null) {
        val lc = changeListener ?: return
        val handler = java.lang.reflect.Proxy.newProxyInstance(
            lc.classLoader, arrayOf(lc),
        ) { _, _, args ->
            val v = args[1] as? Boolean ?: return@newProxyInstance false
            val saved = Config.set(Runtime.ctx(), meta.key, v)
            if (saved) {
                onSaved?.invoke(v)
                L.i("Settings", "${meta.key} -> $v")
            } else L.w("Settings", "could not save ${meta.key}")
            saved
        }
        setOn(startCls, pref, "setOnPreferenceChangeListener", lc, handler)
    }

    private fun setOn(startCls: Class<*>, target: Any, name: String, paramType: Class<*>, value: Any) {
        var k: Class<*>? = startCls
        while (k != null && k.name != "java.lang.Object") {
            val m = runCatching { k.getMethod(name, paramType) }.getOrNull()
            if (m != null) {
                runCatching { m.invoke(target, value) }
                    .onFailure { L.w("Settings", "$name: $it") }
                return
            }
            k = k.superclass
        }
        L.w("Settings", "$name not found from ${startCls.name}")
    }

    // ---------------- 反射小助手 ----------------

    private fun newPref(cls: Class<*>, ctx: Context): Any? = runCatching {
        cls.getConstructor(Context::class.java, AttributeSet::class.java).newInstance(ctx, null)
    }.onFailure { L.w("Settings", "construct ${cls.simpleName}: $it") }.getOrNull()

    /** 反射写唯一 key；mId 由 addPreference 统一分配，不要手动写。 */
    private fun setKey(pref: Any?, key: String) {
        if (pref == null) return
        setFieldDeep(pref, "mKey", key)
        setFieldDeep(pref, "mId", java.lang.Long.MAX_VALUE)
        setFieldDeep(pref, "mHasId", false)
    }

    private fun setFieldDeep(owner: Any?, name: String, value: Any?) {
        if (owner == null) return
        var k: Class<*>? = owner.javaClass
        while (k != null && k.name != "java.lang.Object") {
            val f = runCatching { k.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                runCatching { f.set(owner, value) }
                return
            }
            k = k.superclass
        }
    }

    private fun setAny(pref: Any?, name: String, paramType: Class<*>, value: Any?) {
        val obj = pref ?: return
        runCatching {
            var k: Class<*>? = obj.javaClass
            while (k != null && k.name != "java.lang.Object") {
                val m = runCatching { k.getMethod(name, paramType) }.getOrNull()
                if (m != null) { m.invoke(obj, value); return }
                k = k.superclass
            }
        }
    }

    private fun addPref(group: Any, pref: Any): Boolean {
        val add = group.javaClass.methods.firstOrNull {
            it.name == "addPreference" && it.parameterTypes.size == 1
        } ?: return false
        return runCatching { add.invoke(group, pref) == true }
            .onFailure { L.w("Settings", "addPreference failed: ${it.cause ?: it}") }
            .getOrDefault(false)
    }

    private fun clearPrefs(group: Any) {
        // This host's PreferenceGroup only exposes removePreference, not removeAll.
        val count = group.callNoArgs("getPreferenceCount") as Int
        val get = group.javaClass.getMethod("getPreference", INT)
        for (i in count - 1 downTo 0) removePref(group, get.invoke(group, i))
    }

    private fun removePref(group: Any, pref: Any): Boolean {
        val rm = group.javaClass.methods.firstOrNull {
            it.name == "removePreference" && it.parameterTypes.size == 1
        } ?: return false
        return runCatching { rm.invoke(group, pref) }.isSuccess
    }

    private fun findPref(frag: Any, key: String): Any? {
        val m = frag.javaClass.methods.firstOrNull {
            it.name == "findPreference" && it.parameterTypes.size == 1 &&
                (it.parameterTypes[0] == String::class.java || it.parameterTypes[0] == CharSequence::class.java)
        } ?: return null
        val arg: Any = if (m.parameterTypes[0] == String::class.java) key else key as CharSequence
        return runCatching { m.invoke(frag, arg) }.getOrNull()
    }

    private fun setTitle(activity: Any, title: String) {
        runCatching {
            activity.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(activity, title)
        }.onFailure { L.w("Settings", "setTitle: $it") }
    }
}
