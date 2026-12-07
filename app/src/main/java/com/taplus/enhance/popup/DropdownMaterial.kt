package com.taplus.enhance.popup

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnAttach
import top.yukonga.miuix.kmp.theme.MiuixTheme
import android.graphics.drawable.GradientDrawable
import android.os.Parcelable
import android.view.View
import com.taplus.enhance.util.L
import kotlin.math.roundToInt

@Composable
internal fun DropdownSurface(modifier: Modifier, radiusDp: Int) {
    val colors = MiuixTheme.colorScheme
    // Native popup glass expects a separate blur window; inline glass can sample a bright
    // scene even in night mode. Use the MIUIX solid fallback in this mode for text contrast.
    if (isSystemInDarkTheme()) {
        Box(modifier.background(colors.surfaceContainer, RoundedCornerShape(radiusDp.dp)))
        return
    }
    val fallback = colors.surfaceContainer.toArgb()
    AndroidView(modifier = modifier, factory = { ctx ->
        View(ctx).apply {
            val id = ctx.resources.getIdentifier("miuix_appcompat_dropdown_popup_background_color_light", "color", ctx.packageName)
            val color = if (id != 0) ctx.getColor(id) else fallback
            background = GradientDrawable().apply {
                cornerRadius = radiusDp * ctx.resources.displayMetrics.density
                setColor(color or 0xFF000000.toInt())
            }
            clipToOutline = true
            doOnAttach { applyDropdownMaterial() }
        }
    })
}

/** Apply the host Spinner popup's material without its separate-window blur configuration. */
private fun View.applyDropdownMaterial() {
    val cl = context.classLoader
    val view = View::class.java
    val bool = Boolean::class.javaPrimitiveType!!
    val int = Int::class.javaPrimitiveType!!
    val applied = runCatching {
        val popup = cl.loadClass("miuix.popupwidget.widget.PopupWindow")
        val token = popup.getField("PopupView_Glass_Material").get(null)
        val configType = cl.loadClass("miuix.core.util.MaterialDayNightConfig")
        val config = configType.getMethod("create", Parcelable::class.java).invoke(null, token)
        val light = cl.loadClass("miuix.core.util.MiuixUIUtils")
            .getMethod("isLightTheme", Context::class.java).invoke(null, context)
        val material = configType.getMethod("get", bool).invoke(config, light) ?: return@runCatching false
        fun get(name: String) = material.javaClass.getMethod(name).invoke(material)
        val hyper = cl.loadClass("miuix.core.util.HyperMaterialUtils")
        val blur = cl.loadClass("miuix.core.util.MiuiBlurUtils")
        fun allowed(kind: Int) = hyper.getMethod("hasMaterialPermission", view, String::class.java, int)
            .invoke(null, this, context.packageName, kind) == true
        fun setBlur(name: String, value: Int) = blur.getMethod(name, view, int).invoke(null, this, value)
        val glass = get("getGlassConfig")
        val useGlass = glass != null && hyper.getMethod("isSupportGlass").invoke(null) == true &&
            hyper.getMethod("isEnableBionics", Context::class.java).invoke(null, context) == true && allowed(8)
        if (!useGlass && !allowed(2)) return@runCatching false
        // The source here is the host screenshot/scene behind the card, in this same window.
        blur.getMethod("setPassWindowBlurEnabled", view, bool).invoke(null, this, false)
        if (useGlass && glass != null && hyper.getMethod("tryApplyContainerWithGlass", view, glass.javaClass)
                .invoke(null, this, glass) == true) {
            L.i("SheetMaterial", "native dropdown glass applied")
            return@runCatching true
        }
        if (!allowed(2)) return@runCatching false
        val blurConfig = get("getBlurConfig") ?: return@runCatching false
        val radius = blurConfig.javaClass.getField("blurRadius").getInt(blurConfig)
        if (radius <= 0 || setBlur("setBackgroundOnlyBlur", (radius * resources.displayMetrics.density).roundToInt()) != true ||
            setBlur("setViewBlurMode", 1) != true) return@runCatching false
        get("getColorBlendConfig")?.let { blend ->
            val colors = blend.javaClass.getField("blendColors").get(blend)
            val modes = blend.javaClass.getField("blendModes").get(blend)
            blur.getMethod("setBackgroundBlendConfig", view, IntArray::class.java, IntArray::class.java)
                .invoke(null, this, colors, modes)
        }
        get("getBloomStrokeConfig")?.let { stroke ->
            cl.loadClass("miuix.core.util.HyperBloomStrokeUtils")
                .getMethod("setBloomStrokeConfig", view, stroke.javaClass).invoke(null, this, stroke)
        }
        get("getShadowConfig")?.let { shadow ->
            cl.loadClass("miuix.core.util.MiShadowUtils")
                .getMethod("setShadowConfig", view, shadow.javaClass).invoke(null, this, shadow)
        }
        L.i("SheetMaterial", "native dropdown blur applied")
        true
    }.onFailure { L.w("SheetMaterial", "native dropdown unavailable: ${it.cause ?: it}") }.getOrDefault(false)
    if (applied) (background as? GradientDrawable)?.alpha = 0
    else L.i("SheetMaterial", "opaque fallback")
}