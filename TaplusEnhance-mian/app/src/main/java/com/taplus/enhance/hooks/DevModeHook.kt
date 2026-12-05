package com.taplus.enhance.hooks

import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 开发者模式无条件常开。
 *
 * TaplusSettingUtils.getTaplusSetting(ctx, key, def) 是宿主所有 dev 开关的统一读取口，
 * HostConfig 的 static final IS_PREVIEW / IS_STAGING 也在类初始化时读它，
 * 所以读取侧的 hook 必须在 onPackageLoaded（Application.onCreate 之前）装好。
 *
 * 必须无条件为真：否则主设置页 adjustIfShowDevPref() 会把开发者入口 remove 掉，
 * 「模块设置」这一行就从界面上消失。模块已经接管了那个入口，不该再让用户手动开一次。
 *
 * preview / staging / Server OCR 三个原生开关一律放行给宿主，
 * 模块不再重复提供同名开关 —— 那才是真正的功能冲突。
 */
object DevModeHook {
    private const val CLS = "com.miui.contentextension.utils.TaplusSettingUtils"
    private const val K_DEV = "key_dev_developer_mode_v1"

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true
        val c = cl.cls(CLS) ?: return

        c.methodsAny("getTaplusSetting").forEach { m ->
            api.hook(m).intercept { chain ->
                if ((chain.arg(1) as? String) == K_DEV) true else chain.proceed()
            }
            L.i("DevMode", "getTaplusSetting hooked")
        }

        // 宿主 UI 上「开发者模式」的关闭动作（写 false）直接吞掉，保证永远开着
        c.methodsAny("putTaplusSetting").forEach { m ->
            api.hook(m).intercept { chain ->
                val key = chain.arg(1) as? String
                val value = chain.arg(2) as? Boolean ?: false
                if (key == K_DEV && !value) null else chain.proceed()
            }
            L.i("DevMode", "putTaplusSetting hooked")
        }
    }
}