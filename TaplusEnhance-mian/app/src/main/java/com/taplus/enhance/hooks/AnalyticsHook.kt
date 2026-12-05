package com.taplus.enhance.hooks

import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 关闭埋点上报（默认关）。
 * 宿主 Analy 里 track / trackStartEvent / trackQuitEvent / trackApi* 等全是 static void，逐个吞掉。
 */
object AnalyticsHook {
    private const val ANALY = "com.miui.contentextension.analy.Analy"

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true
        val c = cl.cls(ANALY) ?: return
        var n = 0
        for (m in c.declaredMethods.filter { it.name.startsWith("track") }) {
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.ANALYTICS_OFF)) null else chain.proceed()
            }
            n++
        }
        L.i("Analytics", "hooked $n track* methods")
    }
}