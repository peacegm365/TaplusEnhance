package com.taplus.enhance.hooks

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.graphics.PointF
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/** Send the system hold through the host's existing empty-text pick path. */
internal object ScreenHoldReceiver {
    const val FORCE_LOCAL = "taplus_enh_force_local"

    fun install(api: XposedInterface, cl: ClassLoader) {
        val service = cl.cls(ScreenHoldHook.SERVICE) ?: return
        val start = service.method("onStartCommand", Intent::class.java, INT, INT) ?: return
        val callback = cl.cls("${ScreenHoldHook.SERVICE}\$1")?.methodAny("onContentReceived") ?: return
        val token = cl.cls("miui.contentcatcher.sdk.Token") ?: return
        val result = callback.parameterTypes.single()
        val tokenCtor = token.getConstructor(String::class.java, String::class.java, INT)
        val setToken = result.getMethod("setInjectorToken", token)
        val addContent = result.getMethod("addContent", String::class.java, String::class.java, Any::class.java)
        val addProperty = result.getMethod("addProperty", String::class.java, Any::class.java)
        val current = service.field("mCatcherResult") ?: return
        val finished = service.field("sIsTaskFinished") ?: return
        val pickText = service.method("onPickText", result) ?: return
        val parseToken = service.method("parseInjectorToken", result) ?: return
        val textMode = service.field("sIsTextMode") ?: return
        val otherMode = service.field("sIsOtherMode") ?: return
        val testing = service.field("mIsTesting") ?: return
        val keyboard = service.field("sKeyboardIsShowing") ?: return
        fun contextMethod(owner: String, name: String) =
            cl.cls("com.miui.contentextension.$owner")?.method(name, Context::class.java)
        val enabled = contextMethod("utils.TaplusSettingUtils", "isTaplusEnable") ?: return
        val privacy = contextMethod("utils.CtaAndPrivacyUpdateUtil", "shouldShowPrivacyPage") ?: return
        val clipboard = contextMethod("clipboard.utils.ClipboardUtils", "isShowPrivacyDialog") ?: return
        val pcMode = contextMethod("utils.MiuiPadUtils", "isPcMode") ?: return
        val top = contextMethod("utils.Utilities", "getTopActivity") ?: return

        api.hook(start).intercept { chain ->
            val reply = chain.proceed()
            val intent = chain.getArg(0) as? Intent
            if (intent?.action != ScreenHoldHook.ACTION) return@intercept reply
            val self = chain.getThisObject() as? Context ?: return@intercept reply
            L.d("ScreenHold", "system hold received")
            runCatching {
                fun skipped(reason: String) = L.d("ScreenHold", "system hold skipped: $reason")
                if (Config.globalString(self, Config.SCREEN_HOLD) != "true") return@runCatching skipped("feature disabled")
                if (!finished.getBoolean(null)) return@runCatching skipped("portal already active")
                if (Settings.System.getInt(self.contentResolver, ScreenHoldHook.K_ENABLED, 0) != 1) {
                    return@runCatching skipped("system long press disabled")
                }
                if (self.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false ||
                    self.getSystemService(PowerManager::class.java)?.isInteractive != true) {
                    return@runCatching skipped("screen locked or off")
                }
                val pm = self.packageManager
                val serviceInfo = pm.getServiceInfo(ComponentName(Config.HOST, ScreenHoldHook.SERVICE), 0)
                if (serviceInfo.permission != "hyperos.permission.START_TAPLUS_EXTENSION_SERVICE" ||
                    pm.getPermissionInfo(serviceInfo.permission, 0).protection != PermissionInfo.PROTECTION_SIGNATURE) {
                    return@runCatching skipped("native service permission mismatch")
                }
                val age = SystemClock.uptimeMillis() - intent.getLongExtra("at", 0L)
                if (age !in 0..1000) return@runCatching skipped("request expired ($age ms)")
                val target = intent.getParcelableExtra("target", ComponentName::class.java)
                    ?: return@runCatching skipped("missing target")
                if (top.invoke(null, self) != target) return@runCatching skipped("foreground unavailable or changed")
                if (pm.getActivityInfo(target, PackageManager.GET_META_DATA).metaData?.getBoolean("catcher_not_fetch") == true) {
                    return@runCatching skipped("activity opted out")
                }
                fun touch(xKey: String, yKey: String): PointF? {
                    val x = intent.getFloatExtra(xKey, Float.NaN)
                    val y = intent.getFloatExtra(yKey, Float.NaN)
                    return if (x.isFinite() && y.isFinite() && x >= 0 && y >= 0) PointF(x, y) else null
                }
                val first = touch("x", "y") ?: return@runCatching skipped("invalid touch point")
                val second = if (intent.hasExtra("x2") || intent.hasExtra("y2")) {
                    touch("x2", "y2") ?: return@runCatching skipped("invalid second touch point")
                } else null
                if (enabled.invoke(null, self) != true || privacy.invoke(null, self) != false ||
                    clipboard.invoke(null, self.applicationContext) != false) {
                    return@runCatching skipped("native consent or master switch")
                }
                if (testing.getBoolean(self) || pcMode.invoke(null, self) != false ||
                    (keyboard.getBoolean(null) && !Config.get(self, Config.KEYBOARD_GUARD))) {
                    return@runCatching skipped("native presentation guard")
                }
                val pick = result.getConstructor().newInstance()
                setToken.invoke(pick, tokenCtor.newInstance(target.packageName, target.className, 0))
                val bundle = Bundle().apply {
                    putString("viewContent", "")
                    putBoolean(FORCE_LOCAL, true)
                    putParcelableArray("touch_points", listOfNotNull(first, second).toTypedArray())
                }
                addContent.invoke(pick, "text_pick", "pick_mode", bundle)
                addProperty.invoke(pick, "coordinate", "${first.x}-${first.y}")
                val oldPick = current.get(null)
                val oldTextMode = textMode.getBoolean(null)
                val oldOtherMode = otherMode.getBoolean(null)
                current.set(null, pick)
                try {
                    parseToken.invoke(self, pick)
                    textMode.setBoolean(null, true)
                    otherMode.setBoolean(null, false)
                    pickText.invoke(self, pick)
                } catch (e: Exception) {
                    if (current.get(null) === pick) {
                        current.set(null, oldPick)
                        textMode.setBoolean(null, oldTextMode)
                        otherMode.setBoolean(null, oldOtherMode)
                    }
                    throw e
                }
                L.i("ScreenHold", "local pick dispatched")
            }.onFailure { L.w("ScreenHold", "local pick unavailable: ${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}") }
            reply
        }
    }
}