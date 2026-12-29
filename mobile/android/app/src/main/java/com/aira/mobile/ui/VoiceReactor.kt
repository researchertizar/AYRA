package com.aira.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.aira.mobile.hud.HolographicHudOrbView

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
    val orbMode = when (state) {
        VoiceUiState.LISTENING -> HolographicHudOrbView.MODE_LISTENING
        VoiceUiState.THINKING -> HolographicHudOrbView.MODE_THINKING
        VoiceUiState.SPEAKING -> HolographicHudOrbView.MODE_SPEAKING
        VoiceUiState.STANDBY -> HolographicHudOrbView.MODE_STANDBY
    }

    val accent = when (state) {
        VoiceUiState.LISTENING -> AiraColors.ArcCyanBright
        VoiceUiState.THINKING -> AiraColors.PlasmaIndigo
        VoiceUiState.SPEAKING -> AiraColors.EmeraldOk
        VoiceUiState.STANDBY -> if (liveMode) AiraColors.ArcCyan else AiraColors.ArcCyan.copy(alpha = 0.85f)
    }

    val stateLabel = when (state) {
        VoiceUiState.LISTENING -> "Listening…"
        VoiceUiState.THINKING -> "Reasoning…"
        VoiceUiState.SPEAKING -> "Speaking · Tap to interrupt"
        VoiceUiState.STANDBY -> if (liveMode) "Live Talk ready · Tap orb" else "Say \"Hey AIRA\" or tap orb"
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(210.dp)
                .airaPressScale(pressedScale = 0.94f, onClick = onTap),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx -> HolographicHudOrbView(ctx) },
                update = { view ->
                    view.setMode(orbMode)
                    view.setAmplitude(audioLevel)
                },
                modifier = Modifier.fillMaxSize()
            )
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
