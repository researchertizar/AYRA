package com.aira.mobile

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aira.mobile.actions.AiraAccessibilityService
import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.actions.ContactResolver
import com.aira.mobile.actions.InstalledAppInfo
import com.aira.mobile.brain.LocalModelSpec
import com.aira.mobile.brain.ModelCatalog
import com.aira.mobile.brain.ModelDownloader
import com.aira.mobile.hud.OverlayHudService
import com.aira.mobile.memory.ChatEntry
import com.aira.mobile.ui.AiraColors
import com.aira.mobile.ui.AiraIcons
import com.aira.mobile.ui.AiraTheme
import com.aira.mobile.ui.VoiceReactorCore
import com.aira.mobile.ui.VoiceUiState
import com.aira.mobile.ui.airaPressScale
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity(), ComponentCallbacks2 {
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine
    private var autoListenSignal = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        orchestrator = AiraOrchestrator(applicationContext)
        speech = SpeechEngine(applicationContext)

        if (shouldAutoListen(intent)) {
            autoListenSignal.intValue++
        }

        setContent {
            AiraTheme {
                AiraApp(
                    orchestrator = orchestrator,
                    speech = speech,
                    autoListenSignal = autoListenSignal.intValue
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldAutoListen(intent)) {
            autoListenSignal.intValue++
        }
    }

    private fun shouldAutoListen(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false) ||
            intent.action == Intent.ACTION_ASSIST
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            orchestrator.releaseOnMemoryPressure()
        }
    }

    override fun onDestroy() {
        speech.destroy()
        orchestrator.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_AUTO_LISTEN = "aira_auto_listen"
    }
}

private enum class AiraTab(val label: String, val icon: ImageVector) {
    ASSISTANT("AIRA", AiraIcons.Waveform),
    ACTIONS("Actions", AiraIcons.GridActions),
    MODELS("Models", AiraIcons.CpuBrain),
    SYSTEM("System", AiraIcons.ShieldSystem)
}

@Composable
private fun AiraApp(
    orchestrator: AiraOrchestrator,
    speech: SpeechEngine,
    autoListenSignal: Int
) {
    var activeTab by remember { mutableStateOf(AiraTab.ASSISTANT) }
    var quickPromptToRun by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(autoListenSignal) {
        if (autoListenSignal > 0) {
            activeTab = AiraTab.ASSISTANT
        }
    }

    Scaffold(
        containerColor = AiraColors.ObsidianVoid,
        bottomBar = {
            FloatingPillNavBar(
                activeTab = activeTab,
                onSelect = { activeTab = it }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xFF070C16), AiraColors.ObsidianVoid, AiraColors.ObsidianVoid)
                    )
                )
                .statusBarsPadding()
                .padding(innerPadding)
        ) {
            when (activeTab) {
                AiraTab.ASSISTANT -> AssistantScreen(
                    orchestrator = orchestrator,
                    speech = speech,
                    autoListenSignal = autoListenSignal,
                    queuedPrompt = quickPromptToRun,
                    onQueuedPromptConsumed = { quickPromptToRun = null }
                )
                AiraTab.ACTIONS -> ActionsHubScreen(
                    orchestrator = orchestrator,
                    onRunInAssistant = { cmd ->
                        quickPromptToRun = cmd
                        activeTab = AiraTab.ASSISTANT
                    }
                )
                AiraTab.MODELS -> ModelsStudioScreen(orchestrator = orchestrator)
                AiraTab.SYSTEM -> SystemSetupScreen(orchestrator = orchestrator)
            }
        }
    }
}

@Composable
private fun FloatingPillNavBar(
    activeTab: AiraTab,
    onSelect: (AiraTab) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(AiraColors.SlateSurface.copy(alpha = 0.96f))
                .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(26.dp))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            AiraTab.entries.forEach { tab ->
                val selected = tab == activeTab
                val bg = if (selected) AiraColors.ArcCyan.copy(alpha = 0.14f) else Color.Transparent
                val tint = if (selected) AiraColors.ArcCyanBright else AiraColors.InkMuted
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(bg)
                        .airaPressScale(pressedScale = 0.94f) { onSelect(tab) }
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        tint = tint,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = tab.label,
                        color = tint,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantScreen(
    orchestrator: AiraOrchestrator,
    speech: SpeechEngine,
    autoListenSignal: Int,
    queuedPrompt: String?,
    onQueuedPromptConsumed: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val messages = remember {
        mutableStateListOf<ChatEntry>().apply { addAll(orchestrator.database.recentMessages(50)) }
    }

    var input by remember { mutableStateOf("") }
    var voiceState by remember { mutableStateOf(VoiceUiState.STANDBY) }
    var audioLevel by remember { mutableFloatStateOf(0f) }
    var liveTalk by remember { mutableStateOf(false) }
    var subtitle by remember { mutableStateOf("Ready · On-device first") }
    var torchOn by remember { mutableStateOf(orchestrator.executor.isTorchOn) }
    var brainLabel by remember { mutableStateOf(orchestrator.activeBrainLabel()) }

    fun refreshMessages() {
        messages.clear()
        messages.addAll(orchestrator.database.recentMessages(50))
        brainLabel = orchestrator.activeBrainLabel()
        torchOn = orchestrator.executor.isTorchOn
    }

    var pendingAutoRelisten by remember { mutableStateOf(false) }

    fun submitPrompt(text: String, speakOut: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        voiceState = VoiceUiState.THINKING
        subtitle = clean
        scope.launch {
            val outcome = orchestrator.handlePromptDetailed(clean)
            refreshMessages()
            if (speakOut) {
                voiceState = VoiceUiState.SPEAKING
                subtitle = outcome.badge ?: brainLabel
                speech.speak(outcome.reply) {
                    voiceState = VoiceUiState.STANDBY
                    audioLevel = 0f
                    subtitle = "Ready · $brainLabel"
                    if (liveTalk) {
                        pendingAutoRelisten = true
                    }
                }
            } else {
                voiceState = VoiceUiState.STANDBY
                audioLevel = 0f
                subtitle = outcome.badge ?: "Ready · $brainLabel"
            }
        }
    }

    fun startListening() {
        voiceState = VoiceUiState.LISTENING
        subtitle = "Speak now…"
        speech.listenOnce(
            onResult = { heard -> submitPrompt(heard, speakOut = true) },
            onError = { err ->
                voiceState = VoiceUiState.STANDBY
                audioLevel = 0f
                subtitle = err
            },
            onPartial = { partial -> subtitle = partial },
            onRms = { level -> audioLevel = level }
        )
    }

    LaunchedEffect(pendingAutoRelisten) {
        if (pendingAutoRelisten) {
            pendingAutoRelisten = false
            startListening()
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else subtitle = "Microphone access is required for voice."
    }

    fun triggerOrbTap() {
        when (voiceState) {
            VoiceUiState.SPEAKING -> {
                speech.stopSpeaking()
                voiceState = VoiceUiState.STANDBY
                subtitle = "Interrupted · Tap to speak"
            }
            VoiceUiState.LISTENING -> {
                speech.cancelListening()
                voiceState = VoiceUiState.STANDBY
                audioLevel = 0f
                subtitle = "Listening cancelled"
            }
            VoiceUiState.THINKING -> Unit
            VoiceUiState.STANDBY -> {
                val hasMic = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic) startListening() else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    LaunchedEffect(autoListenSignal) {
        if (autoListenSignal > 0 && voiceState == VoiceUiState.STANDBY) {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMic) startListening()
        }
    }

    LaunchedEffect(queuedPrompt) {
        if (!queuedPrompt.isNullOrBlank()) {
            onQueuedPromptConsumed()
            submitPrompt(queuedPrompt, speakOut = false)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp)
    ) {
        // Compact glass header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "AIRA",
                    color = AiraColors.InkPrimary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = brainLabel,
                    color = AiraColors.ArcCyanBright,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // Live Talk toggle pill
            HeaderPill(
                label = if (liveTalk) "Live On" else "Live",
                active = liveTalk,
                activeColor = AiraColors.EmeraldOk
            ) {
                liveTalk = !liveTalk
                if (liveTalk && voiceState == VoiceUiState.STANDBY) triggerOrbTap()
            }
            Spacer(modifier = Modifier.width(6.dp))

            // Floating HUD trigger
            HeaderPill(
                label = "HUD",
                active = false,
                activeColor = AiraColors.ArcCyan
            ) {
                if (Settings.canDrawOverlays(context)) {
                    ContextCompat.startForegroundService(context, Intent(context, OverlayHudService::class.java))
                } else {
                    subtitle = "Enable Display Over Other Apps in the System tab."
                }
            }
            Spacer(modifier = Modifier.width(6.dp))

            // Clear chat icon button
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(AiraColors.SlateElevated)
                    .border(1.dp, AiraColors.GlassBorder, CircleShape)
                    .airaPressScale(0.92f) {
                        orchestrator.database.clearMessages()
                        refreshMessages()
                        subtitle = "Conversation cleared"
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = AiraIcons.Trash,
                    contentDescription = "Clear chat",
                    tint = AiraColors.InkSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        // Voice Reactor Hero
        VoiceReactorCore(
            state = voiceState,
            audioLevel = audioLevel,
            liveMode = liveTalk,
            subtitle = subtitle,
            onTap = { triggerOrbTap() },
            modifier = Modifier.padding(vertical = 4.dp)
        )

        // Quick Action Strip (1-tap live actions)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            QuickCapsule(
                label = if (torchOn) "Torch On" else "Torch",
                icon = AiraIcons.BoltFlash,
                active = torchOn
            ) {
                submitPrompt(if (torchOn) "turn off flashlight" else "turn on flashlight", speakOut = false)
            }
            QuickCapsule("Read Screen", AiraIcons.SparkleEye) {
                submitPrompt("what's on my screen?", speakOut = false)
            }
            QuickCapsule("Vitals", AiraIcons.CpuBrain) {
                submitPrompt("check battery", speakOut = false)
            }
            QuickCapsule("Wi-Fi", AiraIcons.GlobeSearch) {
                submitPrompt("open wifi settings", speakOut = false)
            }
            QuickCapsule("Bluetooth", AiraIcons.Sliders) {
                submitPrompt("open bluetooth settings", speakOut = false)
            }
            QuickCapsule("Timer 5m", AiraIcons.ClockTimer) {
                submitPrompt("set timer for 5 minutes", speakOut = false)
            }
            QuickCapsule("Play/Pause", AiraIcons.PlayPause) {
                submitPrompt("play pause", speakOut = false)
            }
            QuickCapsule("Next", AiraIcons.SkipNext) {
                submitPrompt("next track", speakOut = false)
            }
        }

        // Conversation Stream
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 6.dp)
        ) {
            if (messages.isEmpty()) {
                item {
                    StarterPromptsPanel(onPick = { prompt -> submitPrompt(prompt, speakOut = false) })
                }
            } else {
                items(messages, key = { it.id }) { entry ->
                    MessageBubble(entry)
                }
            }
        }

        // Modern Pill Composer
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 6.dp)
                .clip(RoundedCornerShape(26.dp))
                .background(AiraColors.SlateElevated)
                .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(26.dp))
                .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (input.isEmpty()) {
                    Text(
                        text = "Ask AIRA or give a command…",
                        color = AiraColors.InkMuted,
                        fontSize = 14.sp
                    )
                }
                BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    textStyle = TextStyle(color = AiraColors.InkPrimary, fontSize = 14.sp),
                    singleLine = true,
                    cursorBrush = SolidColor(AiraColors.ArcCyan),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(if (voiceState == VoiceUiState.LISTENING) AiraColors.EmeraldOk else AiraColors.SlateSurface)
                    .border(
                        1.dp,
                        if (voiceState == VoiceUiState.LISTENING) AiraColors.EmeraldOk else AiraColors.GlassHighlight,
                        CircleShape
                    )
                    .airaPressScale(0.92f) { triggerOrbTap() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (voiceState == VoiceUiState.LISTENING) AiraIcons.MicLive else AiraIcons.Mic,
                    contentDescription = "Voice",
                    tint = if (voiceState == VoiceUiState.LISTENING) AiraColors.ObsidianVoid else AiraColors.ArcCyanBright,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(if (input.isNotBlank()) AiraColors.ArcCyan else AiraColors.SlateSurface)
                    .airaPressScale(0.92f, enabled = input.isNotBlank()) {
                        val text = input
                        input = ""
                        submitPrompt(text, speakOut = false)
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = AiraIcons.Send,
                    contentDescription = "Send",
                    tint = if (input.isNotBlank()) AiraColors.ObsidianVoid else AiraColors.InkMuted,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun HeaderPill(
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
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            color = if (active) activeColor else AiraColors.InkSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun QuickCapsule(
    label: String,
    icon: ImageVector,
    active: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(if (active) AiraColors.ArcCyan.copy(alpha = 0.16f) else AiraColors.SlateSurface)
            .border(1.dp, if (active) AiraColors.ArcCyan else AiraColors.GlassBorder, RoundedCornerShape(99.dp))
            .airaPressScale(0.94f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) AiraColors.ArcCyanBright else AiraColors.InkSecondary,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            color = if (active) AiraColors.ArcCyanBright else AiraColors.InkPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun StarterPromptsPanel(onPick: (String) -> Unit) {
    val starters = listOf(
        "Turn on flashlight and open camera",
        "Check battery and RAM",
        "Set alarm for 7:30 am named Wake up",
        "Remember that my bike parking is B2",
        "Open Wi-Fi settings",
        "What's on my screen?"
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(AiraColors.SlateSurface)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Try instant actions offline",
            color = AiraColors.InkPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "Tap any prompt to run it now, or speak naturally with the orb above.",
            color = AiraColors.InkSecondary,
            fontSize = 12.sp
        )
        Spacer(modifier = Modifier.height(2.dp))
        starters.forEach { sample ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AiraColors.SlateElevated)
                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(12.dp))
                    .airaPressScale(0.97f) { onPick(sample) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = AiraIcons.BoltFlash,
                    contentDescription = null,
                    tint = AiraColors.ArcCyan,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(sample, color = AiraColors.InkPrimary, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun MessageBubble(entry: ChatEntry) {
    val isUser = entry.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(
                    RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 18.dp
                    )
                )
                .background(if (isUser) Color(0xFF0E2B42) else AiraColors.SlateSurface)
                .border(
                    1.dp,
                    if (isUser) AiraColors.ArcCyan.copy(alpha = 0.45f) else AiraColors.GlassBorder,
                    RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 18.dp
                    )
                )
                .padding(horizontal = 13.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (!isUser && !entry.badge.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(AiraColors.ArcCyan.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = entry.badge,
                        color = AiraColors.ArcCyanBright,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Text(
                text = entry.text,
                color = AiraColors.InkPrimary,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
        }
    }
}

@Composable
private fun ActionsHubScreen(
    orchestrator: AiraOrchestrator,
    onRunInAssistant: (String) -> Unit
) {
    val context = LocalContext.current
    var contactTarget by remember { mutableStateOf("") }
    var messageDraft by remember { mutableStateOf("") }
    var noteInput by remember { mutableStateOf("") }
    var memoryNotes by remember { mutableStateOf(orchestrator.database.listMemoryNotes(10)) }
    var appFilter by remember { mutableStateOf("") }
    var allApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var hasContacts by remember { mutableStateOf(ContactResolver.hasPermission(context)) }

    val contactsPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasContacts = granted
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val loaded = orchestrator.executor.listInstalledApps()
            withContext(Dispatchers.Main) { allApps = loaded }
        }
    }

    val filteredApps = remember(appFilter, allApps) {
        val needle = appFilter.trim().lowercase()
        if (needle.isEmpty()) allApps.take(18)
        else allApps.filter { it.label.lowercase().contains(needle) || it.packageName.lowercase().contains(needle) }.take(24)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 10.dp, bottom = 14.dp)
    ) {
        item {
            Text("Actions & Capabilities", color = AiraColors.InkPrimary, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            Text("Every action runs locally on your phone with zero wait time.", color = AiraColors.InkSecondary, fontSize = 12.sp)
        }

        // Device & Hardware Controls
        item {
            SectionCard(title = "Device & Hardware") {
                ActionGridRow(
                    left = { ActionTile("Flashlight On", AiraIcons.BoltFlash) { onRunInAssistant("turn on flashlight") } },
                    right = { ActionTile("Flashlight Off", AiraIcons.Close) { onRunInAssistant("turn off flashlight") } }
                )
                ActionGridRow(
                    left = { ActionTile("Wi-Fi Panel", AiraIcons.GlobeSearch) { onRunInAssistant("open wifi settings") } },
                    right = { ActionTile("Bluetooth", AiraIcons.Sliders) { onRunInAssistant("open bluetooth settings") } }
                )
                ActionGridRow(
                    left = { ActionTile("Camera", AiraIcons.SparkleEye) { onRunInAssistant("open camera") } },
                    right = { ActionTile("Screenshot", AiraIcons.LayersHud) { onRunInAssistant("take a screenshot") } }
                )
                ActionGridRow(
                    left = { ActionTile("Volume Up", AiraIcons.VolumeUp) { onRunInAssistant("volume up") } },
                    right = { ActionTile("Battery & RAM", AiraIcons.CpuBrain) { onRunInAssistant("check battery") } }
                )
            }
        }

        // Screen Intelligence
        item {
            SectionCard(title = "Screen Intelligence (Offline)") {
                ActionGridRow(
                    left = { ActionTile("Read Screen", AiraIcons.SparkleEye) { onRunInAssistant("what's on my screen?") } },
                    right = { ActionTile("Notifications", AiraIcons.LayersHud) { onRunInAssistant("show notifications") } }
                )
                ActionGridRow(
                    left = { ActionTile("Scroll Down", AiraIcons.Download) { onRunInAssistant("scroll down") } },
                    right = { ActionTile("Go Home", AiraIcons.GridActions) { onRunInAssistant("go home") } }
                )
            }
        }

        // Calls, WhatsApp & Contacts
        item {
            SectionCard(title = "Calls, WhatsApp & Contacts") {
                if (!hasContacts) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(AiraColors.AmberCaution.copy(alpha = 0.12f))
                            .border(1.dp, AiraColors.AmberCaution.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Grant Contacts to call or message names like \"Mom\" or \"Rahul\".",
                            color = AiraColors.AmberCaution,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        HeaderPill("Allow", active = true, activeColor = AiraColors.AmberCaution) {
                            contactsPermLauncher.launch(Manifest.permission.READ_CONTACTS)
                        }
                    }
                }
                OutlinedTextField(
                    value = contactTarget,
                    onValueChange = { contactTarget = it },
                    placeholder = { Text("Contact name or number (e.g. Mom)", fontSize = 13.sp) },
                    singleLine = true,
                    colors = airaFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = messageDraft,
                    onValueChange = { messageDraft = it },
                    placeholder = { Text("Message (for WhatsApp / SMS)", fontSize = 13.sp) },
                    singleLine = true,
                    colors = airaFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionTile("Call", AiraIcons.PhoneCall, Modifier.weight(1f)) {
                        if (contactTarget.isNotBlank()) onRunInAssistant("call ${contactTarget.trim()}")
                    }
                    ActionTile("WhatsApp", AiraIcons.ChatBubble, Modifier.weight(1f)) {
                        if (contactTarget.isNotBlank() && messageDraft.isNotBlank()) {
                            onRunInAssistant("whatsapp ${contactTarget.trim()} saying ${messageDraft.trim()}")
                        }
                    }
                }
            }
        }

        // Media, Timers & Memory
        item {
            SectionCard(title = "Media, Timers & Local Memory") {
                ActionGridRow(
                    left = { ActionTile("Play / Pause", AiraIcons.PlayPause) { onRunInAssistant("play pause") } },
                    right = { ActionTile("Next Track", AiraIcons.SkipNext) { onRunInAssistant("next track") } }
                )
                ActionGridRow(
                    left = { ActionTile("5 Min Timer", AiraIcons.ClockTimer) { onRunInAssistant("set timer for 5 minutes") } },
                    right = { ActionTile("10 Min Timer", AiraIcons.ClockTimer) { onRunInAssistant("set timer for 10 minutes") } }
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = noteInput,
                        onValueChange = { noteInput = it },
                        placeholder = { Text("Save a personal note…", fontSize = 13.sp) },
                        singleLine = true,
                        colors = airaFieldColors(),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (noteInput.isNotBlank()) {
                                orchestrator.database.addMemoryNote(noteInput.trim())
                                noteInput = ""
                                memoryNotes = orchestrator.database.listMemoryNotes(10)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                    ) {
                        Text("Save", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (memoryNotes.isNotEmpty()) {
                    memoryNotes.forEach { note ->
                        Text("• $note", color = AiraColors.InkSecondary, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            orchestrator.database.clearMemoryNotes()
                            memoryNotes = emptyList()
                        }
                    ) {
                        Text("Clear Notes", fontSize = 12.sp)
                    }
                }
            }
        }

        // Installed Apps Quick-Launch
        item {
            SectionCard(title = "Installed Apps (${allApps.size})") {
                OutlinedTextField(
                    value = appFilter,
                    onValueChange = { appFilter = it },
                    placeholder = { Text("Filter installed apps…", fontSize = 13.sp) },
                    singleLine = true,
                    colors = airaFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                val rows = filteredApps.chunked(2)
                rows.forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        pair.forEach { app ->
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(AiraColors.SlateElevated)
                                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(12.dp))
                                    .airaPressScale(0.96f) { onRunInAssistant("open ${app.label}") }
                                    .padding(horizontal = 11.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = app.label,
                                    color = AiraColors.InkPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(AiraColors.SlateSurface)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text(
            text = title,
            color = AiraColors.ArcCyanBright,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        content()
    }
}

@Composable
private fun ActionGridRow(left: @Composable () -> Unit, right: @Composable () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(modifier = Modifier.weight(1f)) { left() }
        Box(modifier = Modifier.weight(1f)) { right() }
    }
}

@Composable
private fun ActionTile(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(AiraColors.SlateElevated)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(12.dp))
            .airaPressScale(0.95f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = label, tint = AiraColors.ArcCyan, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(label, color = AiraColors.InkPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ModelsStudioScreen(orchestrator: AiraOrchestrator) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val am = remember { context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }
    val memInfo = remember { ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }
    val totalRamGb = (memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
    val availRamGb = remember { memInfo.availMem / (1024.0 * 1024.0 * 1024.0) }
    val freeStorageGb = remember { ModelDownloader.freeStorageBytes(orchestrator.llm.modelsDir()) / (1024.0 * 1024.0 * 1024.0) }
    val recommended = remember { ModelCatalog.recommendedModelForRamGb(totalRamGb) }

    var installed by remember { mutableStateOf(orchestrator.installedModels()) }
    var selectedFile by remember { mutableStateOf(orchestrator.permissions.selectedModelFile) }
    var statusMsg by remember { mutableStateOf("All 4 models below download directly in-app with no login.") }
    var downloadingSpec by remember { mutableStateOf<LocalModelSpec?>(null) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    var downloadMeta by remember { mutableStateOf("") }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var benchmarkResult by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var benchmarkingFile by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            statusMsg = "Importing local .task file…"
            scope.launch(Dispatchers.IO) {
                try {
                    val dest = File(orchestrator.llm.modelsDir(), "custom-${System.currentTimeMillis()}.task")
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        dest.outputStream().use { out -> inp.copyTo(out) }
                    }
                    withContext(Dispatchers.Main) {
                        installed = orchestrator.installedModels()
                        orchestrator.permissions.selectedModelFile = dest.name
                        selectedFile = dest.name
                        statusMsg = "Imported & selected ${dest.name}."
                    }
                } catch (exc: Throwable) {
                    withContext(Dispatchers.Main) {
                        statusMsg = "Import failed: ${exc.message}"
                    }
                }
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
        contentPadding = PaddingValues(top = 10.dp, bottom = 14.dp)
    ) {
        item {
            Text("Models Studio", color = AiraColors.InkPrimary, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            Text(statusMsg, color = AiraColors.InkSecondary, fontSize = 12.sp)
        }

        // Hardware Telemetry Card
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(AiraColors.SlateSurface)
                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(18.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TelemetryStat("RAM Total", "$totalRamGb GB")
                    TelemetryStat("RAM Free", String.format(Locale.getDefault(), "%.1f GB", availRamGb))
                    TelemetryStat("Storage Free", String.format(Locale.getDefault(), "%.1f GB", freeStorageGb))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (orchestrator.llm.isLoaded) "Loaded: ${orchestrator.llm.activeModelName}" else "Standby: 0 MB LLM RAM",
                        color = if (orchestrator.llm.isLoaded) AiraColors.EmeraldOk else AiraColors.InkSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    HeaderPill("Free RAM", active = orchestrator.llm.isLoaded, activeColor = AiraColors.ArcCyan) {
                        orchestrator.unloadLlm()
                        statusMsg = "Released LLM weights from memory."
                    }
                }
            }
        }

        // Active resumable download banner
        if (downloadingSpec != null) {
            item {
                val active = downloadingSpec!!
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0C2035))
                        .border(1.dp, AiraColors.ArcCyan, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Downloading ${active.displayName}", color = AiraColors.ArcCyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    LinearProgressIndicator(
                        progress = { downloadProgress },
                        color = AiraColors.ArcCyan,
                        trackColor = AiraColors.SlateElevated,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(downloadMeta, color = AiraColors.InkSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        HeaderPill("Pause", active = false, activeColor = AiraColors.AmberCaution) {
                            downloadJob?.cancel()
                            downloadingSpec = null
                            statusMsg = "Paused — tap Resume anytime to continue where it left off."
                        }
                    }
                }
            }
        }

        // 4 Verified Open-Access LiteRT Models
        items(ModelCatalog.ALL, key = { it.id }) { spec ->
            val dest = remember(spec.fileName) { File(orchestrator.llm.modelsDir(), spec.fileName) }
            val isInstalled = installed.any { it.name == spec.fileName }
            val isSelected = isInstalled && (selectedFile == spec.fileName || (selectedFile.isBlank() && installed.firstOrNull()?.name == spec.fileName))
            val partBytes = ModelDownloader.partialFileFor(dest).let { if (it.exists()) it.length() else 0L }
            val isRec = spec.id == recommended.id
            val isThisDownloading = downloadingSpec?.id == spec.id

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(AiraColors.SlateSurface)
                    .border(
                        1.dp,
                        when {
                            isSelected -> AiraColors.EmeraldOk
                            isRec -> AiraColors.ArcCyan.copy(alpha = 0.7f)
                            else -> AiraColors.GlassBorder
                        },
                        RoundedCornerShape(18.dp)
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = spec.displayName,
                        color = AiraColors.InkPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background((if (isSelected) AiraColors.EmeraldOk else AiraColors.ArcCyan).copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (isSelected) "ACTIVE" else spec.tierBadge,
                            color = if (isSelected) AiraColors.EmeraldOk else AiraColors.ArcCyanBright,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Text(
                    text = "${spec.approxSizeMb} MB · Min ${spec.ramMinGb} GB RAM · Direct open-access download",
                    color = AiraColors.InkMuted,
                    fontSize = 11.sp
                )
                Text(spec.description, color = AiraColors.InkSecondary, fontSize = 13.sp)

                benchmarkResult[spec.fileName]?.let { bench ->
                    Text(bench, color = AiraColors.EmeraldOk, fontSize = 11.sp)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!isInstalled) {
                        Button(
                            enabled = downloadingSpec == null,
                            onClick = {
                                downloadingSpec = spec
                                downloadProgress = 0f
                                downloadMeta = if (partBytes > 0L) "Resuming from ${partBytes / (1024 * 1024)} MB…" else "Connecting…"
                                downloadJob = scope.launch(Dispatchers.IO) {
                                    try {
                                        ModelDownloader.download(
                                            url = spec.directDownloadUrl,
                                            destFile = dest,
                                            expectedSizeMb = spec.approxSizeMb
                                        ) { prog ->
                                            val doneMb = prog.downloadedBytes / (1024 * 1024)
                                            val totalMb = prog.totalBytes / (1024 * 1024)
                                            val speedTxt = String.format(Locale.getDefault(), "%.1f MB/s", prog.speedMbps)
                                            scope.launch(Dispatchers.Main) {
                                                downloadProgress = prog.progress
                                                downloadMeta = "$doneMb / $totalMb MB · $speedTxt"
                                            }
                                        }
                                        withContext(Dispatchers.Main) {
                                            installed = orchestrator.installedModels()
                                            orchestrator.permissions.selectedModelFile = dest.name
                                            selectedFile = dest.name
                                            downloadingSpec = null
                                            statusMsg = "Ready offline: ${spec.displayName}"
                                        }
                                    } catch (_: CancellationException) {
                                        // Keep .part file so user can resume seamlessly
                                    } catch (exc: Throwable) {
                                        withContext(Dispatchers.Main) {
                                            downloadingSpec = null
                                            statusMsg = "Download error: ${exc.message ?: exc.javaClass.simpleName}"
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                        ) {
                            Icon(AiraIcons.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = when {
                                    isThisDownloading -> "Downloading…"
                                    partBytes > 0L -> "Resume (${partBytes / (1024 * 1024)} MB)"
                                    else -> "Download ${spec.approxSizeMb} MB"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        Button(
                            onClick = {
                                orchestrator.permissions.selectedModelFile = spec.fileName
                                selectedFile = spec.fileName
                                statusMsg = "Active model set to ${spec.displayName}."
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isSelected) AiraColors.EmeraldOk.copy(alpha = 0.2f) else AiraColors.ArcCyan,
                                contentColor = if (isSelected) AiraColors.EmeraldOk else AiraColors.ObsidianVoid
                            )
                        ) {
                            Text(if (isSelected) "Active ✓" else "Use Model", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            enabled = benchmarkingFile == null,
                            onClick = {
                                benchmarkingFile = spec.fileName
                                statusMsg = "Running benchmark on ${spec.displayName}…"
                                scope.launch {
                                    try {
                                        val res = orchestrator.llm.benchmarkModel(dest)
                                        benchmarkResult = benchmarkResult + (spec.fileName to res)
                                        statusMsg = "Benchmark complete."
                                    } catch (exc: Throwable) {
                                        statusMsg = "Benchmark failed: ${exc.message}"
                                    } finally {
                                        benchmarkingFile = null
                                    }
                                }
                            }
                        ) {
                            Text(if (benchmarkingFile == spec.fileName) "Testing…" else "Test Speed", fontSize = 12.sp)
                        }
                        HeaderPill("Delete", active = false, activeColor = AiraColors.CoralAlert) {
                            orchestrator.unloadLlm()
                            dest.delete()
                            installed = orchestrator.installedModels()
                            if (selectedFile == spec.fileName) {
                                selectedFile = ""
                                orchestrator.permissions.selectedModelFile = ""
                            }
                            statusMsg = "Deleted ${spec.displayName}."
                        }
                    }
                }
            }
        }

        // Import Custom Local .task
        item {
            SectionCard(title = "Advanced: Import Local .task File") {
                Text(
                    "Already downloaded Gemma 3n E2B or another LiteRT .task file? Import it into private app storage here.",
                    color = AiraColors.InkSecondary,
                    fontSize = 12.sp
                )
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                    Icon(AiraIcons.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Import .task File", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun TelemetryStat(label: String, value: String) {
    Column {
        Text(label, color = AiraColors.InkMuted, fontSize = 10.sp)
        Text(value, color = AiraColors.InkPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

private fun openSettingsSafely(context: Context, intent: Intent) {
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(context, "Open Settings manually on this device.", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun SystemSetupScreen(orchestrator: AiraOrchestrator) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val hasMic = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val hasContacts = remember(refreshTick) { ContactResolver.hasPermission(context) }
    val ignoringBattery = remember(refreshTick) {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
    }
    val hasOverlay = remember(refreshTick) { Settings.canDrawOverlays(context) }
    val hasA11y = remember(refreshTick) { AiraAccessibilityService.instance != null }
    val isDefaultAssistant = remember(refreshTick) {
        Settings.Secure.getString(context.contentResolver, "assistant").orEmpty().contains(context.packageName)
    }
    var standbyOn by remember(refreshTick) { mutableStateOf(WakeWordService.isRunning) }

    val coreReadyCount = listOf(hasMic, ignoringBattery, hasOverlay, hasA11y, isDefaultAssistant).count { it }

    val permStates = remember {
        AiraPermission.entries.associateWith { mutableStateOf(orchestrator.permissions.isGranted(it)) }
    }
    var provider by remember { mutableStateOf(orchestrator.permissions.cloudProvider) }
    var model by remember { mutableStateOf(orchestrator.permissions.cloudModel) }
    var apiKey by remember { mutableStateOf(orchestrator.permissions.cloudApiKey) }
    var savedNote by remember { mutableStateOf("") }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refreshTick++ }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshTick++
        if (granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val contactsPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refreshTick++ }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
        contentPadding = PaddingValues(top = 10.dp, bottom = 14.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("System & Privacy", color = AiraColors.InkPrimary, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("$coreReadyCount of 5 core Realme capabilities ready", color = AiraColors.ArcCyanBright, fontSize = 12.sp)
                }
                HeaderPill("Refresh", active = false, activeColor = AiraColors.ArcCyan) { refreshTick++ }
            }
        }

        // Silent Standby & Quick Tile tip
        item {
            SectionCard(title = "Quick Summon (Zero-Beep)") {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Silent Standby Notification", color = AiraColors.InkPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("Zero background chimes. Instant Speak button from any app.", color = AiraColors.InkSecondary, fontSize = 12.sp)
                    }
                    Switch(
                        checked = standbyOn,
                        colors = airaSwitchColors(),
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                if (!hasMic) {
                                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                                    return@Switch
                                }
                                ContextCompat.startForegroundService(context, Intent(context, WakeWordService::class.java))
                                standbyOn = true
                                orchestrator.permissions.wakeWordEnabled = true
                            } else {
                                context.stopService(Intent(context, WakeWordService::class.java))
                                standbyOn = false
                                orchestrator.permissions.wakeWordEnabled = false
                            }
                        }
                    )
                }
                Text(
                    "Tip: Pull down your Realme Quick Settings shade → Edit → drag the AIRA tile in for one-tap voice anywhere.",
                    color = AiraColors.InkMuted,
                    fontSize = 11.sp
                )
            }
        }

        // Android OS Readiness Checklist
        item {
            SectionCard(title = "Realme Android 16 Setup") {
                SetupRow("Microphone", "Required for voice commands", hasMic, if (hasMic) "Ready" else "Grant") {
                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                }
                SetupRow("Contacts (Optional)", "Enables \"Call Mom\" & \"WhatsApp Rahul\"", hasContacts, if (hasContacts) "Ready" else "Allow") {
                    contactsPerm.launch(Manifest.permission.READ_CONTACTS)
                }
                SetupRow("Display Over Apps", "Powers the floating glass HUD", hasOverlay, "Open") {
                    openSettingsSafely(
                        context,
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).setData(Uri.parse("package:${context.packageName}"))
                    )
                }
                SetupRow("Screen Control", "Tap, scroll, type & offline screen reading", hasA11y, "Open") {
                    openSettingsSafely(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                SetupRow("Battery Unrestricted", "Stops Realme UI from killing AIRA", ignoringBattery, "Open") {
                    openSettingsSafely(
                        context,
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:${context.packageName}"))
                    )
                }
                SetupRow("Default Assistant", "Lets Power-button gesture launch AIRA", isDefaultAssistant, "Open") {
                    openSettingsSafely(context, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                }
                SetupRow("Restricted Settings", "Android 16: App Info → ⋮ → Allow restricted settings", hasA11y, "App Info") {
                    openSettingsSafely(
                        context,
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:${context.packageName}"))
                    )
                }
            }
        }

        // Revocable App-Level Permissions
        item {
            SectionCard(title = "App-Level Permissions (Revocable)") {
                AiraPermission.entries.forEach { perm ->
                    val state = permStates.getValue(perm)
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(perm.title, color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text(perm.description, color = AiraColors.InkSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = state.value,
                            colors = airaSwitchColors(),
                            onCheckedChange = { enabled ->
                                state.value = enabled
                                orchestrator.permissions.setGranted(perm, enabled)
                            }
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        orchestrator.permissions.revokeAll()
                        permStates.values.forEach { it.value = false }
                    }
                ) {
                    Text("Revoke All Permissions", color = AiraColors.CoralAlert, fontSize = 12.sp)
                }
            }
        }

        // Encrypted Optional Cloud Brain
        item {
            SectionCard(title = "Optional Cloud Brain (Encrypted)") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeaderPill("OpenRouter", active = provider == "openrouter", activeColor = AiraColors.ArcCyan) {
                        provider = "openrouter"
                        if (model.startsWith("gemini")) model = "openai/gpt-4o-mini"
                    }
                    HeaderPill("Gemini", active = provider == "gemini", activeColor = AiraColors.ArcCyan) {
                        provider = "gemini"
                        if (model.contains("/")) model = "gemini-2.5-flash"
                    }
                }
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model ID") },
                    singleLine = true,
                    colors = airaFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key (AES-256 encrypted)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = airaFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            orchestrator.permissions.cloudProvider = provider
                            orchestrator.permissions.cloudModel = model.trim()
                            orchestrator.permissions.cloudApiKey = apiKey.trim()
                            savedNote = "Saved encrypted."
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                    ) {
                        Text("Save", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (savedNote.isNotEmpty()) Text(savedNote, color = AiraColors.EmeraldOk, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun SetupRow(
    title: String,
    desc: String,
    active: Boolean,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AiraColors.SlateElevated)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (active) AiraColors.EmeraldOk else AiraColors.AmberCaution)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(desc, color = AiraColors.InkSecondary, fontSize = 11.sp)
        }
        Spacer(modifier = Modifier.width(8.dp))
        HeaderPill(buttonLabel, active = active, activeColor = AiraColors.EmeraldOk, onClick = onClick)
    }
}

@Composable
private fun airaFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AiraColors.ArcCyan,
    unfocusedBorderColor = AiraColors.GlassBorder,
    focusedTextColor = AiraColors.InkPrimary,
    unfocusedTextColor = AiraColors.InkPrimary,
    cursorColor = AiraColors.ArcCyan
)

@Composable
private fun airaSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = AiraColors.ObsidianVoid,
    checkedTrackColor = AiraColors.ArcCyan,
    uncheckedThumbColor = AiraColors.InkSecondary,
    uncheckedTrackColor = AiraColors.SlateElevated
)
