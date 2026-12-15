package com.taplus.enhance.hooks

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import java.lang.reflect.Proxy

/** Use the installed XiaoAi renderer, including its MGL shaders and animation state. */
internal class XiaoAiIntentBall(ctx: Context, completed: (Boolean) -> Unit) {
    private val source = ctx.createPackageContext("com.miui.voiceassist", Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
    private val loader = source.classLoader
    private val type = loader.loadClass("com.xiaomi.voiceassist.shaderanimation.mgl.intentionalball.IntentionalBallMglTextureView")
    private val renderContext = object : ContextWrapper(ctx) {
        override fun getResources(): Resources = source.resources
        override fun getAssets() = source.assets
        override fun getClassLoader(): ClassLoader = loader
        override fun getApplicationContext(): Context = this
    }
    val radius = source.resources.getDimension(source.resources.getIdentifier("intentional_ball_radius", "dimen", source.packageName))
    val view = type.getConstructor(Context::class.java, Float::class.javaPrimitiveType).newInstance(renderContext, radius) as View
    private val callbackType = loader.loadClass(type.name + "\$a")
    private val listener = Proxy.newProxyInstance(loader, arrayOf(callbackType)) { proxy, method, args ->
        when (method.name) {
            "onReleaseComplete" -> { completed(args?.get(0) == true); null }
            "onSpawnComplete" -> null
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "TaplusBallAnimationListener"
            else -> null
        }
    }
    init { type.getMethod("setOnBallAnimationListener", callbackType).invoke(view, listener) }
    private fun call(name: String, vararg values: Float) {
        type.getMethod(name, *Array(values.size) { Float::class.javaPrimitiveType!! }).invoke(view, *values.toTypedArray())
    }
    fun enter(edgeX: Float, edgeY: Float, fingerX: Float, fingerY: Float) = call("enterFromEdge", edgeX, edgeY, fingerX, fingerY)
    fun spawn(x: Float, y: Float) = call("spawn", x, y)
    fun move(x: Float, y: Float) = call("updateFingerPosition", x, y)
    fun release() { type.getMethod("release").invoke(view) }
    fun destroy() { type.getMethod("destroy").invoke(view) }
}
