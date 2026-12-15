package com.taplus.enhance.hooks

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

internal object PowerLayoutHook {
    private fun portalTitle() = if (Config.addonAvailable()) "唤醒传送门布局捕获" else "唤醒传送门框选"
    private const val ASSISTANT = "launch_voice_assistant"
    private const val KEY = BackTapHook.POWER_KEY
    private const val PORTAL = BackTapHook.FUNCTION
    private const val PORTAL_ROW = "taplus_power_layout"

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
            page.method("o")?.invoke(fragment)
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
                    preference.getMethod("setTitle", CharSequence::class.java).invoke(row, portalTitle())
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
            api.hook(label).intercept { chain -> if (chain.getArg(1) == PORTAL) portalTitle() else chain.proceed() }
        }
        installDetail(api, cl, preference, buildingPortal)
    }

    private fun installDetail(api: XposedInterface, cl: ClassLoader, preference: Class<*>, building: ThreadLocal<Boolean>) {
        val detail = cl.cls("f2.j") ?: return
        val create = detail.method("onCreate", Bundle::class.java) ?: return
        val function = detail.field("f") ?: return
        val title = detail.field("g") ?: return
        val find = detail.getMethod("findPreference", CharSequence::class.java)
        val checked = cl.cls("androidx.preference.TwoStatePreference")?.getMethod("setChecked", BOOL) ?: return
        fun update(fragment: Any) {
            val row = find.invoke(fragment, KEY) ?: return
            val ctx = detail.getMethod("getContext").invoke(fragment) as Context
            checked.invoke(row, Settings.System.getString(ctx.contentResolver, KEY) == PORTAL)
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
            title.set(fragment, portalTitle())
            (detail.getMethod("getActivity").invoke(fragment) as? Activity)?.title = portalTitle()
            find.invoke(fragment, KEY)?.let { row ->
                (preference.getMethod("getExtras").invoke(row) as Bundle).putBoolean(PORTAL_ROW, true)
                preference.getMethod("setTitle", CharSequence::class.java).invoke(row, "长按电源键0.5秒")
            }
            update(fragment)
            result
        }
        // The OEM observer has assistant-specific branches; this page follows the shared function value.
        cl.cls("P1.c")?.method("onChange", BOOL)?.let { change ->
            api.hook(change).intercept { chain ->
                val observer = chain.getThisObject()
                val fragment = observer?.fieldDeep("b")?.get(observer)
                if (fragment != null && detail.isInstance(fragment) &&
                    (building.get() == true || function.get(fragment) == PORTAL)) {
                    update(fragment)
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
                }.onFailure { L.w("PowerLayout", "guide animation unavailable: ${it.cause ?: it}") }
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
        fun selected(self: Any?) = self != null && getFunction.invoke(self, KEY) == PORTAL
        api.hook(timeout).intercept { chain -> if (selected(chain.getThisObject())) 500L else chain.proceed() }
        api.hook(trigger).intercept { chain ->
            val self = chain.getThisObject()
            if (!selected(self)) return@intercept chain.proceed()
            val ctx = context.get(self) as? Context ?: return@intercept false
            BackTapHook.dispatchLayout(cl, ctx)
            true
        }
        systemInstalled = true
    }
}
