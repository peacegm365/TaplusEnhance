package com.taplus.enhance.compose

import android.content.Context
import android.os.Parcelable
import android.view.View
import com.taplus.enhance.util.L
import kotlin.math.roundToInt

/** The host Miuix popup's default transparent material, shared by the sheet, action bubbles and drag windows. */
internal fun View.applyMiuixGlass(passWindowBlur: Boolean, dark: Boolean, loading: Boolean = false): Boolean = runCatching {
    val cl = context.classLoader
    val viewType = View::class.java
    val bool = Boolean::class.javaPrimitiveType!!
    val int = Int::class.javaPrimitiveType!!
    val hyper = cl.loadClass("miuix.core.util.HyperMaterialUtils")
    val blur = cl.loadClass("miuix.core.util.MiuiBlurUtils")
    if (hyper.getMethod("isFeatureEnable", Context::class.java).invoke(null, context) != true) return@runCatching false
    val permission = hyper.getMethod("hasMaterialPermission", viewType, String::class.java, int)
    fun allowed(type: Int) = permission.invoke(null, this, context.packageName, type) == true
    if (passWindowBlur && !allowed(1)) return@runCatching false
    val token = cl.loadClass("miuix.popupwidget.widget.PopupWindow").getField("PopupView_Glass_Material").get(null)
    val configType = cl.loadClass("miuix.core.util.MaterialDayNightConfig")
    val config = configType.getMethod("create", Parcelable::class.java).invoke(null, token) ?: return@runCatching false
    val light = !dark
    val material = configType.getMethod("get", bool).invoke(config, light) ?: return@runCatching false
    fun get(name: String) = material.javaClass.getMethod(name).invoke(material)
    // As in the host PopupWindow, apply the glass shader to the card, not the whole window.
    // The glass shader always rounds all four corners, even with an asymmetric outline.
    val glass = if (loading) null else get("getGlassConfig")
    val pass = blur.getMethod("setPassWindowBlurEnabled", viewType, bool)
    val glassApplied = glass != null && hyper.getMethod("isSupportGlass").invoke(null) == true &&
        hyper.getMethod("isEnableBionics", Context::class.java).invoke(null, context) == true && allowed(8) &&
        pass.invoke(null, this, passWindowBlur) == true &&
        hyper.getMethod("tryApplyContainerWithGlass", viewType, glass.javaClass).invoke(null, this, glass) == true
    if (!glassApplied) {
        if (!allowed(2)) return@runCatching false
        val configBlur = get("getBlurConfig") ?: return@runCatching false
        val radius = (configBlur.javaClass.getField("blurRadius").getInt(configBlur) * resources.displayMetrics.density).roundToInt()
        // Only the conventional blur path shares a window sampler between bubbles.
        val container = if (passWindowBlur) rootView else this
        if (pass.invoke(null, container, passWindowBlur) != true ||
            blur.getMethod("setBackgroundOnlyBlur", viewType, int).invoke(null, container, radius) != true ||
            blur.getMethod("setViewBlurMode", viewType, int).invoke(null, this, 1) != true) return@runCatching false
        if (container !== this) {
            pass.invoke(null, this, false)
            blur.getMethod("setBackgroundBlurMode", viewType, int).invoke(null, this, 0)
        }
        blur.getMethod("clearBackgroundBlendConfig", viewType).invoke(null, this)
        hyper.getMethod("applyElement", viewType, material.javaClass).invoke(null, this, material)
    }
    if (passWindowBlur) {
        val bloom = cl.loadClass("miuix.core.util.HyperBloomStrokeUtils")
        val enhanced = runCatching {
            val name = if (light) "Glass_Stroke_Middle_Light" else "Glass_Stroke_Middle_Dark"
            val tokenStroke = cl.loadClass("miuix.theme.token.BloomStrokeToken").getField(name).get(null) as FloatArray
            // Widen the rim and brighten both light sources without tinting the glass body.
            val stroke = tokenStroke.copyOf()
            stroke[0] = 1.4f
            stroke[6] = 1.4f
            stroke[13] = 0.95f
            stroke[20] = 0.85f
            bloom.getMethod("setBloomStrokeWithDp", viewType, FloatArray::class.java).invoke(null, this, stroke) == true
        }.getOrDefault(false)
        // applyElement already installs the stock stroke on the conventional blur path.
        if (!enhanced && glassApplied) get("getBloomStrokeConfig")?.let { stroke ->
            bloom.getMethod("setBloomStrokeConfig", viewType, stroke.javaClass).invoke(null, this, stroke)
        }
    }
    background?.mutate()?.alpha = 0
    clipToOutline = true
    L.i("SheetMaterial", "default Miuix glass applied: passWindow=$passWindowBlur")
    true
}.onFailure { L.w("SheetMaterial", "default Miuix glass unavailable: ${it.cause ?: it}") }.getOrDefault(false)
