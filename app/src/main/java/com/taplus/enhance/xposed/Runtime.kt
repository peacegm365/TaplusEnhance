package com.taplus.enhance.xposed

import android.content.Context
import io.github.libxposed.api.XposedInterface

/** 模块运行上下文：框架接口 + 宿主 Application。 */
object Runtime {
    const val TARGET = "com.miui.contentextension"

    @Volatile internal var retired = false
    @Volatile var api: XposedInterface? = null
    @Volatile var app: Context? = null

    fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()

    fun ctx(): Context? = app ?: currentApplication()

    /** 从被 hook 的对象取 Context：先找它自己的 mContext 字段（含父类），再退回全局 Application。 */
    fun of(obj: Any?): Context? {
        if (obj is Context) return obj
        if (obj != null) {
            var k: Class<*>? = obj.javaClass
            while (k != null && k.name != "java.lang.Object") {
                val f = runCatching { k.getDeclaredField("mContext") }.getOrNull()
                if (f != null) {
                    f.isAccessible = true
                    (runCatching { f.get(obj) as? Context }.getOrNull())?.let { return it }
                }
                k = k.superclass
            }
        }
        return ctx()
    }
}
