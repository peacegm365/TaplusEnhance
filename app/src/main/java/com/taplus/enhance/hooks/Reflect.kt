package com.taplus.enhance.hooks

import com.taplus.enhance.util.L
import com.taplus.enhance.xposed.Runtime
import java.lang.reflect.Field
import java.lang.reflect.Method

/** 反射小工具 + Hook 参数安全读取。找不到只记日志，不抛。 */
internal fun ClassLoader.cls(name: String): Class<*>? = runCatching {
    Class.forName(name, false, this)
}.onFailure { L.w("Reflect", "class missing: $name") }.getOrNull()

internal fun Class<*>.method(name: String, vararg types: Class<*>): Method? = runCatching {
    getDeclaredMethod(name, *types).apply { isAccessible = true }
}.onFailure { L.w("Reflect", "method missing: ${this.name}.$name") }.getOrNull()

/** 按名字取全部同名方法（覆盖重载）。找不到记日志返回空表。 */
internal fun Class<*>.methodsAny(name: String): List<Method> {
    val list = declaredMethods.filter { it.name == name }.mapNotNull { m ->
        runCatching { m.apply { isAccessible = true } }.getOrNull()
    }
    if (list.isEmpty()) L.w("Reflect", "methodsAny missing: ${this.name}.$name")
    return list
}

internal fun Class<*>.methodAny(name: String): Method? = methodsAny(name).firstOrNull()

/**
 * 沿继承链找声明类：宿主类的方法常常声明在父类（例如 PreferenceFragmentCompat.onNavigateToScreen）。
 * 返回 Pair(声明类, 方法)，hook 必须打在声明类上。
 */
internal fun Class<*>.methodDeep(name: String): Pair<Class<*>, Method>? {
    var k: Class<*>? = this
    while (k != null && k.name != "java.lang.Object") {
        k.declaredMethods.firstOrNull { it.name == name }?.let {
            runCatching { it.isAccessible = true }
            return k to it
        }
        k = k.superclass
    }
    L.w("Reflect", "methodDeep missing: ${this.name}.$name")
    return null
}

internal fun Class<*>.field(name: String): Field? = runCatching {
    getDeclaredField(name).apply { isAccessible = true }
}.onFailure { L.w("Reflect", "field missing: ${this.name}.$name") }.getOrNull()

/** 沿继承链找字段（含 static）。 */
internal fun Any?.fieldDeep(name: String): Field? {
    val obj = this ?: return null
    var k: Class<*>? = obj.javaClass
    while (k != null && k.name != "java.lang.Object") {
        val f = runCatching { k.getDeclaredField(name) }.getOrNull()
        if (f != null) {
            f.isAccessible = true
            return f
        }
        k = k.superclass
    }
    return null
}

/** 反射调无参实例方法，失败返回 null。 */
internal fun Any?.callNoArgs(name: String): Any? {
    val obj = this ?: return null
    return runCatching {
        obj.javaClass.getMethod(name).apply { isAccessible = true }.invoke(obj)
    }.getOrNull()
}

/** 反射调单参实例方法，按给定类型查找。 */
internal fun Any?.callOneArg(name: String, paramType: Class<*>, value: Any?): Boolean {
    val obj = this ?: return false
    return runCatching {
        obj.javaClass.getMethod(name, paramType).apply { isAccessible = true }.invoke(obj, value)
        true
    }.onFailure { L.w("Reflect", "callOneArg $name: $it") }.getOrDefault(false)
}

/** 从 Hook Chain 里安全取第 index 个参数。 */
internal fun Any?.arg(index: Int): Any? {
    val chain = this ?: return null
    return runCatching {
        chain.javaClass.getMethod("getArg", Integer.TYPE).invoke(chain, index)
    }.getOrNull()
}

/** 链上第 0 个参数是 Context 时用它，否则退回全局 Application。 */
internal fun Any?.ctxFromArg(): android.content.Context? =
    this.arg(0) as? android.content.Context ?: Runtime.ctx()

/** 被 hook 对象自身能当 Context 用就用它，否则退回全局 Application。 */
internal fun Any?.selfCtx(): android.content.Context? {
    (this as? android.content.Context)?.let { return it }
    return Runtime.of(this)
}

/** 宿主里读开关：拿不到 Context 时按默认值走，绝不抛。 */
internal fun Any?.cfg(key: String, default: Boolean = false): Boolean {
    val c = this.ctxFromArg() ?: return default
    return com.taplus.enhance.config.Config.get(c, key)
}

/** 原始类型 Class 常量：Kotlin 的 javaPrimitiveType 可空，反射签名需要非空 Class<*> */
internal val BOOL: Class<*> = java.lang.Boolean.TYPE
internal val INT: Class<*> = java.lang.Integer.TYPE
