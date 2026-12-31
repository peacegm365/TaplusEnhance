package com.taplus.enhance.config

import com.taplus.enhance.browser.BrowserRouting
import android.content.Context
import com.taplus.enhance.reflect.BOOL
import android.provider.Settings
import com.taplus.enhance.hooks.ScreenHoldHook

/** Settings are written by the portal's own settings Activity. */
internal object PortalSettings {
    const val ENABLE = ScreenHoldHook.K_ENABLED
    const val MODE = "support_long_press_mode"
    const val BROWSER = "browser_choice"
    const val CLIP = "taplus_clipboard_mode"
    val addon = listOf(Config.APP_HOLD, Config.LAYOUT, Config.FORMAT_CONVERSION, Config.STICKER_FRAME_CAPTURE)
    private val toggles = (Config.SWITCHES + addon + Config.EDIT_CLIPBOARD).map { it.key }.toSet()
    private val sections = setOf("copy_password_enabled", "copy_address_enabled", "copy_tracking_number_enabled", "copy_link_enabled", "copy_website_enabled")
    private val apps = Regex("copy_app_check_[A-Za-z0-9._]{1,200}")

    private const val UTILS = "com.miui.contentextension.utils."

    fun enabled(ctx: Context, key: String): Boolean {
        if (Settings.System.getInt(ctx.contentResolver, key, 0) != 1) return false
        val getter = if (key == ENABLE) "isTaplusEnable" else "isClipboardSettingOpen"
        return runCatching {
            ctx.classLoader.loadClass(UTILS + "TaplusSettingUtils").getMethod(getter, Context::class.java)
                .invoke(null, ctx) == true
        }.getOrDefault(true)
    }

    fun write(ctx: Context, key: String, value: String): Boolean {
        val cr = ctx.contentResolver
        fun mode(n: Int) = Settings.System.putInt(cr, MODE, n) && Settings.Global.putInt(cr, MODE, n)
        val flag = value.toBooleanStrictOrNull()
        val n = value.toIntOrNull()
        return when (key) {
            BROWSER -> value in BrowserRouting.browserChoices(ctx) && BrowserRouting.saveBrowserChoice(ctx, value)
            ENABLE, CLIP -> {
                if (flag == null) return false
                val loader = ctx.classLoader
                // The service checks its own preferences in addition to the system switches.
                val settings = loader.loadClass(UTILS + "TaplusSettingUtils")
                if (key == ENABLE) {
                    settings.getMethod("setTaplusEnableStatus", Context::class.java, BOOL).invoke(null, ctx, flag)
                } else {
                    settings.getMethod("setClipboardSettings", Context::class.java, BOOL).invoke(null, ctx, flag)
                    loader.loadClass(UTILS + "ContentCatcherUtil")
                        .getMethod("setCatcherClipboardEnable", Context::class.java, BOOL).invoke(null, ctx, flag)
                }
                Settings.System.getInt(cr, key, 0) == if (flag) 1 else 0
            }
            MODE -> {
                if (n == null || n !in 0..(Config.HOLDS or Config.TAPS)) return false
                val hold = n and Config.HOLDS
                if (hold == Config.HOLDS) return false
                val tap = when (n and Config.TAPS) {
                    0 -> 0
                    Config.DOUBLE_TAP -> 3
                    Config.TRIPLE_TAP -> 4
                    else -> return false
                }
                (hold != Config.SINGLE_HOLD || Config.set(ctx, Config.LONG_PRESS_DRAG, false)) &&
                    mode(hold) && Settings.Global.putInt(cr, Config.TAP_MODE, tap)
            }
            Config.LONG_PRESS_DRAG -> flag != null && (!flag || Settings.System.getInt(cr, MODE, 1) != 1 || mode(2)) && Config.set(ctx, key, flag)
            Config.CAPTURE_MOUSE_BUTTON, Config.DRAG_MOUSE_BUTTON ->
                n != null && n in Config.MOUSE_BUTTONS && Config.putGlobalString(ctx, key, value)
            Config.NATIVE_HOLD_DELAY, Config.DRAG_HOLD_DELAY -> n != null && n in Config.NATIVE_HOLD_CHOICES &&
                Config.putGlobalString(ctx, key, value) && (key != Config.NATIVE_HOLD_DELAY || Settings.System.putInt(cr, "support_long_press_time_out", n))
            Config.FORCE_HOLD_EXTRA -> n != null && n in Config.FORCE_HOLD_EXTRA_CHOICES && Config.putGlobalString(ctx, key, value)
            Config.DOUBLE_PRESS_INTERVAL, Config.TAP_INTERVAL -> n != null && n in Config.DOUBLE_PRESS_CHOICES && Config.putGlobalString(ctx, key, value)
            in toggles -> flag != null && Config.set(ctx, key, flag)
            else -> flag != null && (key in sections || apps.matches(key)) && Settings.Secure.putInt(cr, key, if (flag) 1 else 0)
        }
    }
}
