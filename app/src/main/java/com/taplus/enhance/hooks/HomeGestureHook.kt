package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/** The launcher supplies the gesture only; the portal owns the ball and capture. */
internal object HomeGestureHook {
    const val BALL = "taplus_enh_intent_ball"
    const val SESSION = "voice_assist_session"
    const val END = "taplus_enh_ball_end"
    private const val HOME = "com.miui.home"
    private const val VOICE = "com.miui.voiceassist"
    private val gestures = setOf("SideSlideHold", "NavLongPress", "NavDoubleClick")
    private var installed = false

    private fun dispatchBallEnd(ctx: Context, user: Int, session: String, function: String) {
        runCatching {
            val end = Intent(BackTapHook.ACTION).setClassName("com.miui.contentextension", ScreenHoldHook.SERVICE)
                .putExtra(SESSION, session).putExtra(END, if (function.endsWith("_cancel")) "cancel" else "up")
                .putExtra("at", android.os.SystemClock.uptimeMillis())
            val handle = android.os.UserHandle::class.java.getMethod("of", INT).invoke(null, user)
            Context::class.java.getMethod("startServiceAsUser", Intent::class.java, android.os.UserHandle::class.java)
                .invoke(ctx, end, handle)
        }.onFailure { L.w("HomeGesture", "ball terminal dispatch failed: $it") }
    }

    @Synchronized
    fun installSystem(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        val ams = cl.cls("com.android.server.am.ActivityManagerService") ?: return
        val methods = ams.declaredMethods.filter {
            it.name in setOf("startService", "startServiceInPackage") &&
                it.returnType == ComponentName::class.java && Intent::class.java in it.parameterTypes
        }
        if (methods.isEmpty()) return
        val main = Handler(Looper.getMainLooper())
        for (method in methods) {
            method.isAccessible = true
            val intentIndex = method.parameterTypes.indexOf(Intent::class.java)
            api.hook(method).intercept { chain ->
                val intent = chain.getArg(intentIndex) as? Intent ?: return@intercept chain.proceed()
                val component = intent.component
                if (component?.packageName != VOICE ||
                    component.className != "com.xiaomi.voiceassistant.VoiceService") return@intercept chain.proceed()
                val ctx = chain.getThisObject()?.let { it.fieldDeep("mContext")?.get(it) } as? Context
                    ?: return@intercept chain.proceed()
                val fromHome = ctx.packageManager.getPackagesForUid(Binder.getCallingUid())?.contains(HOME) == true ||
                    (method.name == "startServiceInPackage" && method.parameterTypes.indices.any {
                        method.parameterTypes[it] == String::class.java && chain.getArg(it) == HOME
                    })
                if (!fromHome) return@intercept chain.proceed()
                val gesture = intent.getStringExtra("triggerType")
                if (gesture !in gestures) return@intercept chain.proceed()
                val wm = ScreenHoldHook.currentWindowManager() ?: return@intercept chain.proceed()
                val user = wm.fieldDeep("mCurrentUserId")?.getInt(wm) ?: return@intercept chain.proceed()
                val action = runCatching {
                    val table = if (gesture == "SideSlideHold") Settings.Global::class.java else Settings.Secure::class.java
                    table.getMethod("getStringForUser", android.content.ContentResolver::class.java, String::class.java, INT)
                        .invoke(null, ctx.contentResolver, gesture, user) as? String
                }.getOrNull()
                if (action != "TaplusPortal" && action != "TaplusManual" && action != "TaplusIntentBall") return@intercept chain.proceed()
                val selectedAction = if (gesture == "SideSlideHold") "TaplusIntentBall" else action
                val function = intent.getStringExtra("voice_assist_function_key").orEmpty()
                val session = intent.getStringExtra(SESSION)
                main.post {
                    // The launcher times SideSlideHold before dispatching the service.
                    if (function.endsWith("_up") || function.endsWith("_cancel")) {
                        if (selectedAction == "TaplusIntentBall" && !session.isNullOrEmpty()) {
                            dispatchBallEnd(ctx, user, session, function)
                        }
                    } else BackTapHook.dispatchLayout(cl, ctx, manual = selectedAction == "TaplusManual",
                        ball = selectedAction == "TaplusIntentBall", session = session)
                }
                ComponentName("com.miui.contentextension", ScreenHoldHook.SERVICE)
            }
        }
        installed = true
        L.i("HomeGesture", "launcher service dispatch installed")
    }
}
