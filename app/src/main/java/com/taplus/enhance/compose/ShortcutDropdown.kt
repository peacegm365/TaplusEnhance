package com.taplus.enhance.compose

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Spinner
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.core.view.doOnDetach
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.taplus.enhance.ui.AboutNavigation
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassMotion

internal fun bindShortcutDropdown(row: View, spinner: Spinner) {
    val activity = generateSequence<Context>(row.context) { (it as? ContextWrapper)?.baseContext }
        .filterIsInstance<Activity>().firstOrNull() ?: return
    // MIUI opens its own popup from both ACTION_UP and performClick.
    row.setOnTouchListener(null)
    spinner.isClickable = false
    row.setOnClickListener {
        if (spinner.count == 0 || !spinner.isShown) return@setOnClickListener
        row.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        showShortcutDropdown(activity, row, spinner)
    }
}

private fun showShortcutDropdown(activity: Activity, row: View, spinner: Spinner) {
    val decor = activity.window.decorView as ViewGroup
    val content = decor.findViewById<View>(android.R.id.content) ?: return
    // Flexible MIUI layouts place the selected text outside the spinner carrying the arrow.
    val text = row.findViewById<View>(android.R.id.text1)?.takeIf {
        it.isShown && it !== spinner.findViewById<View>(android.R.id.text1)
    }
    val values = listOfNotNull(text, spinner)
    val bounds = android.graphics.Rect()
    val xy = IntArray(2)
    for (value in values) {
        value.getLocationInWindow(xy)
        bounds.union(xy[0], xy[1], xy[0] + value.width, xy[1] + value.height)
    }
    val anchor = Rect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
    val entry = DropdownEntry(List(spinner.count) { index ->
        DropdownItem(text = spinner.getItemAtPosition(index).toString(), selected = index == spinner.selectedItemPosition,
            onClick = { spinner.setSelection(index) })
    })
    val owners = ComposeOwners().apply { create() }
    val host = ComposeView(activity.forModuleCompose()).apply {
        isClickable = true
        setViewTreeLifecycleOwner(owners)
        setViewTreeViewModelStoreOwner(owners)
        setViewTreeSavedStateRegistryOwner(owners)
        setParentCompositionContext(createLifecycleAwareWindowRecomposer(lifecycle = owners.lifecycle))
    }
    var open by mutableStateOf(true)
    var restoring by mutableStateOf(false)
    // Match the value and chevron layer of Miuix glassPopupAnchorValue on the native row.
    val alpha = Animatable(1f)
    fun fade(value: Float) {
        val blur = 4f * row.resources.displayMetrics.density * (1f - value)
        for (view in values) {
            view.alpha = value
            if (Build.VERSION.SDK_INT >= 31) {
                view.setRenderEffect(if (blur > 0.1f) RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL) else null)
            }
        }
    }
    host.setContent {
        PortalTheme {
            AboutNavigation(activity) {
                LaunchedEffect(restoring) {
                    alpha.animateTo(if (restoring) 1f else 0f, GlassMotion.default()) { fade(value) }
                    if (restoring) host.post { decor.removeView(host) }
                }
                if (restoring) return@AboutNavigation
                val backdrop = rememberLayerBackdrop(onDrawUnderlay = {
                    drawIntoCanvas {
                        val canvas = it.nativeCanvas
                        content.getLocationInWindow(xy)
                        val save = canvas.save()
                        canvas.translate(xy[0].toFloat(), xy[1].toFloat())
                        content.draw(canvas)
                        canvas.restoreToCount(save)
                    }
                })
                Box(Modifier.fillMaxSize()) {
                    Spacer(Modifier.fillMaxSize().layerBackdrop(backdrop))
                    GlassDropdownPopup(entry = entry, show = open, anchorBounds = anchor, backdrop = backdrop,
                        onDismissRequest = { open = false }, onDismissFinished = { restoring = true })
                }
            }
        }
    }
    decor.addView(host, -1, -1)
    host.doOnDetach {
        fade(1f)
        owners.destroy()
    }
}
