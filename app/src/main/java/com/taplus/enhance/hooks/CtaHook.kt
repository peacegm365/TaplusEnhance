package com.taplus.enhance.hooks

import android.app.Activity
import android.content.Context
import com.taplus.enhance.reflect.*
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 仅在宿主协议确认后应用跳过弹窗设置。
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

    private const val HOST_AGREED = "key_new_cta_open"

    private fun preferences(context: Context) =
        context.getSharedPreferences("pref_com_miui_contentextension", Context.MODE_PRIVATE)

    fun completed(context: Context): Boolean = preferences(context).getBoolean(HOST_AGREED, false)

    fun accept(activity: Activity): Boolean = runCatching {
        val prefs = preferences(activity)
        // 重放原生首次确认会重新开启长按和剪贴板，已开通过的用户保留原设置。
        if (!prefs.getBoolean(HOST_AGREED, false)) {
            checkNotNull(activity.javaClass.method("onCtaClick", BOOL)).invoke(activity, true)
            check(prefs.getBoolean(HOST_AGREED, false))
        }
        true
    }.onFailure { L.w("Cta", "确认传送门协议失败: ${it.cause ?: it}") }.getOrDefault(false)

    private fun bypass(context: Context?): Boolean =
        context != null && completed(context) && Config.get(context, Config.CTA_BYPASS)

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
                        if (bypass(chain.ctxFromArg())) false else chain.proceed()
                    }
                    n++
                }
            }
            ON.forEach { name ->
                c.methodsAny(name).forEach { m ->
                    api.hook(m).intercept { chain ->
                        if (bypass(chain.ctxFromArg())) true else chain.proceed()
                    }
                    n++
                }
            }
            L.i("Cta", "hooked $n methods")
        }

        cl.cls(PM)?.methodsAny("requestPrivacyUpdate")?.forEach { m ->
            api.hook(m).intercept { chain ->
                if (bypass(chain.ctxFromArg())) "" else chain.proceed()
            }
        }
    }
}
