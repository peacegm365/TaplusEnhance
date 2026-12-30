package com.taplus.enhance.ui

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** The about-page update hint and updater action share one glass surface and button geometry. */
@Composable
internal fun UpdateActionButton(
    text: String,
    backdrop: Backdrop?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = true,
) {
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val shape = remember { GlassShape(50.dp) }
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.glassPanel(
            backdrop = backdrop,
            shape = shape,
            style = GlassDefaults.style(dark),
            material = GlassTopAppBarDefaults.buttonMaterial(),
            stroke = GlassTopAppBarDefaults.buttonStroke(),
            shadow = null,
            // The flat glass material keeps blur/highlights without the AGSL refraction array.
            shading = false,
            fallback = Modifier.background(colors.surfaceContainerHigh, shape),
        ),
        colors = ButtonDefaults.buttonColors(
            color = Color.Transparent,
            contentColor = if (primary) colors.primary else colors.onSurface,
        ).copy(disabledColor = Color.Transparent),
    ) {
        Text(text)
    }
}
