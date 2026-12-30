package com.taplus.enhance.popup

import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnAttach
import com.taplus.enhance.compose.applyMiuixGlass
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun DropdownSurface(modifier: Modifier, radiusDp: Int) {
    val dark = isSystemInDarkTheme()
    val fallback = MiuixTheme.colorScheme.surfaceContainer.toArgb()
    // Recreate only the background so the previous shader cannot hide the new fallback.
    key(dark) {
        AndroidView(modifier = modifier, factory = { ctx ->
            View(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = radiusDp * ctx.resources.displayMetrics.density
                    setColor(fallback)
                }
                clipToOutline = true
                doOnAttach { applyMiuixGlass(passWindowBlur = false, dark = dark) }
            }
        })
    }
}
