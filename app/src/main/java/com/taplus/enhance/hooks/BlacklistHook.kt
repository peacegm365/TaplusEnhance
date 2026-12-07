package com.taplus.enhance.hooks

import android.content.Context
import com.taplus.enhance.config.Config
import com.taplus.enhance.util.L
import io.github.libxposed.api.XposedInterface

/**
 * 只停用云端黑名单。
 *
 * 宿主 BlacklistUtils.getAllBlacklist() = 云端(或随包 assets 副本) + 设置页里你自己勾选的本地列表。
 * 本开关只把「云端那一份」清空，并跳过云端拉取：
 *   getBlacklistFromCloudOrAssets() -> 空表
 *   getBlacklistIfNeed()            -> 不发请求
 *
 * 用户自己在设置页勾的应用黑名单照常生效（那边本来就能自己关），合并表与写回
 * Settings.Global(taplus_blacklist) 都不拦截，所以宿主放行判定和目标进程的手势监听
 * 看到的仍然是「只剩你本地那份」。
 */
object BlacklistHook {
    private const val BL = "com.miui.contentextension.setting.whitelist.utils.BlacklistUtils"

    @Volatile private var installed = false

    fun install(api: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true

        val bl = cl.cls(BL) ?: return

        bl.methodsAny("getBlacklistFromCloudOrAssets").forEach { m ->
            api.hook(m).intercept { chain ->
                if (chain.cfg(Config.BLACKLIST_OFF)) ArrayList<String>() else chain.proceed()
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