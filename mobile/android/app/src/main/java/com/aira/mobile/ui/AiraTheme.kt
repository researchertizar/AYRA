package com.aira.mobile.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Obsidian Spatial Voice OS palette and tactile motion tokens.
 */
object AiraColors {
    val ObsidianVoid = Color(0xFF05070B)
    val SlateSurface = Color(0xFF0C111B)
    val SlateElevated = Color(0xFF131B2A)
    val GlassBorder = Color(0xFF1E2A3F)
    val GlassHighlight = Color(0xFF283854)

    val ArcCyan = Color(0xFF38BDF8)
    val ArcCyanBright = Color(0xFF7DD3FC)
    val PlasmaIndigo = Color(0xFF818CF8)

    val EmeraldOk = Color(0xFF34D399)
    val AmberCaution = Color(0xFFFBBF24)
    val CoralAlert = Color(0xFFFB7185)

    val InkPrimary = Color(0xFFF8FAFC)
    val InkSecondary = Color(0xFF94A3B8)
    val InkMuted = Color(0xFF64748B)
}

private val AiraDarkColorScheme = darkColorScheme(
    primary = AiraColors.ArcCyan,
    onPrimary = AiraColors.ObsidianVoid,
    secondary = AiraColors.PlasmaIndigo,
    onSecondary = AiraColors.InkPrimary,
    background = AiraColors.ObsidianVoid,
    onBackground = AiraColors.InkPrimary,
    surface = AiraColors.SlateSurface,
    onSurface = AiraColors.InkPrimary,
    surfaceVariant = AiraColors.SlateElevated,
    onSurfaceVariant = AiraColors.InkSecondary,
    outline = AiraColors.GlassBorder,
    error = AiraColors.CoralAlert,
    onError = AiraColors.ObsidianVoid
)

@Composable
fun AiraTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AiraDarkColorScheme,
        content = content
    )
}

/**
 * GPU-only press feedback scaling (`scaleX`/`scaleY`) with optional click handler.
 */
@Composable
fun Modifier.airaPressScale(
    pressedScale: Float = 0.96f,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
        label = "aira_press_scale"
    )
    val base = this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
    return if (onClick != null) {
        base.clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = onClick
        )
    } else {
        base
    }
}
