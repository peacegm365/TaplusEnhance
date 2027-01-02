package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Spinner
import android.widget.TextView
import com.taplus.enhance.compose.bindShortcutDropdown
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

internal object BackTapHook {
    const val SETTINGS_PACKAGE = "com.miui.securitycore"
    const val ACTION = "com.taplus.enhance.BACK_TAP"
    const val PICK = "taplus_enh_back_tap"
    const val BALL_ALIAS = "taplus_enh_ball_alias"
    const val FUNCTION = "launch_taplus_enhance"
    const val MANUAL = "launch_taplus_manual"
    const val OPEN_SELECTION = "${Config.MODULE}.OPEN_SELECTION"
    const val BYPASS_GESTURE_BLACKLIST = "taplus_enh_bypass_gesture_blacklist"
    const val MANUAL_PICK = "taplus_enh_manual_pick"
    val modes = mapOf(FUNCTION to "布局捕获", MANUAL to "手动框选")
    const val POWER_KEY = "long_press_power_key"
    private const val DOUBLE_POWER_KEY = "double_click_power_key"
    private val powerKeys = setOf(POWER_KEY, DOUBLE_POWER_KEY)
    private val keys = setOf("back_double_tap", "back_triple_tap")
    private val homeGestureKeys = setOf("SideSlideHold", "NavLongPress", "NavDoubleClick")
    private val homeFunctions = setOf("TaplusPortal", "TaplusManual", "TaplusIntentBall")
    private var systemInstalled = false
    private var doublePowerInstalled = false
    private var persistenceInstalled = false
    private val shortcutTables = mapOf(Settings.Secure::class.java to keys, Settings.System::class.java to powerKeys)

    // HyperOS revalidates saved shortcut functions on boot before loading gesture rules.
    private fun installPersistence(api: XposedInterface, cl: ClassLoader) {
        if (persistenceInstalled) return
        val feasible = cl.cls("com.android.server.policy.MiuiShortcutObserver")
            ?.method("isFeasibleFunction", String::class.java, String::class.java, Context::class.java) ?: return
        api.hook(feasible).intercept { chain ->
            val key = chain.getArg(0) as? String
            val function = chain.getArg(1) as? String
            if (key != null && ((key in keys || key in powerKeys) && function in modes ||
                    function != null && key in homeGestureKeys && function in homeFunctions)) true
            else chain.proceed()
        }
        persistenceInstalled = true
    }

    private fun saveSettingChoices(api: XposedInterface) {
        val uri = android.net.Uri.parse("content://io.github.peacegm365.TaplusEnhance.home-gestures")
        for ((type, targetKeys) in shortcutTables) {
            type.declaredMethods.filter { method ->
                java.lang.reflect.Modifier.isStatic(method.modifiers) && method.name.startsWith("putString") &&
                    method.parameterTypes.any { it == android.content.ContentResolver::class.java } &&
                    method.parameterTypes.count { it == String::class.java } >= 2
            }.forEach { method ->
                api.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val args = (0 until method.parameterCount).map(chain::getArg)
                    val key = args.filterIsInstance<String>().getOrNull(0)
                    if (result == true && key in targetKeys) runCatching {
                        val resolver = args.filterIsInstance<android.content.ContentResolver>().firstOrNull() ?: return@runCatching
                        val value = args.filterIsInstance<String>().getOrNull(1)
                        resolver.call(uri, "set", "$key=${value.orEmpty()}", null)
                    }.onFailure { L.w("BackTap", "shortcut persistence failed for $key: $it") }
                    result
                }
            }
        }
    }

    private fun installDoublePowerChoice(api: XposedInterface, cl: ClassLoader) {
        val page = cl.cls("j2.b") ?: return
        val preference = cl.cls("androidx.preference.Preference") ?: return
        val create = page.method("onCreate", Bundle::class.java) ?: return
        val resume = page.method("onResume") ?: return
        val select = page.method("q", preference, Any::class.java, BOOL) ?: return
        val write = page.method("r", String::class.java, String::class.java, String::class.java) ?: return
        val find = page.getMethod("findPreference", CharSequence::class.java)
        val functions = cl.cls("f2.t")?.method("j", INT) ?: return
        api.hook(functions).intercept { chain ->
            val result = chain.proceed()
            if (chain.getArg(0) != 1 || result !is HashMap<*, *>) return@intercept result
            HashMap<Any?, Any?>(result).apply { modes.keys.forEach { put(it, arrayListOf(DOUBLE_POWER_KEY)) } }
        }
        cl.cls("miuix.preference.DropDownPreference")?.methodAny("onBindViewHolder")?.let { bind ->
            api.hook(bind).intercept { chain ->
                val result = chain.proceed()
                val key = chain.getThisObject().callNoArgs("getKey") as? String ?: return@intercept result
                if (key != "taplus_$DOUBLE_POWER_KEY" && key !in keys) return@intercept result
                val holder = chain.getArg(0)
                val root = holder.fieldDeep("itemView")?.get(holder) as? View ?: return@intercept result
                val ctx = root.context
                val spinnerId = ctx.resources.getIdentifier("spinner", "id", ctx.packageName)
                root.findViewById<Spinner>(spinnerId)?.let { bindShortcutDropdown(root, it) }
                if (key in keys || Settings.System.getString(ctx.contentResolver, DOUBLE_POWER_KEY) !in modes) return@intercept result
                val title = root.findViewById<TextView>(android.R.id.title) ?: return@intercept result
                val attr = ctx.resources.getIdentifier("preferencePrimaryCheckableTextColor", "attr", ctx.packageName)
                val attrs = ctx.obtainStyledAttributes(intArrayOf(attr))
                val colors = try { attrs.getColorStateList(0) } finally { attrs.recycle() } ?: return@intercept result
                val checked = intArrayOf(android.R.attr.state_enabled, android.R.attr.state_checked)
                val color = colors.getColorForState(checked, colors.defaultColor)
                title.text = SpannableString(title.text).apply {
                    setSpan(ForegroundColorSpan(color), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                result
            }
        }
        // Add after p(): the stock traversal binds every dropdown to payment display settings.
        api.hook(create).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val fragment = chain.getThisObject() ?: return@runCatching
                val none = find.invoke(fragment, "none") ?: return@runCatching
                PowerLayoutHook.addDropdown(cl, none, DOUBLE_POWER_KEY) { row, value ->
                    if (value == "none") select.invoke(fragment, none, true, false)
                    else {
                        // Self-update clears the stock radios without writing the dropdown's UI key.
                        select.invoke(fragment, row, true, true)
                        write.invoke(fragment, value, null, null)
                    }
                    true
                }
            }.onFailure { L.w("BackTap", "double power choice unavailable: ${it.cause ?: it}") }
            result
        }
        api.hook(select).intercept { chain ->
            val result = chain.proceed()
            if (result == true && chain.getArg(2) == false) {
                find.invoke(chain.getThisObject(), "taplus_$DOUBLE_POWER_KEY")?.let { PowerLayoutHook.showMode(it, null) }
            }
            result
        }
        api.hook(resume).intercept { chain ->
            val result = chain.proceed()
            val fragment = chain.getThisObject()
            val row = find.invoke(fragment, "taplus_$DOUBLE_POWER_KEY") ?: return@intercept result
            val ctx = preference.getMethod("getContext").invoke(row) as Context
            val current = Settings.System.getString(ctx.contentResolver, DOUBLE_POWER_KEY)
            if (current in modes) select.invoke(fragment, row, true, true)
            PowerLayoutHook.showMode(row, current)
            result
        }
    }

    fun installSettings(api: XposedInterface, cl: ClassLoader) {
        saveSettingChoices(api)
        installDoublePowerChoice(api, cl)
        // SecurityCore 4.4.4.4: both dropdowns use f2.t.e to obtain labels and valid keys.
        val options = cl.cls("f2.t")?.method("e", Array<String>::class.java, INT) ?: return
        api.hook(options).intercept { chain ->
            val result = chain.proceed()
            val key = (chain.getArg(0) as? Array<*>)?.singleOrNull() as? String
            if (key !in keys || chain.getArg(1) != 2 || result !is Map<*, *>) return@intercept result
            LinkedHashMap<Any?, Any?>().apply {
                result.forEach { (id, title) -> if (id != "none") put(id, title) }
                modes.forEach { (id, title) -> put(id, "传送门·$title") }
                put("none", "关闭")
            }
        }
        L.i("BackTap", "settings option installed")
    }

    private fun restoreModuleChoices(ctx: Context) = runCatching {
        val uri = android.net.Uri.parse("content://io.github.peacegm365.TaplusEnhance.home-gestures")
        val choices = ctx.contentResolver.call(uri, "load", null, null) ?: return@runCatching
        val wms = ScreenHoldHook.currentWindowManager()
        val user = wms?.let { wms.javaClass.field("mCurrentUserId")?.getInt(wms) } ?: 0
        val resolver = ctx.contentResolver
        for ((type, targetKeys) in shortcutTables) {
            for (key in targetKeys) {
                val action = choices.getString(key)?.takeIf { it in modes } ?: continue
                type.getMethod(
                    "putStringForUser", android.content.ContentResolver::class.java,
                    String::class.java, String::class.java, INT,
                ).invoke(null, resolver, key, action, user)
            }
        }
        L.i("BackTap", "module shortcut choices restored for user $user")
    }.onFailure { L.w("BackTap", "module shortcut restore failed: $it") }

    private fun installDoublePower(api: XposedInterface, cl: ClassLoader) {
        if (doublePowerInstalled) return
        val rule = cl.cls("com.android.server.policy.MiuiSingleKeyRule") ?: return
        val post = rule.method("postTriggerFunction", String::class.java, String::class.java, Bundle::class.java, BOOL) ?: return
        val context = rule.field("mContext") ?: return
        api.hook(post).intercept { chain ->
            val action = chain.getArg(1) as? String
            if (chain.getArg(0) != DOUBLE_POWER_KEY || action !in modes) return@intercept chain.proceed()
            dispatchLayout(cl, context.get(chain.getThisObject()) as Context, manual = action == MANUAL,
                bypassGestureBlacklist = true)
        }
        doublePowerInstalled = true
    }

    @Synchronized
    fun installSystem(api: XposedInterface, cl: ClassLoader) {
        installPersistence(api, cl)
        installDoublePower(api, cl)
        ScreenHoldHook.currentWindowManager()?.let(ScreenHoldHook::contextOf)?.let(::restoreModuleChoices)
        if (systemInstalled) return
        val handler = cl.cls("com.miui.server.input.MiuiBackTapGestureService\$H") ?: return
        val dispatch = handler.method("handleMessage", Message::class.java) ?: return
        val owner = handler.field("this\$0") ?: return
        val context = owner.type.field("mContext") ?: return
        api.hook(dispatch).intercept { chain ->
            val message = chain.getArg(0) as? Message
            if (message?.what != 1 || (message.obj as? String) !in modes || message.data.getString("shortcut") !in keys) {
                return@intercept chain.proceed()
            }
            val ctx = context.get(owner.get(chain.getThisObject())) as? Context
            if (ctx != null) dispatchLayout(cl, ctx, manual = message.obj == MANUAL)
            null
        }
        systemInstalled = true
        L.i("BackTap", "system gesture installed")
    }

    // WindowManager resolves an activity-alias, but AES uses the component that launched it.
    private fun ballAlias(target: ComponentName, info: ActivityInfo?): ComponentName? {
        if (info == null || info.packageName != target.packageName || info.targetActivity != target.className) return null
        return ComponentName(info.packageName, info.name)
    }

    internal fun dispatchLayout(
        cl: ClassLoader, ctx: Context, manual: Boolean, ball: Boolean = false, session: String? = null,
        direct: Boolean = false, bypassGestureBlacklist: Boolean = false,
    ): Boolean = runCatching {
        val wm = ScreenHoldHook.currentWindowManager() ?: return false
        val wms = cl.cls("com.android.server.wm.WindowManagerService") ?: return false
        val lock = wms.field("mGlobalLock")?.get(wm) ?: return false
        val intent = Intent(ACTION).setClassName(Config.HOST, ScreenHoldHook.SERVICE)
        val (target, userId) = synchronized(lock) {
            val display = wms.method("getDefaultDisplayContentLocked")?.invoke(wm) ?: return false
            val focused = display.fieldDeep("mCurrentFocus")?.get(display) ?: return false
            if (focused.javaClass.method("isSecureLocked")?.invoke(focused) != false) return false
            val activity = focused.fieldDeep("mActivityRecord")?.get(focused) ?: return false
            val target = activity.fieldDeep("mActivityComponent")?.get(activity) as? ComponentName ?: return false
            if (direct) {
                if (target.packageName == Config.MODULE) return false
                intent.putExtra(OPEN_SELECTION, true)
            }
            if (direct || bypassGestureBlacklist) intent.putExtra(BYPASS_GESTURE_BLACKLIST, true)
            val info = activity.fieldDeep("info")?.get(activity) as? ActivityInfo
            ballAlias(target, info)?.let { intent.putExtra(BALL_ALIAS, it) }
            target to (wms.field("mCurrentUserId")?.getInt(wm) ?: return false)
        }
        intent.putExtra("target", target).putExtra("at", SystemClock.uptimeMillis())
            .putExtra(MANUAL_PICK, manual).putExtra(HomeGestureHook.BALL, ball).putExtra(HomeGestureHook.SESSION, session)
        val user = UserHandle::class.java.getMethod("of", INT).invoke(null, userId)
        Context::class.java.getMethod("startServiceAsUser", Intent::class.java, UserHandle::class.java)
            .invoke(ctx, intent, user) != null
    }.onFailure { L.w("BackTap", "dispatch failed: ${it.cause ?: it}") }.getOrDefault(false)
}