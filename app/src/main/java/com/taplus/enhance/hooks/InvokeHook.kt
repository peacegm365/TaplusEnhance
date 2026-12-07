package com.taplus.enhance.hooks

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import io.github.libxposed.api.XposedInterface

/** Keeps the native capture listener registered while the user has long-press enabled. */
object InvokeHook {
    private const val SVC = "com.miui.contentextension.services.TextContentExtensionService"
    private const val UTIL = "com.miui.contentextension.utils.ContentCatcherUtil"
    private const val CALLBACK = "com.miui.contentextension.services.TextContentExtensionService\$1"

    /** 宿主用它判断 catcher 进程要不要保活 */
    private const val K_NET = "content_catcher_network_enabled_content_extension"

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        // 读侧：catcher 进程保活判定不被历史 0 拖回关闭态
        cl.cls(UTIL)?.method("getIntForUser", Context::class.java, String::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.INVOKE_KEEPALIVE) && chain.arg(1) == K_NET) 1 else chain.proceed()
            }
            L.i("Invoke", "getIntForUser hooked")
        }

        // The setting is authoritative, not the gesture capability or a mode cached at startup.
        cl.cls(UTIL)?.method("getCatcherPressMode", Context::class.java)?.let { method ->
            api.hook(method).intercept { chain ->
                val ctx = chain.getArg(0) as? Context
                val mode = ctx?.let { Settings.System.getInt(it.contentResolver, "support_long_press_mode", 0) }
                if (mode == 1 || mode == 2) mode else chain.proceed()
            }
        }

        // 写侧：宿主关订阅后立刻重新武装
        cl.cls(UTIL)?.method("switchCatcherConfig", Context::class.java, BOOL)?.let { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                if (keepListener(chain.ctxFromArg())) rearm(chain.ctxFromArg())
                null
            }
            L.i("Invoke", "switchCatcherConfig hooked")
        }

        // Idle cleanup is distinct from an explicit disable or a user switch.
        cl.cls(SVC)?.method("scheduleStopSelfJob")?.let { m ->
            api.hook(m).intercept { chain ->
                if (keepListener(Runtime.of(chain.getThisObject()))) null else chain.proceed()
            }
            L.i("Invoke", "idle listener shutdown hooked")
        }

        // 每次注册监听后确认订阅为开
        cl.cls(SVC)?.methodsAny("registerContentListener")?.forEach { m ->
            api.hook(m).intercept { chain ->
                chain.proceed()
                val ctx = Runtime.of(chain.getThisObject())
                if (keepListener(ctx)) rearm(ctx)
                null
            }
            L.i("Invoke", "registerContentListener hooked")
        }

        // 到达日志：系统到底有没有把这次手势送进来
        cl.cls(CALLBACK)?.methodsAny("onContentReceived")?.forEach { m ->
            api.hook(m).intercept { chain ->
                L.i("Invoke", "content arrived: ${describe(chain.arg(0))}")
                chain.proceed()
            }
            L.i("Invoke", "onContentReceived hooked")
        }
    }

    /** Prepare the native listener before creating another settings Activity. */
    fun beforeCopyDirectPage(ctx: Context) {
        if (!keepListener(ctx)) return
        rearm(ctx)
        runCatching {
            ctx.startService(Intent().setClassName(Config.HOST, SVC))
        }.onFailure { L.w("Invoke", "start native listener failed: ${it.javaClass.simpleName}") }
    }

    /** A regular service start repeats the native registration without destroying the service. */
    internal fun restoreAfterReload(ctx: Context) {
        if (Settings.System.getInt(ctx.contentResolver, K_NET, 0) != 1) return
        runCatching {
            checkNotNull(ctx.startService(Intent().setClassName(Config.HOST, SVC)))
            L.i("Invoke", "requested native listener registration after reload")
        }.onFailure { L.w("Invoke", "native listener registration failed: $it") }
    }

    private fun keepListener(ctx: Context?): Boolean = ctx != null && Config.get(ctx, Config.INVOKE_KEEPALIVE) &&
        Settings.System.getInt(ctx.contentResolver, K_NET, 0) == 1

    /** ContentCatcherManager.getInstance().updateClientConfig(host, jobTag, true) */
    private fun rearm(ctx: Context?) {
        val c = ctx ?: return
        runCatching {
            val mgr = Class.forName("miui.contentcatcher.sdk.ContentCatcherManager")
            val instance = mgr.getMethod("getInstance").invoke(null)
            val update = mgr.getMethod(
                "updateClientConfig", String::class.java, String::class.java, BOOL,
            )
            update.invoke(instance, Config.HOST, "text_pick", true)
            update.invoke(instance, Config.HOST, "image_pick", true)
            L.d("Invoke", "subscriptions re-armed")
        }.onFailure { L.w("Invoke", "re-arm failed: $it") }
    }

    /** 只打印定位信息，不打印识别正文 */
    private fun describe(result: Any?): String = runCatching {
        val params = result?.javaClass?.getMethod("getParams", String::class.java)
        val text = params?.invoke(result, "text_pick")
        val image = params?.invoke(result, "image_pick")
        val props = result?.javaClass?.getMethod("getPropertyMap")?.invoke(result) as? Map<*, *>
        val control = when (props?.get("observe_control_event")) {
            "257" -> "back"
            "258" -> "move"
            else -> if (props?.containsKey("observe_control_event") == true) "other" else null
        }
        "text=${text != null} image=${image != null} props=${props?.keys}" +
            (control?.let { " control=$it" } ?: "")
    }.getOrDefault("result unavailable")
}