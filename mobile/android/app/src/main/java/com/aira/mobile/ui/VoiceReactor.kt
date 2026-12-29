package com.aira.mobile.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.sin

enum class VoiceUiState {
    STANDBY,
    LISTENING,
    THINKING,
    SPEAKING
}

@Composable
fun VoiceReactorCore(
    state: VoiceUiState,
    audioLevel: Float,
    liveMode: Boolean,
    subtitle: String,
    onTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val smoothedLevel by animateFloatAsState(
        targetValue = when (state) {
            VoiceUiState.LISTENING -> audioLevel.coerceIn(0.08f, 1f)
            VoiceUiState.SPEAKING -> 0.58f
            VoiceUiState.THINKING -> 0.35f
            VoiceUiState.STANDBY -> 0.05f
        },
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 240f),
        label = "voice_rms_smooth"
    )

    val inf = rememberInfiniteTransition(label = "reactor_inf")
    val phase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2.0).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (state == VoiceUiState.THINKING) 1400 else 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "reactor_phase"
    )
    val sweepAngle by inf.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (state == VoiceUiState.THINKING) 1100 else 8000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "reactor_sweep"
    )
    val breathe by inf.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "reactor_breathe"
    )

    val accent = when (state) {
        VoiceUiState.LISTENING -> AiraColors.ArcCyanBright
        VoiceUiState.THINKING -> AiraColors.PlasmaIndigo
        VoiceUiState.SPEAKING -> AiraColors.EmeraldOk
        VoiceUiState.STANDBY -> if (liveMode) AiraColors.ArcCyan else AiraColors.ArcCyan.copy(alpha = 0.78f)
    }
    val secondaryAccent = when (state) {
        VoiceUiState.SPEAKING -> AiraColors.ArcCyan
        VoiceUiState.LISTENING -> AiraColors.PlasmaIndigo
        VoiceUiState.THINKING -> AiraColors.ArcCyanBright
        VoiceUiState.STANDBY -> AiraColors.PlasmaIndigo.copy(alpha = 0.65f)
    }

    val stateLabel = when (state) {
        VoiceUiState.LISTENING -> "Listening…"
        VoiceUiState.THINKING -> "Reasoning…"
        VoiceUiState.SPEAKING -> "Speaking · Tap to interrupt"
        VoiceUiState.STANDBY -> if (liveMode) "Live Talk ready · Tap orb" else "Tap to speak"
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(144.dp)
                .airaPressScale(pressedScale = 0.93f, onClick = onTap),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(144.dp)) {
                val c = Offset(size.width / 2f, size.height / 2f)
                val baseR = size.minDimension * 0.27f
                val reactBoost = smoothedLevel * 18f
                val outerR = baseR * 1.56f * (if (state == VoiceUiState.STANDBY) breathe else 1f) + reactBoost

                // Ambient glow halo
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(accent.copy(alpha = 0.28f + smoothedLevel * 0.20f), Color.Transparent),
                        center = c,
                        radius = outerR * 1.15f
                    ),
                    radius = outerR * 1.15f,
                    center = c
                )

                // Outer segmented orbital ring
                val ringRectSize = Size((baseR + 25f) * 2f, (baseR + 25f) * 2f)
                val ringTopLeft = Offset(c.x - ringRectSize.width / 2f, c.y - ringRectSize.height / 2f)
                drawArc(
                    color = accent.copy(alpha = if (state == VoiceUiState.STANDBY) 0.35f else 0.78f),
                    startAngle = sweepAngle,
                    sweepAngle = 115f,
                    useCenter = false,
                    topLeft = ringTopLeft,
                    size = ringRectSize,
                    style = Stroke(width = 3.5f, cap = StrokeCap.Round)
                )
                drawArc(
                    color = secondaryAccent.copy(alpha = if (state == VoiceUiState.STANDBY) 0.26f else 0.65f),
                    startAngle = sweepAngle + 180f,
                    sweepAngle = 82f,
                    useCenter = false,
                    topLeft = ringTopLeft,
                    size = ringRectSize,
                    style = Stroke(width = 2.6f, cap = StrokeCap.Round)
                )

                // Inner precision hairline ring
                drawCircle(
                    color = accent.copy(alpha = 0.28f),
                    radius = baseR + 13f + smoothedLevel * 7f,
                    center = c,
                    style = Stroke(width = 1.6f)
                )

                // Luminous core orb
                val coreR = baseR * (0.92f + smoothedLevel * 0.14f) * (if (state == VoiceUiState.STANDBY) (0.96f + (breathe - 0.94f) * 0.5f) else 1f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.92f),
                            accent.copy(alpha = 0.85f),
                            secondaryAccent.copy(alpha = 0.45f)
                        ),
                        center = Offset(c.x - coreR * 0.18f, c.y - coreR * 0.18f),
                        radius = coreR * 1.15f
                    ),
                    radius = coreR,
                    center = c
                )
            }
            Icon(
                imageVector = if (state == VoiceUiState.LISTENING || liveMode) AiraIcons.MicLive else AiraIcons.Mic,
                contentDescription = stateLabel,
                tint = AiraColors.ObsidianVoid,
                modifier = Modifier.size(26.dp)
            )
        }

        // 20-bar symmetric acoustic waveform driven by live RMS level
        Canvas(
            modifier = Modifier
                .fillMaxWidth(0.68f)
                .height(22.dp)
        ) {
            val barCount = 20
            val barGap = size.width / barCount
            val barW = (barGap * 0.44f).coerceAtLeast(3f)
            val centerIdx = (barCount - 1) / 2f
            for (i in 0 until barCount) {
                val distNorm = abs(i - centerIdx) / centerIdx
                val envelope = (1f - distNorm * 0.65f).coerceIn(0.25f, 1f)
                val wave = when (state) {
                    VoiceUiState.LISTENING -> {
                        val ripple = 0.55f + 0.45f * sin(phase * 2.2f + i * 0.65f)
                        (0.18f + smoothedLevel * 0.85f * ripple) * envelope
                    }
                    VoiceUiState.SPEAKING -> {
                        val ripple = 0.45f + 0.55f * sin(phase * 3.1f + i * 0.55f)
                        (0.22f + 0.68f * ripple) * envelope
                    }
                    VoiceUiState.THINKING -> {
                        val ripple = 0.5f + 0.5f * sin(phase * 2.6f - i * 0.45f)
                        (0.20f + 0.42f * ripple) * envelope
                    }
                    VoiceUiState.STANDBY -> {
                        val ripple = 0.5f + 0.5f * sin(phase + i * 0.35f)
                        (0.14f + 0.08f * ripple) * envelope
                    }
                }
                val h = (size.height * wave.coerceIn(0.14f, 1f))
                val x = i * barGap + (barGap - barW) / 2f
                val y = (size.height - h) / 2f
                drawRoundRect(
                    color = accent.copy(alpha = if (state == VoiceUiState.STANDBY) 0.38f else 0.85f),
                    topLeft = Offset(x, y),
                    size = Size(barW, h),
                    cornerRadius = CornerRadius(barW / 2f, barW / 2f)
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stateLabel,
            color = accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        if (subtitle.isNotBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = AiraColors.InkSecondary,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp)
            )
        }
    }
}
