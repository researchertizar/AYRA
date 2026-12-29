package com.aira.mobile.hud

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.AiraRuntime
import com.aira.mobile.MainActivity
import com.aira.mobile.ui.AiraColors
import com.aira.mobile.ui.AiraIcons
import com.aira.mobile.ui.AiraTheme
import com.aira.mobile.ui.VoiceReactorCore
import com.aira.mobile.ui.VoiceUiState
import com.aira.mobile.ui.airaPressScale
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/**
 * Translucent Siri / Gemini Live / JARVIS holographic floating sheet that summons
 * over ANY app from Power-button Assist, Quick Settings tile, notification, or "Hey AIRA".
 * Works cleanly even without Display Over Other Apps permission.
 */
class AssistHudActivity : ComponentActivity() {
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine
    private var pendingVoiceCallback: ((String) -> Unit)? = null
    private var pendingVoiceError: ((String) -> Unit)? = null

    private val systemVoiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val top = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (top.isNotEmpty()) pendingVoiceCallback?.invoke(top)
            else pendingVoiceError?.invoke("No speech detected — tap the orb to retry.")
        } else {
            pendingVoiceError?.invoke("Voice input cancelled.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        orchestrator = AiraRuntime.orchestrator(this)
        speech = SpeechEngine(this).apply {
            attachContext(this@AssistHudActivity)
            systemRecognizerLauncher = { intent -> systemVoiceLauncher.launch(intent) }
        }

        setContent {
            AiraTheme {
                AssistHudScreen(
                    orchestrator = orchestrator,
                    speech = speech,
                    onRegisterVoiceResult = { ok, err ->
                        pendingVoiceCallback = ok
                        pendingVoiceError = err
                    },
                    onOpenFullApp = {
                        startActivity(
                            Intent(this@AssistHudActivity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                        finish()
                    },
                    onDismiss = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        speech.attachContext(this)
        WakeWordService.sendAction(this, WakeWordService.ACTION_PAUSE_WAKE)
    }

    override fun onStop() {
        if (orchestrator.permissions.wakeWordEnabled) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_RESUME_WAKE)
        }
        super.onStop()
    }

    override fun onDestroy() {
        speech.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WAKE_TRIGGERED = "aira_wake_triggered"
    }
}

@Composable
private fun AssistHudScreen(
    orchestrator: AiraOrchestrator,
    speech: SpeechEngine,
    onRegisterVoiceResult: (onOk: (String) -> Unit, onErr: (String) -> Unit) -> Unit,
    onOpenFullApp: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var voiceState by remember { mutableStateOf(VoiceUiState.STANDBY) }
    var audioLevel by remember { mutableFloatStateOf(0f) }
    var liveTalk by remember { mutableStateOf(false) }
    var pendingAutoRelisten by remember { mutableStateOf(false) }
    var statusLabel by remember { mutableStateOf("Listening…") }
    var userLine by remember { mutableStateOf("") }
    var assistantLine by remember { mutableStateOf("Say a command or ask anything…") }
    var badge by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }

    fun submit(text: String, speakOut: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        userLine = clean
        voiceState = VoiceUiState.THINKING
        statusLabel = "Thinking…"
        badge = null
        scope.launch {
            val outcome = orchestrator.handlePromptDetailed(clean)
            assistantLine = outcome.reply
            badge = outcome.badge
            if (speakOut) {
                voiceState = VoiceUiState.SPEAKING
                statusLabel = outcome.badge ?: "Speaking"
                speech.speak(outcome.reply) {
                    voiceState = VoiceUiState.STANDBY
                    audioLevel = 0f
                    statusLabel = "Ready"
                    if (liveTalk) pendingAutoRelisten = true
                }
            } else {
                voiceState = VoiceUiState.STANDBY
                audioLevel = 0f
                statusLabel = outcome.badge ?: "Ready"
            }
        }
    }

    fun startListen() {
        val onOk: (String) -> Unit = { heard -> submit(heard, speakOut = true) }
        val onErr: (String) -> Unit = { err ->
            voiceState = VoiceUiState.STANDBY
            audioLevel = 0f
            statusLabel = "Ready"
            assistantLine = err
        }
        onRegisterVoiceResult(onOk, onErr)
        voiceState = VoiceUiState.LISTENING
        statusLabel = "Listening…"
        speech.listenOnce(
            onResult = onOk,
            onError = onErr,
            onPartial = { partial -> userLine = partial },
            onRms = { level -> audioLevel = level }
        )
    }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListen() else assistantLine = "Grant Microphone permission to talk with AIRA."
    }

    LaunchedEffect(pendingAutoRelisten) {
        if (pendingAutoRelisten) {
            pendingAutoRelisten = false
            startListen()
        }
    }

    LaunchedEffect(Unit) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) startListen() else micPerm.launch(Manifest.permission.RECORD_AUDIO)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Tap-outside dismiss backdrop
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )

        // Siri / JARVIS luminous perimeter edge aura
        SiriEdgeGlow(
            active = voiceState == VoiceUiState.LISTENING || voiceState == VoiceUiState.SPEAKING,
            thinking = voiceState == VoiceUiState.THINKING,
            audioLevel = audioLevel
        )

        // Floating glass bottom sheet (IME-aware!)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 10.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xF5080D16))
                .border(1.2.dp, AiraColors.ArcCyan.copy(alpha = 0.5f), RoundedCornerShape(28.dp))
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Drag handle
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color.White.copy(alpha = 0.2f))
            )

            // Header row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("AIRA", color = AiraColors.InkPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text(statusLabel, color = AiraColors.ArcCyanBright, fontSize = 11.sp)
                }
                HudChip(
                    label = if (liveTalk) "Live On" else "Live",
                    active = liveTalk,
                    activeColor = AiraColors.EmeraldOk
                ) {
                    liveTalk = !liveTalk
                    if (liveTalk && voiceState == VoiceUiState.STANDBY) startListen()
                }
                Spacer(modifier = Modifier.width(6.dp))
                HudChip("Full App", active = false, activeColor = AiraColors.ArcCyan, onClick = onOpenFullApp)
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(AiraColors.SlateElevated)
                        .airaPressScale(0.9f, onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(AiraIcons.Close, contentDescription = "Close", tint = AiraColors.InkSecondary, modifier = Modifier.size(14.dp))
                }
            }

            // Compact reactive orb + transcript
            VoiceReactorCore(
                state = voiceState,
                audioLevel = audioLevel,
                liveMode = liveTalk,
                subtitle = userLine,
                onTap = {
                    when (voiceState) {
                        VoiceUiState.SPEAKING -> {
                            speech.stopSpeaking()
                            voiceState = VoiceUiState.STANDBY
                            statusLabel = "Interrupted"
                        }
                        VoiceUiState.LISTENING -> {
                            speech.cancelListening()
                            voiceState = VoiceUiState.STANDBY
                            statusLabel = "Ready"
                        }
                        VoiceUiState.THINKING -> Unit
                        VoiceUiState.STANDBY -> startListen()
                    }
                }
            )

            // Response card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(AiraColors.SlateSurface)
                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(16.dp))
                    .padding(horizontal = 13.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!badge.isNullOrBlank()) {
                    Text(
                        text = badge!!,
                        color = AiraColors.EmeraldOk,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = assistantLine,
                    color = AiraColors.InkPrimary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Quick inline action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudChip("Read Screen", active = false, activeColor = AiraColors.ArcCyan) {
                    submit("what's on my screen?", speakOut = true)
                }
                HudChip("Torch", active = orchestrator.executor.isTorchOn, activeColor = AiraColors.ArcCyan) {
                    val on = !orchestrator.executor.isTorchOn
                    submit(if (on) "turn on flashlight" else "turn off flashlight", speakOut = true)
                }
                HudChip("Listen", active = voiceState == VoiceUiState.LISTENING, activeColor = AiraColors.ArcCyanBright) {
                    startListen()
                }
            }

            // Inline text composer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(AiraColors.SlateElevated)
                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(22.dp))
                    .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (draft.isEmpty()) {
                        Text("Type instead…", color = AiraColors.InkMuted, fontSize = 13.sp)
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        textStyle = TextStyle(color = AiraColors.InkPrimary, fontSize = 13.sp),
                        singleLine = true,
                        cursorBrush = SolidColor(AiraColors.ArcCyan),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(if (draft.isNotBlank()) AiraColors.ArcCyan else AiraColors.SlateSurface)
                        .airaPressScale(0.92f, enabled = draft.isNotBlank()) {
                            val txt = draft
                            draft = ""
                            submit(txt, speakOut = false)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        AiraIcons.Send,
                        contentDescription = "Send",
                        tint = if (draft.isNotBlank()) AiraColors.ObsidianVoid else AiraColors.InkMuted,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SiriEdgeGlow(active: Boolean, thinking: Boolean, audioLevel: Float) {
    val inf = rememberInfiniteTransition(label = "edge_glow")
    val angle by inf.animateFloat(
        initialValue = 0f,
        targetValue = 6.28318f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (thinking) 1800 else 3800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "edge_angle"
    )
    Canvas(modifier = Modifier.fillMaxSize()) {
        val alpha = when {
            active -> 0.52f + audioLevel * 0.35f
            thinking -> 0.45f
            else -> 0.22f
        }
        val strokeW = if (active) 10f + audioLevel * 8f else 6f
        val start = Offset(
            size.width * (0.5f + 0.5f * cos(angle)),
            size.height * (0.5f + 0.5f * sin(angle))
        )
        val end = Offset(size.width - start.x, size.height - start.y)
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(
                    AiraColors.ArcCyanBright.copy(alpha = alpha),
                    AiraColors.PlasmaIndigo.copy(alpha = alpha * 0.9f),
                    AiraColors.EmeraldOk.copy(alpha = alpha * 0.65f),
                    AiraColors.ArcCyan.copy(alpha = alpha)
                ),
                start = start,
                end = end
            ),
            cornerRadius = CornerRadius(48f, 48f),
            style = Stroke(width = strokeW)
        )
    }
}

@Composable
private fun HudChip(
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(if (active) activeColor.copy(alpha = 0.16f) else AiraColors.SlateElevated)
            .border(1.dp, if (active) activeColor.copy(alpha = 0.65f) else AiraColors.GlassBorder, RoundedCornerShape(99.dp))
            .airaPressScale(0.94f, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = if (active) activeColor else AiraColors.InkSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
