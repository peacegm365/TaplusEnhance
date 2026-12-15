package com.taplus.enhance.hooks

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Message
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

internal object BackTapHook {
    const val SETTINGS_PACKAGE = "com.miui.securitycore"
    const val ACTION = "com.taplus.enhance.BACK_TAP"
    const val PICK = "taplus_enh_back_tap"
    const val BALL_ALIAS = "taplus_enh_ball_alias"
    const val FUNCTION = "launch_taplus_enhance"
    const val POWER_KEY = "long_press_power_key"
    private val keys = setOf("back_double_tap", "back_triple_tap")
    private val homeGestureKeys = setOf("SideSlideHold", "NavLongPress", "NavDoubleClick")
    private val homeFunctions = setOf("TaplusPortal", "TaplusIntentBall")
    private var systemInstalled = false
    private var persistenceInstalled = false

    // HyperOS revalidates saved shortcut functions on boot before loading gesture rules.
    private fun installPersistence(api: XposedInterface, cl: ClassLoader) {
        if (persistenceInstalled) return
        val feasible = cl.cls("com.android.server.policy.MiuiShortcutObserver")
            ?.method("isFeasibleFunction", String::class.java, String::class.java, Context::class.java) ?: return
        api.hook(feasible).intercept { chain ->
            val key = chain.getArg(0) as? String
            val function = chain.getArg(1) as? String
            if (key != null && ((key in keys || key == POWER_KEY) && function == FUNCTION ||
                    function != null && key in homeGestureKeys && function in homeFunctions)) true
            else chain.proceed()
        }
        persistenceInstalled = true
    }

    private fun saveSettingChoices(api: XposedInterface, cl: ClassLoader) {
        val secureKeys = keys
        val targetKeys = secureKeys + POWER_KEY
        val uri = android.net.Uri.parse("content://io.github.peacegm365.TaplusEnhance.home-gestures")
        for (table in listOf("android.provider.Settings\$Secure", "android.provider.Settings\$System")) {
            val type = cl.cls(table) ?: continue
            type.declaredMethods.filter { method ->
                java.lang.reflect.Modifier.isStatic(method.modifiers) && method.name.startsWith("putString") &&
                    method.parameterTypes.any { it == android.content.ContentResolver::class.java } &&
                    method.parameterTypes.count { it == String::class.java } >= 2
            }.forEach { method ->
                api.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val args = (0 until method.parameterCount).map(chain::getArg)
                    val key = args.filterIsInstance<String>().getOrNull(0)
                    if (result == true && key in targetKeys &&
                        ((table.endsWith("\$System") && key == POWER_KEY) ||
                            (table.endsWith("\$Secure") && key != POWER_KEY))) runCatching {
                        val resolver = args.filterIsInstance<android.content.ContentResolver>().firstOrNull() ?: return@runCatching
                        val value = args.filterIsInstance<String>().getOrNull(1)
                        resolver.call(uri, "set", "$key=${value.orEmpty()}", null)
                    }.onFailure { L.w("BackTap", "shortcut persistence failed for $key: $it") }
                    result
                }
            }
        }
    }

    fun installSettings(api: XposedInterface, cl: ClassLoader) {
        saveSettingChoices(api, cl)
        // SecurityCore 4.4.4.4: both dropdowns use f2.t.e to obtain labels and valid keys.
        val options = cl.cls("f2.t")?.method("e", Array<String>::class.java, INT) ?: return
        api.hook(options).intercept { chain ->
            val result = chain.proceed()
            val key = (chain.getArg(0) as? Array<*>)?.singleOrNull() as? String
            if (key !in keys || chain.getArg(1) != 2 || result !is Map<*, *>) return@intercept result
            LinkedHashMap<Any?, Any?>().apply {
                var added = false
                result.forEach { (id, title) ->
                    if (id == "none") { put(FUNCTION, "传送门"); added = true }
                    put(id, title)
                }
                if (!added) put(FUNCTION, "传送门")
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
        listOf("back_double_tap", "back_triple_tap").forEach { key ->
            if (choices.getString(key) == FUNCTION) {
                Settings.Secure::class.java.getMethod(
                    "putStringForUser", android.content.ContentResolver::class.java,
                    String::class.java, String::class.java, INT,
                ).invoke(null, resolver, key, FUNCTION, user)
            }
        }
        if (choices.getString(POWER_KEY) == FUNCTION) {
            Settings.System::class.java.getMethod(
                "putStringForUser", android.content.ContentResolver::class.java,
                String::class.java, String::class.java, INT,
            ).invoke(null, resolver, POWER_KEY, FUNCTION, user)
        }
        L.i("BackTap", "module shortcut choices restored for user $user")
    }.onFailure { L.w("BackTap", "module shortcut restore failed: $it") }

    @Synchronized
    fun installSystem(api: XposedInterface, cl: ClassLoader) {
        installPersistence(api, cl)
        ScreenHoldHook.currentWindowManager()?.let(ScreenHoldHook::contextOf)?.let(::restoreModuleChoices)
        if (systemInstalled) return
        val handler = cl.cls("com.miui.server.input.MiuiBackTapGestureService\$H") ?: return
        val dispatch = handler.method("handleMessage", Message::class.java) ?: return
        val owner = handler.field("this\$0") ?: return
        val context = owner.type.field("mContext") ?: return
        api.hook(dispatch).intercept { chain ->
            val message = chain.getArg(0) as? Message
            if (message?.what != 1 || message.obj != FUNCTION || message.data.getString("shortcut") !in keys) {
                return@intercept chain.proceed()
            }
            val ctx = context.get(owner.get(chain.getThisObject())) as? Context
            if (ctx != null) dispatchLayout(cl, ctx)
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

    internal fun dispatchLayout(cl: ClassLoader, ctx: Context, ball: Boolean = false, session: String? = null): Boolean = runCatching {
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
            if (ball) {
                val info = activity.fieldDeep("info")?.get(activity) as? ActivityInfo
                ballAlias(target, info)?.let { intent.putExtra(BALL_ALIAS, it) }
            }
            target to (wms.field("mCurrentUserId")?.getInt(wm) ?: return false)
        }
        intent.putExtra("target", target).putExtra("at", SystemClock.uptimeMillis())
            .putExtra(HomeGestureHook.BALL, ball).putExtra(HomeGestureHook.SESSION, session)
        val user = UserHandle::class.java.getMethod("of", INT).invoke(null, userId)
        Context::class.java.getMethod("startServiceAsUser", Intent::class.java, UserHandle::class.java)
            .invoke(ctx, intent, user) != null
    }.onFailure { L.w("BackTap", "dispatch failed: ${it.cause ?: it}") }.getOrDefault(false)
}