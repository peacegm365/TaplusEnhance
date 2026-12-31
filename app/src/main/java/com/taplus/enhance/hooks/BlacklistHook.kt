package com.taplus.enhance.hooks

import com.taplus.enhance.reflect.*

import android.content.Context
import android.content.pm.ApplicationInfo
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/** 宿主从默认名单中剔除用户手动放行的应用，再合并本地黑名单并写回系统。 */
object BlacklistHook {
    private const val BL = "com.miui.contentextension.setting.whitelist.utils.BlacklistUtils"

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        val bl = cl.cls(BL) ?: return

        bl.method("getBlacklistFromCloudOrAssets", Context::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                val defaults = linkedSetOf<String>()
                if (!chain.cfg(Config.BLACKLIST_OFF)) (chain.proceed() as? List<*>)?.filterIsInstanceTo(defaults)
                val ctx = chain.getArg(0) as Context
                runCatching {
                    for (app in ctx.packageManager.getInstalledApplications(0)) {
                        @Suppress("DEPRECATION")
                        if (app.category == ApplicationInfo.CATEGORY_GAME || app.flags and ApplicationInfo.FLAG_IS_GAME != 0) {
                            defaults.add(app.packageName)
                        }
                    }
                }.onFailure { L.w("Blacklist", "game detection failed: $it") }
                ArrayList(defaults)
            }
            L.i("Blacklist", "getBlacklistFromCloudOrAssets hooked")
        }
        bl.methodsAny("getBlackListFromCloud").forEach { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.BLACKLIST_OFF)) ArrayList<String>() else chain.proceed()
            }
            L.i("Blacklist", "getBlackListFromCloud hooked")
        }
        cl.cls(BL)?.method("getBlacklistIfNeed", Context::class.java)?.let { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.BLACKLIST_OFF)) null else chain.proceed()
            }
            L.i("Blacklist", "getBlacklistIfNeed hooked")
        }
    }
}