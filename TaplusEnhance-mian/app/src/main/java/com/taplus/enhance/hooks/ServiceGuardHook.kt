package com.taplus.enhance.hooks

import android.content.Context
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import io.github.libxposed.api.XposedInterface

/**
 * 服务侧触发闸门（宿主进程）。
 *
 * onStartPick() 实际闸门（v5.1.5）：
 *   1. MiuiPadUtils.isPcMode()                                        —— PC_MODE
 *   2. mIsTesting || mCatcherResult == null || !sIsTaskFinished || sKeyboardIsShowing
 *                                                                       —— TASK_QUEUE / KEYBOARD_GUARD
 *   3. Build.IS_FLIP && DeviceHelper.isTinyScreen()                     —— FLIP_TINY
 * IS_FLIP 是 miuix.os.Build 的 static final，改不了，只能旁路它 AND 的另一半 isTinyScreen。
 */
object ServiceGuardHook {
    private const val SVC = "com.miui.contentextension.services.TextContentExtensionService"
    private const val CALLBACK = "com.miui.contentextension.services.TextContentExtensionService\$1"
    private const val KB_RECEIVER = "com.miui.contentextension.services.TextContentExtensionService\$KeyboardWatcherReceiver"
    private const val PAD = "com.miui.contentextension.utils.MiuiPadUtils"
    private const val DEV = "miuix.os.DeviceHelper"

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true
        val svc = cl.cls(SVC) ?: run { L.w("ServiceGuard", "$SVC missing"); return }
        val kb = svc.field("sKeyboardIsShowing")
        val task = svc.field("sIsTaskFinished")

        svc.methodAny("onStartPick")?.let { m ->
            api.hook(m).intercept { chain ->
                release(chain.ctxFromArg(), kb, task)
                chain.proceed()
            }
            L.i("ServiceGuard", "onStartPick hooked")
        }
        cl.cls(CALLBACK)?.methodsAny("onContentReceived")?.forEach { m ->
            api.hook(m).intercept { chain ->
                // Move/back are control messages, not a new pick. Marking the task finished here
                // makes the host drop the message instead of closing the active bubble.
                val props = chain.getArg(0).callNoArgs("getPropertyMap") as? Map<*, *>
                if (props?.containsKey("observe_control_event") != true) {
                    release(chain.ctxFromArg(), kb, task)
                }
                chain.proceed()
            }
            L.i("ServiceGuard", "onContentReceived hooked")
        }
        cl.cls(KB_RECEIVER)?.methodsAny("onReceive")?.forEach { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val ctx = chain.ctxFromArg() ?: Runtime.ctx()
                if (ctx != null && Config.get(ctx, Config.KEYBOARD_GUARD)) {
                    runCatching { kb?.setBoolean(null, false) }
                }
                null
            }
            L.i("ServiceGuard", "KeyboardWatcherReceiver.onReceive hooked")
        }

        cl.cls(PAD)?.method("isPcMode", Context::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.PC_MODE)) false else chain.proceed()
            }
            L.i("ServiceGuard", "isPcMode hooked")
        }
        cl.cls(DEV)?.method("isTinyScreen", Context::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.FLIP_TINY)) false else chain.proceed()
            }
            L.i("ServiceGuard", "isTinyScreen hooked")
        }
    }

    private fun release(
        ctx: Context?,
        kb: java.lang.reflect.Field?,
        task: java.lang.reflect.Field?,
    ) {
        if (ctx == null) return
        if (Config.get(ctx, Config.KEYBOARD_GUARD)) {
            runCatching { kb?.setBoolean(null, false) }
        }
        if (Config.get(ctx, Config.TASK_QUEUE)) {
            runCatching { task?.setBoolean(null, true) }
        }
    }
}