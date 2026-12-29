package com.aira.mobile.hud

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.AiraRuntime
import com.aira.mobile.MainActivity
import com.aira.mobile.core.ExecutionStatus
import com.aira.mobile.ui.AiraColors
import com.aira.mobile.ui.AiraIcons
import com.aira.mobile.ui.AiraTheme
import com.aira.mobile.ui.airaPressScale
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Windowless, transparent lockscreen & Assist holographic HUD point.
 * Wakes the display directly over the lockscreen on "Hey AIRA" / "Hey AYRA" / "AIRAaaa"
 * with zero rectangular window or bottom-sheet chrome.
 */
class AssistHudActivity : ComponentActivity() {
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine
    private val autoFinishHandler = Handler(Looper.getMainLooper())
    private var pendingVoiceCallback: ((String) -> Unit)? = null
    private var pendingVoiceError: ((String) -> Unit)? = null
    private var retriggerSignal = mutableIntStateOf(0)
    private var latestInlineCommand = mutableStateOf("")
    private var latestWakeTriggered = mutableStateOf(false)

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

        // Turn screen on & appear directly over lockscreen for hands-free screen-off wake!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        orchestrator = AiraRuntime.orchestrator(this)
        speech = SpeechEngine(this).apply {
            attachContext(this@AssistHudActivity)
            systemRecognizerLauncher = { intent -> systemVoiceLauncher.launch(intent) }
        }

        latestWakeTriggered.value = intent?.getBooleanExtra(EXTRA_WAKE_TRIGGERED, false) == true
        latestInlineCommand.value = intent?.getStringExtra(EXTRA_INLINE_COMMAND)?.trim().orEmpty()

        setContent {
            AiraTheme {
                WindowlessAssistHudScreen(
                    orchestrator = orchestrator,
                    speech = speech,
                    wakeTriggered = latestWakeTriggered.value,
                    inlineCommand = latestInlineCommand.value,
                    retriggerSignal = retriggerSignal.intValue,
                    onRegisterVoiceResult = { ok, err ->
                        pendingVoiceCallback = ok
                        pendingVoiceError = err
                    },
                    onRequestUnlockForApp = {
                        try {
                            val km = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km?.isKeyguardLocked == true) {
                                km.requestDismissKeyguard(this@AssistHudActivity, null)
                            }
                        } catch (_: Exception) {}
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        latestWakeTriggered.value = intent.getBooleanExtra(EXTRA_WAKE_TRIGGERED, false)
        latestInlineCommand.value = intent.getStringExtra(EXTRA_INLINE_COMMAND)?.trim().orEmpty()
        retriggerSignal.intValue++
    }

    override fun onResume() {
        super.onResume()
        speech.attachContext(this)
    }

    override fun onStop() {
        autoFinishHandler.removeCallbacksAndMessages(null)
        val shouldResume = try {
            orchestrator.permissions.wakeWordEnabled
        } catch (_: Exception) { false }
        AiraRuntime.audioArbitrator.releaseForegroundCommand(shouldResumeWake = shouldResume)
        if (shouldResume) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_RESUME_WAKE)
        }
        super.onStop()
    }

    override fun onDestroy() {
        autoFinishHandler.removeCallbacksAndMessages(null)
        speech.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_WAKE_TRIGGERED = "aira_wake_triggered"
        const val EXTRA_INLINE_COMMAND = "aira_inline_command"
    }
}

@Composable
private fun WindowlessAssistHudScreen(
    orchestrator: AiraOrchestrator,
    speech: SpeechEngine,
    wakeTriggered: Boolean,
    inlineCommand: String,
    retriggerSignal: Int,
    onRegisterVoiceResult: (onOk: (String) -> Unit, onErr: (String) -> Unit) -> Unit,
    onRequestUnlockForApp: () -> Unit,
    onOpenFullApp: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var orbMode by remember { mutableStateOf(HolographicHudOrbView.MODE_LISTENING) }
    var audioLevel by remember { mutableFloatStateOf(0f) }
    var liveTalk by remember { mutableStateOf(false) }
    var showComposer by remember { mutableStateOf(false) }
    var pendingAutoRelisten by remember { mutableStateOf(false) }
    var caption by remember { mutableStateOf("Listening…") }
    var subCaption by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    var dismissNonce by remember { mutableStateOf(0) }
    var dismissHoldMs by remember { mutableStateOf(3_200L) }
    var didFollowUp by remember { mutableStateOf(false) }
    var pendingFollowUpListen by remember { mutableStateOf(false) }
    var pendingListenNow by remember { mutableStateOf(false) }
    var pendingInlineRun by remember { mutableStateOf<String?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    fun submit(text: String, speakOut: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        activeJob?.cancel()
        speech.stopSpeaking()
        subCaption = clean
        caption = "Thinking…"
        orbMode = HolographicHudOrbView.MODE_THINKING
        audioLevel = 0.35f
        val allowFollowUp = orchestrator.permissions.conversationalFollowUp &&
            !clean.lowercase().matches(Regex(".*\\b(?:stop|thanks|thank you|bye|goodbye|cancel|never mind|nevermind)\\b.*"))
        activeJob = scope.launch {
            val outcome = orchestrator.handlePromptDetailed(clean, isVoiceInitiated = speakOut)
            if (outcome.launchesExternalUi ||
                outcome.badge?.startsWith("APP") == true ||
                outcome.badge?.startsWith("SETTINGS") == true ||
                outcome.badge?.startsWith("YOUTUBE") == true ||
                outcome.badge?.startsWith("MAPS") == true
            ) {
                onRequestUnlockForApp()
            }
            val needsConfirmListen = outcome.status == ExecutionStatus.NEEDS_CONFIRMATION
            val shouldFollowUp = needsConfirmListen || (allowFollowUp && !outcome.launchesExternalUi)
            caption = outcome.reply
            subCaption = outcome.badge.orEmpty()
            if (speakOut) {
                orbMode = HolographicHudOrbView.MODE_SPEAKING
                audioLevel = 0.55f
                speech.speakWithBargeIn(
                    rawText = outcome.reply,
                    onStopOnly = {
                        orbMode = HolographicHudOrbView.MODE_STANDBY
                        audioLevel = 0f
                        caption = "Paused."
                        if (wakeTriggered && !showComposer) {
                            dismissHoldMs = 2_200L
                            dismissNonce++
                        }
                    },
                    onInterruptedListen = {
                        didFollowUp = false
                        pendingListenNow = true
                    },
                    onInlineCommand = { cmd ->
                        didFollowUp = false
                        pendingInlineRun = cmd
                    },
                    onDone = {
                        orbMode = HolographicHudOrbView.MODE_STANDBY
                        audioLevel = 0f
                        if (liveTalk) {
                            pendingAutoRelisten = true
                        } else if ((wakeTriggered || needsConfirmListen) && shouldFollowUp && (needsConfirmListen || !didFollowUp) && !showComposer) {
                            didFollowUp = !needsConfirmListen
                            pendingFollowUpListen = true
                        } else if ((wakeTriggered || outcome.launchesExternalUi) && !showComposer) {
                            dismissHoldMs = if (outcome.launchesExternalUi) 1_200L else 2_800L
                            dismissNonce++
                        }
                    }
                )
            } else {
                orbMode = HolographicHudOrbView.MODE_STANDBY
                audioLevel = 0f
            }
        }
    }

    LaunchedEffect(pendingInlineRun) {
        val cmd = pendingInlineRun
        if (!cmd.isNullOrBlank()) {
            pendingInlineRun = null
            submit(cmd, speakOut = true)
        }
    }

    fun startListen(isFollowUp: Boolean = false) {
        val onOk: (String) -> Unit = { heard -> submit(heard, speakOut = true) }
        val onErr: (String) -> Unit = { err ->
            orbMode = HolographicHudOrbView.MODE_STANDBY
            audioLevel = 0f
            caption = err
            if (wakeTriggered && !liveTalk && !showComposer) {
                dismissNonce++
            }
        }
        onRegisterVoiceResult(onOk, onErr)
        orbMode = HolographicHudOrbView.MODE_LISTENING
        caption = if (isFollowUp) "Anything else?" else "Listening…"
        speech.listenOnce(
            onResult = onOk,
            onError = onErr,
            onPartial = { partial -> caption = partial },
            onRms = { level -> audioLevel = level },
            onSilentTimeout = if (isFollowUp) { { onDismiss() } } else null
        )
    }

    LaunchedEffect(pendingFollowUpListen) {
        if (pendingFollowUpListen) {
            pendingFollowUpListen = false
            delay(280L)
            startListen(isFollowUp = true)
        }
    }

    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListen() else caption = "Grant Microphone permission first."
    }

    LaunchedEffect(dismissNonce) {
        if (dismissNonce > 0) {
            delay(dismissHoldMs)
            if (!liveTalk && !showComposer && orbMode == HolographicHudOrbView.MODE_STANDBY) {
                onDismiss()
            }
        }
    }

    LaunchedEffect(pendingListenNow) {
        if (pendingListenNow) {
            pendingListenNow = false
            startListen(isFollowUp = false)
        }
    }

    LaunchedEffect(pendingAutoRelisten) {
        if (pendingAutoRelisten) {
            pendingAutoRelisten = false
            delay(280L)
            startListen()
        }
    }

    LaunchedEffect(retriggerSignal) {
        didFollowUp = false
        if (inlineCommand.length >= 2) {
            submit(inlineCommand, speakOut = true)
            return@LaunchedEffect
        }
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) startListen() else micPerm.launch(Manifest.permission.RECORD_AUDIO)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0x18040812),
                        Color(0x30040812),
                        Color(0xAA030710)
                    )
                )
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        // Subtle ambient bottom radial aura (no rectangular window!)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val active = orbMode == HolographicHudOrbView.MODE_LISTENING || orbMode == HolographicHudOrbView.MODE_SPEAKING
            val alpha = if (active) 0.28f + audioLevel * 0.22f else 0.14f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(AiraColors.ArcCyan.copy(alpha = alpha), Color.Transparent),
                    center = Offset(size.width / 2f, size.height * 0.80f),
                    radius = size.width * 0.85f
                ),
                center = Offset(size.width / 2f, size.height * 0.80f),
                radius = size.width * 0.85f
            )
            // Hairline translucent screen-edge halo
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(
                        AiraColors.ArcCyanBright.copy(alpha = if (active) 0.40f else 0.12f),
                        Color.Transparent,
                        AiraColors.ArcCyan.copy(alpha = if (active) 0.50f else 0.16f)
                    )
                ),
                style = Stroke(width = if (active) 6f else 3f)
            )
        }

        // Pure windowless floating holographic HUD point + floating borderless caption
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 24.dp, vertical = 22.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (subCaption.isNotBlank()) {
                Text(
                    text = subCaption,
                    color = AiraColors.ArcCyanBright,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(shadow = Shadow(Color.Black, Offset(0f, 2f), 10f))
                )
            }

            Text(
                text = caption,
                color = AiraColors.InkPrimary,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(shadow = Shadow(Color.Black, Offset(0f, 3f), 14f)),
                modifier = Modifier.padding(horizontal = 12.dp)
            )

            Box(
                modifier = Modifier
                    .size(196.dp)
                    .airaPressScale(0.92f) {
                        when (orbMode) {
                            HolographicHudOrbView.MODE_SPEAKING -> {
                                speech.stopSpeaking()
                                orbMode = HolographicHudOrbView.MODE_STANDBY
                                caption = "Interrupted"
                            }
                            HolographicHudOrbView.MODE_LISTENING -> {
                                speech.cancelListening()
                                orbMode = HolographicHudOrbView.MODE_STANDBY
                                caption = "Tap to speak"
                            }
                            HolographicHudOrbView.MODE_THINKING -> Unit
                            else -> startListen()
                        }
                    },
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

            // Optional floating text bar ONLY when user taps the tiny Keyboard icon
            AnimatedVisibility(visible = showComposer, enter = fadeIn(), exit = fadeOut()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0xB80A111D))
                        .border(1.dp, AiraColors.ArcCyan.copy(alpha = 0.45f), RoundedCornerShape(99.dp))
                        .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (draft.isEmpty()) {
                            Text("Type a command…", color = AiraColors.InkMuted, fontSize = 13.sp)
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
                            .background(if (draft.isNotBlank()) AiraColors.ArcCyan else Color.Transparent)
                            .airaPressScale(0.9f, enabled = draft.isNotBlank()) {
                                val txt = draft
                                draft = ""
                                submit(txt, speakOut = true)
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

            // Whisper-light minimal floating controls beneath the orb
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MinimalHudGlyph(
                    label = if (liveTalk) "Live •" else "Live",
                    active = liveTalk,
                    activeColor = AiraColors.EmeraldOk
                ) {
                    liveTalk = !liveTalk
                    if (liveTalk && orbMode == HolographicHudOrbView.MODE_STANDBY) startListen()
                }
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(if (showComposer) AiraColors.ArcCyan.copy(alpha = 0.2f) else Color(0x550B1220))
                        .airaPressScale(0.9f) { showComposer = !showComposer },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        AiraIcons.Keyboard,
                        contentDescription = "Keyboard",
                        tint = if (showComposer) AiraColors.ArcCyanBright else AiraColors.InkSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                MinimalHudGlyph("App", active = false, activeColor = AiraColors.ArcCyan, onClick = onOpenFullApp)
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(Color(0x550B1220))
                        .airaPressScale(0.9f, onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(AiraIcons.Close, contentDescription = "Close", tint = AiraColors.InkSecondary, modifier = Modifier.size(14.dp))
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}

@Composable
private fun MinimalHudGlyph(
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(if (active) activeColor.copy(alpha = 0.20f) else Color(0x550B1220))
            .border(1.dp, if (active) activeColor.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.14f), RoundedCornerShape(99.dp))
            .airaPressScale(0.92f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            color = if (active) activeColor else AiraColors.InkPrimary.copy(alpha = 0.85f),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
