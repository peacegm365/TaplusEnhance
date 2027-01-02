package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import com.taplus.enhance.compose.bindShortcutDropdown
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

internal object PowerLayoutHook {
    private const val PORTAL_TITLE = "唤醒传送门"
    private const val ASSISTANT = "launch_voice_assistant"
    private const val KEY = BackTapHook.POWER_KEY
    private const val PORTAL = BackTapHook.FUNCTION
    private const val PORTAL_ROW = "taplus_power_layout"

    private val options = BackTapHook.modes + ("none" to "关闭")

    fun showMode(row: Any, action: String?) {
        row.javaClass.getMethod("k", String::class.java).invoke(row, action?.takeIf { it in BackTapHook.modes } ?: "none")
    }

    fun addDropdown(cl: ClassLoader, anchor: Any, key: String, select: (Any, String) -> Boolean) {
        val pref = cl.loadClass("androidx.preference.Preference")
        val dropdown = cl.loadClass("miuix.preference.DropDownPreference")
        val ctx = pref.getMethod("getContext").invoke(anchor) as Context
        val group = pref.getMethod("getParent").invoke(anchor)
        val row = dropdown.getConstructor(Context::class.java).newInstance(ctx)
        pref.getMethod("setPersistent", BOOL).invoke(row, false)
        pref.getMethod("setKey", String::class.java).invoke(row, "taplus_$key")
        pref.getMethod("setTitle", CharSequence::class.java).invoke(row, PORTAL_TITLE)
        dropdown.getMethod("h", Array<CharSequence>::class.java).invoke(row, options.values.toTypedArray())
        dropdown.getMethod("i", Array<CharSequence>::class.java).invoke(row, options.keys.toTypedArray())
        val listener = cl.loadClass("androidx.preference.o")
        val proxy = java.lang.reflect.Proxy.newProxyInstance(cl, arrayOf(listener)) { self, method, args ->
            when (method.name) {
                "onPreferenceChange" -> select(row, args!![1] as String)
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                else -> "TaplusPowerMode"
            }
        }
        pref.getMethod("setOnPreferenceChangeListener", listener).invoke(row, proxy)
        val order = pref.getMethod("getOrder").invoke(anchor) as Int
        val setOrder = pref.getMethod("setOrder", INT)
        setOrder.invoke(row, order.coerceAtMost(Int.MAX_VALUE - 1))
        if (order < Int.MAX_VALUE) setOrder.invoke(anchor, order + 1)
        group.javaClass.getMethod("g", pref).invoke(group, row)
        showMode(row, Settings.System.getString(ctx.contentResolver, key))
    }

    fun installSettings(api: XposedInterface, cl: ClassLoader) {
        val page = cl.cls("f2.h") ?: return
        val preference = cl.cls("androidx.preference.Preference") ?: return
        val rowClass = cl.cls("miuix.preference.TextPreference") ?: return
        val item = page.getMethod("findPreference", CharSequence::class.java)
        val summary = preference.getMethod("setSummary", CharSequence::class.java)
        val getOrder = preference.getMethod("getOrder")
        val setOrder = preference.getMethod("setOrder", INT)
        val rowCtor = rowClass.getConstructor(Context::class.java, AttributeSet::class.java)
        val add = cl.cls("androidx.preference.PreferenceCategory")?.getMethod("g", preference) ?: return
        val functions = cl.cls("f2.t")?.method("i", String::class.java) ?: return
        val buildingPortal = ThreadLocal<Boolean>()
        // Both the overview's enabled label and the detail page use this mapping.
        api.hook(functions).intercept { chain ->
            if (chain.getArg(0) == PORTAL || (buildingPortal.get() == true && chain.getArg(0) == ASSISTANT)) {
                arrayListOf(KEY)
            } else chain.proceed()
        }
        fun refresh(fragment: Any) {
            val row = item.invoke(fragment, PORTAL) ?: return
            summary.invoke(row, "长按电源键0.5秒")
            val ctx = page.getMethod("getContext").invoke(fragment) as Context
            val action = Settings.System.getString(ctx.contentResolver, KEY)
            rowClass.getMethod("h", String::class.java).invoke(row, BackTapHook.modes[action] ?: "关闭")
        }
        page.method("onCreatePreferences", Bundle::class.java, String::class.java)?.let { create ->
            api.hook(create).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val fragment = chain.getThisObject() ?: return@runCatching
                    val ctx = page.getMethod("getContext").invoke(fragment) as? Context ?: return@runCatching
                    if (item.invoke(fragment, PORTAL) != null) return@runCatching
                    val group = item.invoke(fragment, "function_shortcut") ?: return@runCatching
                    val voice = item.invoke(fragment, ASSISTANT) ?: return@runCatching
                    val row = rowCtor.newInstance(ctx, null)
                    val order = getOrder.invoke(voice) as Int
                    val children = (group.fieldDeep("c")?.get(group) as? List<*>)?.toList().orEmpty()
                    children.filterNotNull().filter { it !== voice }.forEach {
                        val old = getOrder.invoke(it) as Int
                        if (old in order until Int.MAX_VALUE) setOrder.invoke(it, old + 1)
                    }
                    preference.getMethod("setTitle", CharSequence::class.java).invoke(row, PORTAL_TITLE)
                    preference.getMethod("setKey", String::class.java).invoke(row, PORTAL)
                    preference.getMethod("setIntent", Intent::class.java).invoke(row,
                        Intent().setClassName(ctx, "com.miui.miinput.gesture.GestureShortcutSettingsSelectActivity")
                            .putExtra("title_key", PORTAL))
                    setOrder.invoke(row, order + 1)
                    add.invoke(group, row)
                    refresh(fragment)
                }.onFailure { L.w("PowerLayout", "settings row unavailable: ${it.cause ?: it}") }
                result
            }
        }
        page.method("onResume")?.let { resume ->
            api.hook(resume).intercept { chain ->
                val result = chain.proceed()
                runCatching { chain.getThisObject()?.let(::refresh) }
                result
            }
        }
        cl.cls("q1.l")?.method("c", Context::class.java, String::class.java)?.let { label ->
            api.hook(label).intercept { chain ->
                BackTapHook.modes[chain.getArg(1) as? String]?.let { "传送门·$it" } ?: chain.proceed()
            }
        }
        installDetail(api, cl, preference, buildingPortal)
    }

    private fun installDetail(api: XposedInterface, cl: ClassLoader, preference: Class<*>, building: ThreadLocal<Boolean>) {
        val detail = cl.cls("f2.j") ?: return
        val create = detail.method("onCreate", Bundle::class.java) ?: return
        val function = detail.field("f") ?: return
        val title = detail.field("g") ?: return
        val find = detail.getMethod("findPreference", CharSequence::class.java)
        val changeMode = detail.getMethod("onPreferenceChange", preference, Any::class.java)
        val notifyChanged = preference.getMethod("notifyChanged")
        fun bindMode(root: View, row: Any) {
            val ctx = root.context
            fun layout(name: String) = ctx.resources.getIdentifier(name, "layout", ctx.packageName)
            val toggle = root.findViewById<View>(android.R.id.checkbox) ?: return
            val parent = toggle.parent as ViewGroup
            val spinnerId = ctx.resources.getIdentifier("spinner", "id", ctx.packageName)
            val spinner = parent.findViewById<Spinner>(spinnerId) ?: run {
                val widget = LayoutInflater.from(ctx).inflate(layout("miuix_preference_widget_spinner"), parent, false) as Spinner
                widget.adapter = ArrayAdapter(ctx, layout("miuix_appcompat_simple_spinner_layout"),
                    android.R.id.text1, options.values.toList()).apply {
                    setDropDownViewResource(layout("miuix_appcompat_simple_spinner_dropdown_item"))
                }
                parent.addView(widget, parent.indexOfChild(toggle), toggle.layoutParams)
                widget
            }
            toggle.visibility = View.GONE
            bindShortcutDropdown(root, spinner)
            fun index(action: String?) = options.keys.indexOf(action?.takeIf { it in BackTapHook.modes } ?: "none")
            spinner.onItemSelectedListener = null
            spinner.setSelection(index(Settings.System.getString(ctx.contentResolver, KEY)))
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>) = Unit
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                    val action = Settings.System.getString(ctx.contentResolver, KEY)
                    val selected = index(action)
                    if (position == selected) return
                    val value = options.keys.elementAt(position)
                    if (action.isNullOrEmpty() || action == "none" || action in BackTapHook.modes) {
                        if (!Settings.System.putString(ctx.contentResolver, KEY, value)) spinner.setSelection(selected)
                    } else {
                        // Keep the original row for the OEM conflict dialog, including cancellation.
                        spinner.setSelection(selected)
                        val fragment = row.callNoArgs("getOnPreferenceChangeListener") ?: return
                        function.set(fragment, value)
                        changeMode.invoke(fragment, row, true)
                    }
                }
            }
        }
        // Reuse the OEM selection page, including MediaCheckboxPreference and its miuix conflict dialog.
        api.hook(create).intercept { chain ->
            val fragment = chain.getThisObject() ?: return@intercept chain.proceed()
            val args = detail.getMethod("getArguments").invoke(fragment) as? Bundle
            if (args?.getString("show_fragment_title_key") != PORTAL) return@intercept chain.proceed()
            args.putString("show_fragment_title_key", ASSISTANT)
            building.set(true)
            val result = try { chain.proceed() } finally {
                building.remove()
                args.putString("show_fragment_title_key", PORTAL)
            }
            function.set(fragment, PORTAL)
            title.set(fragment, PORTAL_TITLE)
            (detail.getMethod("getActivity").invoke(fragment) as? Activity)?.title = PORTAL_TITLE
            find.invoke(fragment, KEY)?.let { row ->
                preference.getMethod("setSelectable", BOOL).invoke(row, false)
                (preference.getMethod("getExtras").invoke(row) as Bundle).putBoolean(PORTAL_ROW, true)
                preference.getMethod("setTitle", CharSequence::class.java).invoke(row, "长按电源键0.5秒")
            }
            result
        }
        // The OEM observer has assistant-specific branches; this page follows the shared function value.
        cl.cls("P1.c")?.method("onChange", BOOL)?.let { change ->
            api.hook(change).intercept { chain ->
                val observer = chain.getThisObject()
                val fragment = observer?.fieldDeep("b")?.get(observer)
                if (fragment != null && detail.isInstance(fragment) &&
                    (building.get() == true || (function.get(fragment) as? String) in BackTapHook.modes)) {
                    find.invoke(fragment, KEY)?.let { notifyChanged.invoke(it) }
                    null
                } else chain.proceed()
            }
        }
        val media = cl.cls("com.miui.widget.MediaCheckboxPreference") ?: return
        media.methodAny("onBindViewHolder")?.let { bind ->
            api.hook(bind).intercept { chain ->
                val result = chain.proceed()
                val row = chain.getThisObject() ?: return@intercept result
                if (!(preference.getMethod("getExtras").invoke(row) as Bundle).getBoolean(PORTAL_ROW)) return@intercept result
                runCatching {
                    val ctx = preference.getMethod("getContext").invoke(row) as Context
                    val holder = chain.getArg(0) ?: return@runCatching
                    val root = holder.fieldDeep("itemView")?.get(holder) as? View ?: return@runCatching
                    bindMode(root, row)
                    val id = ctx.resources.getIdentifier("lottie_video", "id", ctx.packageName)
                    val animation = root.findViewById<View>(id) ?: return@runCatching
                    val portal = ctx.createPackageContext(Config.HOST, 0)
                    val dark = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                    val asset = "one_finger_phone_${if (dark) "dark" else "light"}.json"
                    val json = portal.assets.open(asset).bufferedReader().use { it.readText() }
                    animation.javaClass.getMethod("setAnimationFromJson", String::class.java, String::class.java)
                        .invoke(animation, json, "taplus:$asset")
                    animation.javaClass.getMethod("setRepeatCount", INT).invoke(animation, -1)
                    animation.visibility = View.VISIBLE
                    animation.javaClass.getMethod("playAnimation").invoke(animation)
                }.onFailure { L.w("PowerLayout", "power row unavailable: ${it.cause ?: it}") }
                result
            }
        }
    }

    private var systemInstalled = false

    @Synchronized
    fun installSystem(api: XposedInterface, cl: ClassLoader) {
        if (systemInstalled) return
        val rule = cl.cls("com.android.server.input.shortcut.singlekeyrule.PowerKeyRule") ?: return
        val getFunction = generateSequence<Class<*>>(rule) { it.superclass }
            .firstNotNullOfOrNull { it.method("getFunction", String::class.java) } ?: return
        val context = rule.field("mContext") ?: return
        val trigger = rule.method("triggerLongPress") ?: return
        val timeout = rule.method("getMiuiLongPressTimeoutMs") ?: return
        fun selected(self: Any?) = (getFunction.invoke(self, KEY) as? String)?.takeIf { it in BackTapHook.modes }
        api.hook(timeout).intercept { chain -> if (selected(chain.getThisObject()) != null) 500L else chain.proceed() }
        api.hook(trigger).intercept { chain ->
            val self = chain.getThisObject()
            val action = selected(self) ?: return@intercept chain.proceed()
            val ctx = context.get(self) as? Context ?: return@intercept false
            BackTapHook.dispatchLayout(cl, ctx, manual = action == BackTapHook.MANUAL,
                bypassGestureBlacklist = true)
            true
        }
        systemInstalled = true
    }
}
