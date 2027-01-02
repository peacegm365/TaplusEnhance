package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 目标进程抓取层的读取绕过（作用域 com.miui.contentextension）。
 *
 * 云端按包/Activity 下发的 AppConfigInfo 决定放不放行：
 *   getConfig()            triggers 不含当前 doublePickMode/singlePickMode、type/range 组合 → forbidden
 *   getPresentationType()  validArea 上下禁区带，触点落在带外 → forbidden
 * 两个开关分别作用于这两处，互不牵连。
 */
object PresentationHook {
    private const val CFG = "com.miui.contentextension.data.common.ContentExtensionConfig"
    private const val ACT_CFG = "com.miui.contentextension.data.common.ContentExtensionConfig\$ActivityConfigInfo"

    @Volatile private var installed = false

    private fun shortcutMayBypassBlacklist(cl: ClassLoader): Boolean = runCatching {
        val service = cl.cls("com.miui.contentextension.services.TextContentExtensionService") ?: return false
        val pick = service.field("mCatcherResult")?.get(null) ?: return false
        val params = pick.javaClass.getMethod("getParams", String::class.java).invoke(pick, "text_pick") as? Map<*, *>
        (params?.get("pick_mode") as? android.os.Bundle)?.getBoolean(BackTapHook.BYPASS_GESTURE_BLACKLIST) == true
    }.getOrDefault(false)

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        // 云端页面/应用禁用与触发方式限制
        cl.cls(CFG)?.method("getConfig", android.content.Context::class.java, String::class.java, String::class.java, android.graphics.Point::class.java)
            ?.let { m ->
                api.hook(m).intercept { chain ->
                    val r = chain.proceed() as? String
                    if (chain.cfg(Config.PAGE_CONFIG) && r == "forbidden") {
                        L.d("Presentation", "getConfig forbidden -> normal")
                        "normal"
                    } else r
                }
                L.i("Presentation", "getConfig hooked")
            }

        // Active power-key and screen-selection shortcuts may capture blacklisted apps;
        // the blacklist gate belongs only to intercepted touch gestures.
        cl.cls(CFG)?.method("getConfigWithUser", android.content.Context::class.java, String::class.java,
            String::class.java, android.graphics.Point::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                val result = chain.proceed() as? String
                if (result != "forbidden" || !shortcutMayBypassBlacklist(cl) ||
                    chain.getThisObject().callNoArgs("isForbiddenByUser") != true) return@intercept result
                L.d("Presentation", "shortcut pick bypassed app blacklist")
                "normal"
            }
            L.i("Presentation", "shortcut blacklist bypass hooked")
        }

        // validArea 上下禁区
        cl.cls(ACT_CFG)?.method("getPresentationType", INT, android.content.Context::class.java, android.graphics.Point::class.java)
            ?.let { m ->
                api.hook(m).intercept { chain ->
                    if (chain.cfg(Config.VALID_AREA)) "normal" else chain.proceed()
                }
                L.i("Presentation", "getPresentationType hooked")
            }
    }
}