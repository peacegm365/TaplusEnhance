package com.taplus.enhance.hooks

import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 跳过 CTA / 隐私弹窗（默认关）。
 *
 * 宿主 v5.1.5 CtaAndPrivacyUpdateUtil 真实方法：
 *   会弹窗的：showCtaIfNeed / tryToShowNewCtaDialog / shouldShowPrivacyPage   -> 旁路时 false
 *   表示已同意的：isCtaOpen / isTaplusCtaEnabled / isQSearchCtaEnabled / isDouyinPrivacyEnable -> 旁路时 true
 * 另外 PrivacyManager.requestPrivacyUpdate(...) 返回的更新文案会让 onStartPick 直接跳转隐私页，
 * 旁路时返回空串，让它继续走识别。
 */
object CtaHook {
    private const val CTA = "com.miui.contentextension.utils.CtaAndPrivacyUpdateUtil"
    private const val PM = "com.miui.privacypolicy.PrivacyManager"

    private val OFF = listOf("showCtaIfNeed", "tryToShowNewCtaDialog", "shouldShowPrivacyPage")
    private val ON = listOf("isCtaOpen", "isTaplusCtaEnabled", "isQSearchCtaEnabled", "isDouyinPrivacyEnable")

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        cl.cls(CTA)?.let { c ->
            var n = 0
            OFF.forEach { name ->
                c.methodsAny(name).forEach { m ->
                    api.hook(m).intercept { chain ->
                        if (chain.cfg(Config.CTA_BYPASS)) false else chain.proceed()
                    }
                    n++
                }
            }
            ON.forEach { name ->
                c.methodsAny(name).forEach { m ->
                    api.hook(m).intercept { chain ->
                        if (chain.cfg(Config.CTA_BYPASS)) true else chain.proceed()
                    }
                    n++
                }
            }
            L.i("Cta", "hooked $n methods")
        }

        cl.cls(PM)?.methodsAny("requestPrivacyUpdate")?.forEach { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.CTA_BYPASS)) "" else chain.proceed()
            }
        }
    }
}