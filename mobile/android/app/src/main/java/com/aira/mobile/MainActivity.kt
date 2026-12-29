package com.aira.mobile

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.platform.LocalDensity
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
import com.aira.mobile.brain.IntelligenceGateway
import com.aira.mobile.brain.ModelCatalog
import com.aira.mobile.brain.ModelDownloader
import com.aira.mobile.brain.ModelTransferManager
import com.aira.mobile.brain.TransferState
import com.aira.mobile.core.ExecutionStatus
import com.aira.mobile.hud.AssistHudActivity
import com.aira.mobile.memory.ChatEntry
import com.aira.mobile.security.OwnerDeviceAuthenticator
import com.aira.mobile.ui.AiraColors
import com.aira.mobile.ui.AiraIcons
import com.aira.mobile.ui.AiraTheme
import com.aira.mobile.ui.AutomationsAndMemoryScreen
import com.aira.mobile.ui.HistoryAndLogsScreen
import com.aira.mobile.ui.PendingApprovalBanner
import com.aira.mobile.ui.ProactiveSuggestionsStrip
import com.aira.mobile.ui.VoiceReactorCore
import com.aira.mobile.ui.VoiceUiState
import com.aira.mobile.ui.airaPressScale
import com.aira.mobile.voice.NeuralVoiceManager
import com.aira.mobile.voice.NeuralVoiceState
import com.aira.mobile.voice.OfflineVoiceState
import com.aira.mobile.voice.SpeakerModelState
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakePhraseEngine
import com.aira.mobile.voice.WakeTemplateStore
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity(), ComponentCallbacks2 {
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var transfers: ModelTransferManager
    private lateinit var speech: SpeechEngine
    private var autoListenSignal = mutableIntStateOf(0)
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
            else pendingVoiceError?.invoke("No speech detected — tap the mic to try again.")
        } else {
            pendingVoiceError?.invoke("Voice input cancelled.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        orchestrator = AiraRuntime.orchestrator(this)
        transfers = AiraRuntime.transfers(this)
        speech = SpeechEngine(this).apply {
            attachContext(this@MainActivity)
            systemRecognizerLauncher = { intent -> systemVoiceLauncher.launch(intent) }
        }
        // Warm singleton Neural TTS + system TTS fallback + optional local LLM right on app launch
        AiraRuntime.voiceOut(this)
        AiraRuntime.neuralVoice(this).ensureVoicePackAsync()
        orchestrator.resolvePreferredModel()?.let { model ->
            orchestrator.llm.prewarmModelAsync(model)
        }
        if (orchestrator.permissions.wakeWordEnabled) {
            AiraRuntime.offlineSpeech(this).ensureVoicePackAsync()
            WakeWordService.ensureRunningIfEnabled(this, "app_launch")
        }

        if (shouldAutoListen(intent)) {
            autoListenSignal.intValue++
        }

        setContent {
            AiraTheme {
                AiraApp(
                    orchestrator = orchestrator,
                    transfers = transfers,
                    speech = speech,
                    autoListenSignal = autoListenSignal.intValue,
                    onRegisterVoiceResult = { ok, err ->
                        pendingVoiceCallback = ok
                        pendingVoiceError = err
                    },
                    onOpenHud = {
                        startActivity(
                            Intent(this@MainActivity, AssistHudActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        speech.attachContext(this)
    }

    override fun onStop() {
        val shouldResume = try {
            orchestrator.permissions.wakeWordEnabled
        } catch (_: Exception) { false }
        AiraRuntime.audioArbitrator.releaseForegroundCommand(shouldResumeWake = shouldResume)
        if (shouldResume) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_RESUME_WAKE)
        }
        super.onStop()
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
        super.onDestroy()
    }

    companion object {
        const val EXTRA_AUTO_LISTEN = "aira_auto_listen"
    }
}

private enum class AiraTab(val label: String, val icon: ImageVector) {
    AIRA("AYRA", AiraIcons.Waveform),
    AUTO("Auto", AiraIcons.ClockTimer),
    BRAIN("Brain", AiraIcons.CpuBrain),
    LOGS("Logs", AiraIcons.HistoryLog),
    CONTROL("Control", AiraIcons.ShieldSystem)
}

@Composable
private fun AiraApp(
    orchestrator: AiraOrchestrator,
    transfers: ModelTransferManager,
    speech: SpeechEngine,
    autoListenSignal: Int,
    onRegisterVoiceResult: (onOk: (String) -> Unit, onErr: (String) -> Unit) -> Unit,
    onOpenHud: () -> Unit
) {
    var activeTab by remember { mutableStateOf(AiraTab.AIRA) }
    val density = LocalDensity.current
    val isImeVisible = WindowInsets.ime.getBottom(density) > 0

    LaunchedEffect(autoListenSignal) {
        if (autoListenSignal > 0) activeTab = AiraTab.AIRA
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF070C16), AiraColors.ObsidianVoid, AiraColors.ObsidianVoid)
                )
            )
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
    ) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeTab) {
                AiraTab.AIRA -> ChatHomeScreen(
                    orchestrator = orchestrator,
                    speech = speech,
                    isImeVisible = isImeVisible,
                    autoListenSignal = autoListenSignal,
                    onRegisterVoiceResult = onRegisterVoiceResult,
                    onOpenBrain = { activeTab = AiraTab.BRAIN },
                    onOpenHud = onOpenHud
                )
                AiraTab.AUTO -> AutomationsAndMemoryScreen(
                    orchestrator = orchestrator
                )
                AiraTab.BRAIN -> BrainStudioScreen(
                    orchestrator = orchestrator,
                    transfers = transfers
                )
                AiraTab.LOGS -> HistoryAndLogsScreen(
                    orchestrator = orchestrator
                )
                AiraTab.CONTROL -> ControlCenterScreen(
                    orchestrator = orchestrator,
                    onOpenHud = onOpenHud
                )
            }
        }

        // Hide bottom navigation bar when the keyboard is open so composer sits flush above IME
        if (!isImeVisible) {
            FloatingPillNavBar(
                activeTab = activeTab,
                onSelect = { activeTab = it }
            )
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
            .padding(horizontal = 20.dp, vertical = 10.dp),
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
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(bg)
                        .airaPressScale(pressedScale = 0.94f) { onSelect(tab) }
                        .padding(vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(tab.icon, contentDescription = tab.label, tint = tint, modifier = Modifier.size(17.dp))
                    Text(
                        text = tab.label,
                        color = tint,
                        fontSize = 10.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatHomeScreen(
    orchestrator: AiraOrchestrator,
    speech: SpeechEngine,
    isImeVisible: Boolean,
    autoListenSignal: Int,
    onRegisterVoiceResult: (onOk: (String) -> Unit, onErr: (String) -> Unit) -> Unit,
    onOpenBrain: () -> Unit,
    onOpenHud: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val msgVersion by orchestrator.messageVersion.collectAsState()
    val pendingApproval by orchestrator.pendingApprovalFlow.collectAsState()
    var suggestionTick by remember { mutableIntStateOf(0) }
    val suggestions = remember(msgVersion, suggestionTick) { orchestrator.activeProactiveSuggestions() }
    val messages = remember {
        mutableStateListOf<ChatEntry>().apply { addAll(orchestrator.database.recentMessages(60)) }
    }

    var input by remember { mutableStateOf("") }
    var voiceState by remember { mutableStateOf(VoiceUiState.STANDBY) }
    var audioLevel by remember { mutableFloatStateOf(0f) }
    var liveTalk by remember { mutableStateOf(false) }
    var pendingAutoRelisten by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Ready") }
    var showQuickDrawer by remember { mutableStateOf(false) }
    var appFilter by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var torchOn by remember { mutableStateOf(orchestrator.executor.isTorchOn) }
    var brainLabel by remember { mutableStateOf(orchestrator.activeBrainLabel()) }
    var activePromptJob by remember { mutableStateOf<Job?>(null) }
    var pendingBargeInListen by remember { mutableStateOf(false) }
    var pendingInlineCmd by remember { mutableStateOf<String?>(null) }

    fun syncHistory() {
        messages.clear()
        messages.addAll(orchestrator.database.recentMessages(60))
        brainLabel = orchestrator.activeBrainLabel()
        torchOn = orchestrator.executor.isTorchOn
    }

    LaunchedEffect(msgVersion) {
        syncHistory()
    }

    LaunchedEffect(showQuickDrawer) {
        if (showQuickDrawer && installedApps.isEmpty()) {
            withContext(Dispatchers.IO) {
                val apps = orchestrator.executor.listInstalledApps()
                withContext(Dispatchers.Main) { installedApps = apps }
            }
        }
    }

    fun submitPrompt(text: String, speakOut: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        activePromptJob?.cancel()
        speech.stopSpeaking()
        showQuickDrawer = false
        voiceState = VoiceUiState.THINKING
        statusText = "Thinking…"
        activePromptJob = scope.launch {
            val outcome = orchestrator.handlePromptDetailed(clean, isVoiceInitiated = speakOut)
            syncHistory()
            val needsConfirmListen = outcome.status == ExecutionStatus.NEEDS_CONFIRMATION
            if (speakOut) {
                voiceState = VoiceUiState.SPEAKING
                statusText = outcome.badge ?: "Speaking"
                speech.speakWithBargeIn(
                    rawText = outcome.reply,
                    onStopOnly = {
                        voiceState = VoiceUiState.STANDBY
                        audioLevel = 0f
                        statusText = "Paused"
                    },
                    onInterruptedListen = {
                        pendingBargeInListen = true
                    },
                    onInlineCommand = { cmd ->
                        pendingInlineCmd = cmd
                    },
                    onDone = {
                        voiceState = VoiceUiState.STANDBY
                        audioLevel = 0f
                        statusText = if (needsConfirmListen) "Awaiting Confirm" else "Ready"
                        if (liveTalk || needsConfirmListen) pendingAutoRelisten = true
                    }
                )
            } else {
                voiceState = VoiceUiState.STANDBY
                audioLevel = 0f
                statusText = outcome.badge ?: "Ready"
            }
        }
    }

    LaunchedEffect(pendingInlineCmd) {
        val cmd = pendingInlineCmd
        if (!cmd.isNullOrBlank()) {
            pendingInlineCmd = null
            submitPrompt(cmd, speakOut = true)
        }
    }

    fun startListening() {
        val onOk: (String) -> Unit = { heard -> submitPrompt(heard, speakOut = true) }
        val onErr: (String) -> Unit = { err ->
            voiceState = VoiceUiState.STANDBY
            audioLevel = 0f
            statusText = err
        }
        onRegisterVoiceResult(onOk, onErr)
        voiceState = VoiceUiState.LISTENING
        statusText = "Listening…"
        speech.listenOnce(
            onResult = onOk,
            onError = onErr,
            onPartial = { partial -> statusText = partial },
            onRms = { level -> audioLevel = level }
        )
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else statusText = "Grant Microphone permission first."
    }

    fun onMicTap() {
        when (voiceState) {
            VoiceUiState.SPEAKING -> {
                speech.stopSpeaking()
                voiceState = VoiceUiState.STANDBY
                statusText = "Interrupted"
            }
            VoiceUiState.LISTENING -> {
                speech.cancelListening()
                voiceState = VoiceUiState.STANDBY
                audioLevel = 0f
                statusText = "Ready"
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

    LaunchedEffect(pendingBargeInListen) {
        if (pendingBargeInListen) {
            pendingBargeInListen = false
            startListening()
        }
    }

    LaunchedEffect(pendingAutoRelisten) {
        if (pendingAutoRelisten) {
            pendingAutoRelisten = false
            startListening()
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

    LaunchedEffect(messages.size, isImeVisible) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp)
    ) {
        // Slim 50.dp Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("AYRA", color = AiraColors.InkPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.width(8.dp))
            HeaderPill(
                label = brainLabel,
                active = brainLabel != "Local Engine",
                activeColor = AiraColors.ArcCyan,
                onClick = onOpenBrain
            )
            Spacer(modifier = Modifier.weight(1f))
            HeaderPill(
                label = if (liveTalk) "Live On" else "Live",
                active = liveTalk,
                activeColor = AiraColors.EmeraldOk
            ) {
                liveTalk = !liveTalk
                if (liveTalk && voiceState == VoiceUiState.STANDBY) onMicTap()
            }
            Spacer(modifier = Modifier.width(6.dp))
            HeaderPill("HUD", active = false, activeColor = AiraColors.ArcCyan, onClick = onOpenHud)
            if (messages.isNotEmpty()) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(AiraColors.SlateElevated)
                        .border(1.dp, AiraColors.GlassBorder, CircleShape)
                        .airaPressScale(0.92f) {
                            orchestrator.clearChatHistory()
                            syncHistory()
                            statusText = "Ready"
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(AiraIcons.Trash, contentDescription = "Clear", tint = AiraColors.InkSecondary, modifier = Modifier.size(15.dp))
                }
            }
        }

        // Active 30s R2/R3 Owner Confirmation Sheet + Non-intrusive Proactive Suggestions
        pendingApproval?.let { pending ->
            PendingApprovalBanner(
                pending = pending,
                onApprove = {
                    orchestrator.approvePendingFromUi()
                    syncHistory()
                },
                onCancel = {
                    orchestrator.cancelPendingFromUi()
                    statusText = "Cancelled"
                }
            )
        }
        if (!isImeVisible) {
            ProactiveSuggestionsStrip(
                suggestions = suggestions,
                onRunPrompt = { p -> submitPrompt(p, speakOut = false) },
                onDismiss = { k ->
                    orchestrator.database.dismissSuggestion(k)
                    suggestionTick++
                }
            )
        }

        // Inline sleek voice status strip when chatting or keyboard is open
        val showFullHero = messages.isEmpty() && !isImeVisible
        if (!showFullHero) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(AiraColors.SlateSurface)
                    .border(
                        1.dp,
                        if (voiceState == VoiceUiState.LISTENING) AiraColors.ArcCyan else AiraColors.GlassBorder,
                        RoundedCornerShape(14.dp)
                    )
                    .airaPressScale(0.98f) { onMicTap() }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(
                            when (voiceState) {
                                VoiceUiState.LISTENING -> AiraColors.ArcCyanBright
                                VoiceUiState.THINKING -> AiraColors.PlasmaIndigo
                                VoiceUiState.SPEAKING -> AiraColors.EmeraldOk
                                VoiceUiState.STANDBY -> AiraColors.InkMuted
                            }
                        )
                )
                Spacer(modifier = Modifier.width(9.dp))
                Text(
                    text = statusText,
                    color = if (voiceState == VoiceUiState.STANDBY) AiraColors.InkSecondary else AiraColors.InkPrimary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (voiceState == VoiceUiState.LISTENING) AiraIcons.MicLive else AiraIcons.Mic,
                    contentDescription = "Voice",
                    tint = AiraColors.ArcCyanBright,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        // Conversation Stream OR Full Welcome Orb
        if (showFullHero) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                VoiceReactorCore(
                    state = voiceState,
                    audioLevel = audioLevel,
                    liveMode = liveTalk,
                    subtitle = statusText,
                    onTap = { onMicTap() }
                )
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StarterCard("Flashlight + Camera", AiraIcons.BoltFlash, Modifier.weight(1f)) {
                        submitPrompt("turn on flashlight and open camera", speakOut = false)
                    }
                    StarterCard("Read my screen", AiraIcons.SparkleEye, Modifier.weight(1f)) {
                        submitPrompt("what's on my screen?", speakOut = false)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    StarterCard("Battery & RAM", AiraIcons.CpuBrain, Modifier.weight(1f)) {
                        submitPrompt("check battery and ram", speakOut = false)
                    }
                    StarterCard("Wi-Fi settings", AiraIcons.GlobeSearch, Modifier.weight(1f)) {
                        submitPrompt("open wifi settings", speakOut = false)
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 6.dp)
            ) {
                items(messages, key = { it.id }) { entry ->
                    MessageBubble(entry)
                }
            }
        }

        // Expandable '+' Quick Actions Drawer
        AnimatedVisibility(
            visible = showQuickDrawer && !isImeVisible,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(AiraColors.SlateSurface)
                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(18.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuickTile(if (torchOn) "Torch On" else "Torch", AiraIcons.BoltFlash, Modifier.weight(1f)) {
                        submitPrompt(if (torchOn) "turn off flashlight" else "turn on flashlight", speakOut = false)
                    }
                    QuickTile("Read Screen", AiraIcons.SparkleEye, Modifier.weight(1f)) {
                        submitPrompt("what's on my screen?", speakOut = false)
                    }
                    QuickTile("Camera", AiraIcons.LayersHud, Modifier.weight(1f)) {
                        submitPrompt("open camera", speakOut = false)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuickTile("Wi-Fi", AiraIcons.GlobeSearch, Modifier.weight(1f)) {
                        submitPrompt("open wifi settings", speakOut = false)
                    }
                    QuickTile("Bluetooth", AiraIcons.Sliders, Modifier.weight(1f)) {
                        submitPrompt("open bluetooth settings", speakOut = false)
                    }
                    QuickTile("Timer 5m", AiraIcons.ClockTimer, Modifier.weight(1f)) {
                        submitPrompt("set timer for 5 minutes", speakOut = false)
                    }
                }
                OutlinedTextField(
                    value = appFilter,
                    onValueChange = { appFilter = it },
                    placeholder = { Text("Search installed apps to launch…", fontSize = 12.sp) },
                    singleLine = true,
                    colors = airaFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                val hits = remember(appFilter, installedApps) {
                    val needle = appFilter.trim().lowercase()
                    if (needle.isEmpty()) installedApps.take(6)
                    else installedApps.filter { it.label.lowercase().contains(needle) }.take(6)
                }
                hits.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        row.forEach { app ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(AiraColors.SlateElevated)
                                    .airaPressScale(0.95f) {
                                        appFilter = ""
                                        submitPrompt("open ${app.label}", speakOut = false)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(app.label, color = AiraColors.InkPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        repeat(3 - row.size) { Spacer(modifier = Modifier.weight(1f)) }
                    }
                }
            }
        }

        // Clean Multi-Line Pill Composer (always visible right above keyboard!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = if (isImeVisible) 8.dp else 2.dp)
                .clip(RoundedCornerShape(26.dp))
                .background(AiraColors.SlateElevated)
                .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(26.dp))
                .padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (showQuickDrawer) AiraColors.ArcCyan.copy(alpha = 0.2f) else AiraColors.SlateSurface)
                    .airaPressScale(0.92f) { showQuickDrawer = !showQuickDrawer },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (showQuickDrawer) "×" else "+",
                    color = AiraColors.ArcCyanBright,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 8.dp)
            ) {
                if (input.isEmpty()) {
                    Text("Message AIRA…", color = AiraColors.InkMuted, fontSize = 14.sp)
                }
                BasicTextField(
                    value = input,
                    onValueChange = { input = it },
                    textStyle = TextStyle(color = AiraColors.InkPrimary, fontSize = 14.sp, lineHeight = 20.sp),
                    maxLines = 4,
                    cursorBrush = SolidColor(AiraColors.ArcCyan),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            val hasText = input.isNotBlank()
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            hasText -> AiraColors.ArcCyan
                            voiceState == VoiceUiState.LISTENING -> AiraColors.EmeraldOk
                            else -> AiraColors.ArcCyan.copy(alpha = 0.16f)
                        }
                    )
                    .airaPressScale(0.92f) {
                        if (hasText) {
                            val txt = input
                            input = ""
                            submitPrompt(txt, speakOut = false)
                        } else {
                            onMicTap()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when {
                        hasText -> AiraIcons.Send
                        voiceState == VoiceUiState.LISTENING -> AiraIcons.MicLive
                        else -> AiraIcons.Mic
                    },
                    contentDescription = if (hasText) "Send" else "Voice",
                    tint = if (hasText || voiceState == VoiceUiState.LISTENING) AiraColors.ObsidianVoid else AiraColors.ArcCyanBright,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun StarterCard(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(AiraColors.SlateSurface)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(16.dp))
            .airaPressScale(0.96f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(icon, contentDescription = null, tint = AiraColors.ArcCyan, modifier = Modifier.size(17.dp))
        Text(label, color = AiraColors.InkPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun QuickTile(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(AiraColors.SlateElevated)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(12.dp))
            .airaPressScale(0.94f, onClick = onClick)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(icon, contentDescription = label, tint = AiraColors.ArcCyan, modifier = Modifier.size(16.dp))
        Text(label, color = AiraColors.InkPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun BrainStudioScreen(
    orchestrator: AiraOrchestrator,
    transfers: ModelTransferManager
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val transferState by transfers.state.collectAsState()
    val am = remember { context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }
    val memInfo = remember { ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }
    val totalRamGb = (memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
    val availRamGb = remember { memInfo.availMem / (1024.0 * 1024.0 * 1024.0) }
    val freeStorageGb = remember { ModelDownloader.freeStorageBytes(orchestrator.llm.modelsDir()) / (1024.0 * 1024.0 * 1024.0) }
    val recommended = remember { ModelCatalog.recommendedModelForRamGb(totalRamGb) }

    var installed by remember { mutableStateOf(orchestrator.installedModels()) }
    var selectedFile by remember { mutableStateOf(orchestrator.permissions.selectedModelFile) }
    var benchNote by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var benchFile by remember { mutableStateOf<String?>(null) }

    var showCloud by remember { mutableStateOf(false) }
    var provider by remember { mutableStateOf(orchestrator.permissions.cloudProvider) }
    var modelId by remember { mutableStateOf(orchestrator.permissions.cloudModel) }
    var apiKey by remember { mutableStateOf(orchestrator.permissions.cloudApiKey) }
    var cloudSaved by remember { mutableStateOf("") }

    LaunchedEffect(transferState) {
        if (transferState is TransferState.Success) {
            installed = orchestrator.installedModels()
            selectedFile = orchestrator.permissions.selectedModelFile
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            transfers.importModelUri(uri) { name ->
                orchestrator.permissions.selectedModelFile = name
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 14.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Brain & Models", color = AiraColors.InkPrimary, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("On-device LiteRT (.task) · Runs 100% offline", color = AiraColors.InkSecondary, fontSize = 12.sp)
                }
                HeaderPill("Import", active = false, activeColor = AiraColors.ArcCyan) {
                    picker.launch(arrayOf("*/*"))
                }
            }
        }

        // Persistent transfer banner (Import OR Download — survives tab switching!)
        when (val st = transferState) {
            is TransferState.Active -> item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0C2035))
                        .border(1.dp, AiraColors.ArcCyan, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(st.label, color = AiraColors.ArcCyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    if (st.progress > 0f) {
                        LinearProgressIndicator(
                            progress = { st.progress },
                            color = AiraColors.ArcCyan,
                            trackColor = AiraColors.SlateElevated,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(
                            color = AiraColors.ArcCyan,
                            trackColor = AiraColors.SlateElevated,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(st.detail, color = AiraColors.InkSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        HeaderPill(if (st.isImport) "Cancel" else "Pause", active = false, activeColor = AiraColors.AmberCaution) {
                            transfers.pauseOrCancel()
                        }
                    }
                }
            }
            is TransferState.Success -> item {
                BannerRow(st.message, AiraColors.EmeraldOk) { transfers.clearBanner() }
            }
            is TransferState.Error -> item {
                BannerRow(st.message, AiraColors.CoralAlert) { transfers.clearBanner() }
            }
            TransferState.Idle -> Unit
        }

        // Hardware telemetry + Free RAM
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(AiraColors.SlateSurface)
                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(16.dp))
                    .padding(13.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    StatCell("RAM Total", "$totalRamGb GB")
                    StatCell("RAM Free", String.format(Locale.getDefault(), "%.1f GB", availRamGb))
                    StatCell("Storage", String.format(Locale.getDefault(), "%.1f GB", freeStorageGb))
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (orchestrator.llm.isLoaded) {
                            "Loaded: ${orchestrator.llm.activeModelName} (${orchestrator.llm.activeBackend})"
                        } else {
                            "Standby: 0 MB LLM RAM"
                        },
                        color = if (orchestrator.llm.isLoaded) AiraColors.EmeraldOk else AiraColors.InkSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    HeaderPill("Free RAM", active = orchestrator.llm.isLoaded, activeColor = AiraColors.ArcCyan) {
                        orchestrator.unloadLlm()
                    }
                }
                var llmBackend by remember { mutableStateOf(orchestrator.permissions.preferredLlmBackend) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Engine:", color = AiraColors.InkMuted, fontSize = 11.sp)
                    HeaderPill("LiteRT CPU (Stable)", active = llmBackend == "cpu", activeColor = AiraColors.EmeraldOk) {
                        llmBackend = "cpu"
                        orchestrator.permissions.preferredLlmBackend = "cpu"
                        orchestrator.llm.preferredBackend = "cpu"
                    }
                    HeaderPill("LiteRT GPU", active = llmBackend == "gpu", activeColor = AiraColors.ArcCyan) {
                        llmBackend = "gpu"
                        orchestrator.permissions.preferredLlmBackend = "gpu"
                        orchestrator.llm.preferredBackend = "gpu"
                    }
                }
            }
        }

        // 4 Verified Open-Access 1-Tap Models
        items(ModelCatalog.ALL, key = { it.id }) { spec ->
            val dest = remember(spec.fileName) { File(orchestrator.llm.modelsDir(), spec.fileName) }
            val isInstalled = installed.any { it.name == spec.fileName }
            val isSelected = isInstalled && (selectedFile == spec.fileName || (selectedFile.isBlank() && installed.firstOrNull()?.name == spec.fileName))
            val partMb = ModelDownloader.partialFileFor(dest).let { if (it.exists()) it.length() / (1024 * 1024) else 0L }
            val isRec = spec.id == recommended.id

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(AiraColors.SlateSurface)
                    .border(
                        1.dp,
                        when {
                            isSelected -> AiraColors.EmeraldOk
                            isRec -> AiraColors.ArcCyan.copy(alpha = 0.65f)
                            else -> AiraColors.GlassBorder
                        },
                        RoundedCornerShape(16.dp)
                    )
                    .padding(13.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(spec.displayName, color = AiraColors.InkPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text(
                        text = if (isSelected) "ACTIVE" else spec.tierBadge,
                        color = if (isSelected) AiraColors.EmeraldOk else AiraColors.ArcCyanBright,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text("${spec.approxSizeMb} MB · Min ${spec.ramMinGb} GB RAM", color = AiraColors.InkMuted, fontSize = 11.sp)
                Text(spec.description, color = AiraColors.InkSecondary, fontSize = 12.sp)
                benchNote[spec.fileName]?.let { Text(it, color = AiraColors.EmeraldOk, fontSize = 11.sp) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!isInstalled) {
                        Button(
                            enabled = !transfers.isBusy,
                            onClick = {
                                transfers.startDownload(spec) { name ->
                                    orchestrator.permissions.selectedModelFile = name
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                        ) {
                            Icon(AiraIcons.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (partMb > 0L) "Resume ($partMb MB)" else "Download ${spec.approxSizeMb} MB", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = {
                                orchestrator.permissions.selectedModelFile = spec.fileName
                                selectedFile = spec.fileName
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isSelected) AiraColors.EmeraldOk.copy(alpha = 0.2f) else AiraColors.ArcCyan,
                                contentColor = if (isSelected) AiraColors.EmeraldOk else AiraColors.ObsidianVoid
                            )
                        ) {
                            Text(if (isSelected) "Active ✓" else "Use Model", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            enabled = benchFile == null,
                            onClick = {
                                benchFile = spec.fileName
                                scope.launch {
                                    try {
                                        val r = orchestrator.llm.benchmarkModel(dest)
                                        benchNote = benchNote + (spec.fileName to r)
                                    } catch (exc: Throwable) {
                                        benchNote = benchNote + (spec.fileName to "Failed: ${exc.message}")
                                    } finally {
                                        benchFile = null
                                    }
                                }
                            }
                        ) {
                            Text(if (benchFile == spec.fileName) "Testing…" else "Test", fontSize = 12.sp)
                        }
                        HeaderPill("Delete", active = false, activeColor = AiraColors.CoralAlert) {
                            orchestrator.unloadLlm()
                            dest.delete()
                            installed = orchestrator.installedModels()
                            if (selectedFile == spec.fileName) {
                                selectedFile = ""
                                orchestrator.permissions.selectedModelFile = ""
                            }
                        }
                    }
                }
            }
        }

        // Custom imported models not in the 4-item catalog
        val catalogNames = ModelCatalog.ALL.map { it.fileName }.toSet()
        val customModels = installed.filter { it.name !in catalogNames }
        if (customModels.isNotEmpty()) {
            item {
                Text("Imported Models", color = AiraColors.ArcCyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            items(customModels, key = { it.absolutePath }) { file ->
                val isSelected = selectedFile == file.name
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(AiraColors.SlateSurface)
                        .border(1.dp, if (isSelected) AiraColors.EmeraldOk else AiraColors.GlassBorder, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(file.name, color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("${file.length() / (1024 * 1024)} MB", color = AiraColors.InkMuted, fontSize = 11.sp)
                    }
                    HeaderPill(if (isSelected) "Active" else "Use", active = isSelected, activeColor = AiraColors.EmeraldOk) {
                        orchestrator.permissions.selectedModelFile = file.name
                        selectedFile = file.name
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    HeaderPill("Delete", active = false, activeColor = AiraColors.CoralAlert) {
                        orchestrator.unloadLlm()
                        file.delete()
                        installed = orchestrator.installedModels()
                    }
                }
            }
        }

        // Collapsible Optional Free-Only Cloud Brain (Groq / OpenRouter :free / Gemini)
        item {
            var freeOnly by remember { mutableStateOf(orchestrator.permissions.cloudFreeOnly) }
            val usedToday = remember(provider, cloudSaved) { orchestrator.database.getProviderRequestsToday(provider) }
            val dailyCap = orchestrator.permissions.dailyCloudQuota
            SectionCard(title = "Optional Free Cloud Brain ($usedToday / $dailyCap today)") {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Local-first by default. Add a free Groq, OpenRouter (:free), or Gemini key for heavy reasoning.",
                        color = AiraColors.InkSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f)
                    )
                    HeaderPill(if (showCloud) "Hide" else "Configure", active = showCloud, activeColor = AiraColors.ArcCyan) {
                        showCloud = !showCloud
                    }
                }
                AnimatedVisibility(visible = showCloud) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HeaderPill("Groq (Fast)", active = provider == "groq", activeColor = AiraColors.EmeraldOk) {
                                provider = "groq"
                                modelId = IntelligenceGateway.DEFAULT_FREE_MODELS.getValue("groq")
                            }
                            HeaderPill("OpenRouter", active = provider == "openrouter", activeColor = AiraColors.ArcCyan) {
                                provider = "openrouter"
                                modelId = IntelligenceGateway.DEFAULT_FREE_MODELS.getValue("openrouter")
                            }
                            HeaderPill("Gemini", active = provider == "gemini", activeColor = AiraColors.ArcCyan) {
                                provider = "gemini"
                                modelId = IntelligenceGateway.DEFAULT_FREE_MODELS.getValue("gemini")
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Strict Free-Only Route Guard", color = AiraColors.InkPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                                Text("Blocks paid OpenRouter routes & strips sensitive local memory.", color = AiraColors.InkSecondary, fontSize = 11.sp)
                            }
                            Switch(
                                checked = freeOnly,
                                colors = airaSwitchColors(),
                                onCheckedChange = { on ->
                                    freeOnly = on
                                    orchestrator.permissions.cloudFreeOnly = on
                                    modelId = IntelligenceGateway.resolveSafeModelId(provider, modelId, on)
                                }
                            )
                        }
                        OutlinedTextField(
                            value = modelId,
                            onValueChange = { modelId = it },
                            label = { Text("Model ID") },
                            singleLine = true,
                            colors = airaFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("API Key (Keystore AES-GCM encrypted)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            colors = airaFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    val safeModel = IntelligenceGateway.resolveSafeModelId(provider, modelId, freeOnly)
                                    modelId = safeModel
                                    orchestrator.permissions.cloudProvider = provider
                                    orchestrator.permissions.cloudModel = safeModel
                                    orchestrator.permissions.cloudApiKey = apiKey.trim()
                                    if (apiKey.isNotBlank()) {
                                        orchestrator.permissions.setGranted(AiraPermission.CLOUD_FALLBACK, true)
                                    }
                                    cloudSaved = "Saved ($safeModel)."
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                            ) { Text("Save", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                            if (cloudSaved.isNotEmpty()) Text(cloudSaved, color = AiraColors.EmeraldOk, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BannerRow(message: String, color: Color, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(message, color = color, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(8.dp))
        HeaderPill("OK", active = false, activeColor = color, onClick = onDismiss)
    }
}

@Composable
private fun ControlCenterScreen(
    orchestrator: AiraOrchestrator,
    onOpenHud: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
    var wakeOn by remember(refreshTick) { mutableStateOf(WakeWordService.isRunning) }
    val offlineSpeech = remember { AiraRuntime.offlineSpeech(context) }
    val offlineState by offlineSpeech.state.collectAsState()
    val neuralVoice = remember { AiraRuntime.neuralVoice(context) }
    val neuralState by neuralVoice.state.collectAsState()
    val speakerVerifier = remember { AiraRuntime.speakerVerifier(context) }
    val speakerModelState by speakerVerifier.modelState.collectAsState()
    var ownerVoiceOnly by remember { mutableStateOf(orchestrator.permissions.requireOwnerVoice) }
    var selectedVoicePreset by remember { mutableStateOf(orchestrator.permissions.neuralVoiceId) }
    val voiceOut = remember { AiraRuntime.voiceOut(context) }
    val ttsStatus by voiceOut.statusLabel.collectAsState()
    var followUpEnabled by remember { mutableStateOf(orchestrator.permissions.conversationalFollowUp) }
    var creatorName by remember { mutableStateOf(orchestrator.permissions.userName) }
    var sensitivity by remember { mutableStateOf(orchestrator.permissions.wakeSensitivity) }
    var enrolledCount by remember(refreshTick) {
        mutableIntStateOf(speakerVerifier.enrolledSampleCount)
    }
    val hasExactAlarms = remember(refreshTick) { orchestrator.automation.canScheduleExact() }
    val hasDndPolicy = remember(refreshTick) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted
    }
    val canWriteSettings = remember(refreshTick) { Settings.System.canWrite(context) }
    var trainingStep by remember { mutableIntStateOf(0) }
    var trainLevel by remember { mutableFloatStateOf(0f) }
    var trainStatus by remember { mutableStateOf("") }
    var memoryNotes by remember { mutableStateOf(orchestrator.database.listMemoryNotes(10)) }
    val permStates = remember {
        AiraPermission.entries.associateWith { mutableStateOf(orchestrator.permissions.isGranted(it)) }
    }

    val coreReady = listOf(hasMic, ignoringBattery, hasOverlay, hasA11y, isDefaultAssistant).count { it }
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
        contentPadding = PaddingValues(top = 12.dp, bottom = 14.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Control & Wake", color = AiraColors.InkPrimary, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("$coreReady of 5 Realme capabilities ready", color = AiraColors.ArcCyanBright, fontSize = 12.sp)
                }
                HeaderPill("Stop All", active = true, activeColor = AiraColors.CoralAlert) {
                    AiraRuntime.emergencyStopAll(context)
                    wakeOn = false
                    Toast.makeText(context, "Stopped wake, mic, HUD & voice.", Toast.LENGTH_SHORT).show()
                }
                Spacer(modifier = Modifier.width(6.dp))
                HeaderPill("Test HUD", active = true, activeColor = AiraColors.ArcCyan, onClick = onOpenHud)
            }
        }

        // Hands-free "Hey AIRA" Wake Word Card
        item {
            SectionCard(title = "24/7 \"Hey AIRA / Hey AYRA\" Wake") {
                // Offline phonetic engine status & 1-tap 39 MB download
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AiraColors.SlateElevated)
                        .border(
                            1.dp,
                            if (offlineState is OfflineVoiceState.Ready) AiraColors.EmeraldOk.copy(alpha = 0.45f) else AiraColors.ArcCyan.copy(alpha = 0.4f),
                            RoundedCornerShape(12.dp)
                        )
                        .padding(11.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    when (val vst = offlineState) {
                        OfflineVoiceState.Ready -> {
                            Text("Offline Phonetic Engine Ready", color = AiraColors.EmeraldOk, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Works 100% offline, screen off & locked. Responds to \"Hey AIRA\", \"Hey AYRA\", \"AIRAaaa\", \"AYRAaaa\".",
                                color = AiraColors.InkSecondary,
                                fontSize = 11.sp
                            )
                        }
                        is OfflineVoiceState.Downloading -> {
                            Text("Setting up offline voice (${vst.detail})…", color = AiraColors.ArcCyanBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            LinearProgressIndicator(
                                progress = { vst.progress },
                                color = AiraColors.ArcCyan,
                                trackColor = AiraColors.SlateSurface,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        is OfflineVoiceState.Error -> {
                            Text(vst.message, color = AiraColors.CoralAlert, fontSize = 11.5.sp)
                            HeaderPill("Retry 39 MB Pack", active = true, activeColor = AiraColors.ArcCyan) {
                                offlineSpeech.ensureVoicePackAsync()
                            }
                        }
                        OfflineVoiceState.NotInstalled -> {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Offline Voice Pack (39 MB)", color = AiraColors.InkPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                    Text("One-time download for zero-internet wake & voice commands.", color = AiraColors.InkSecondary, fontSize = 11.sp)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                HeaderPill("Download", active = true, activeColor = AiraColors.ArcCyan) {
                                    offlineSpeech.ensureVoicePackAsync()
                                }
                            }
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Always-on 24/7 voice wake", color = AiraColors.InkPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text(
                            if (wakeOn) "Active even with screen off, app closed & offline."
                            else "Toggle on for hands-free holographic HUD wake.",
                            color = AiraColors.InkSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = wakeOn,
                        colors = airaSwitchColors(),
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                if (!hasMic) {
                                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                                    return@Switch
                                }
                                orchestrator.permissions.wakeWordEnabled = true
                                offlineSpeech.ensureVoicePackAsync()
                                try {
                                    ContextCompat.startForegroundService(context, Intent(context, WakeWordService::class.java))
                                    wakeOn = true
                                } catch (exc: Throwable) {
                                    orchestrator.logger.e("WAKE", "Failed to start WakeWordService", exc)
                                    Toast.makeText(context, "Couldn't start wake service: ${exc.message}", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                orchestrator.permissions.wakeWordEnabled = false
                                context.stopService(Intent(context, WakeWordService::class.java))
                                wakeOn = false
                            }
                        }
                    )
                }

                // Sensitivity chips
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("strict" to "Strict", "balanced" to "Balanced", "sensitive" to "Sensitive").forEach { (key, label) ->
                        HeaderPill(label, active = sensitivity == key, activeColor = AiraColors.ArcCyan) {
                            sensitivity = key
                            orchestrator.permissions.wakeSensitivity = key
                        }
                    }
                }

                // Owner-Only Neural Speaker Biometric Verification (Sherpa-ONNX NeMo SpeakerNet)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AiraColors.SlateElevated)
                        .border(
                            1.dp,
                            if (speakerVerifier.isEnrolled && ownerVoiceOnly) AiraColors.EmeraldOk.copy(alpha = 0.5f) else AiraColors.GlassBorder,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(11.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Text("Owner-Only Voice Biometrics (JARVIS Lock)", color = AiraColors.ArcCyanBright, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    when (val sm = speakerModelState) {
                        SpeakerModelState.Ready -> Text(
                            if (enrolledCount > 0) "Voiceprint active ($enrolledCount encrypted neural embeddings · thresh=${"%.2f".format(speakerVerifier.currentThreshold)})."
                            else "SpeakerNet SHA-256 verified · Tap Enroll My Voiceprint below.",
                            color = AiraColors.EmeraldOk,
                            fontSize = 11.sp
                        )
                        is SpeakerModelState.Downloading -> {
                            Text("Downloading 22 MB SpeakerNet (${sm.detail})…", color = AiraColors.ArcCyanBright, fontSize = 11.5.sp)
                            LinearProgressIndicator(progress = { sm.progress }, color = AiraColors.ArcCyan, modifier = Modifier.fillMaxWidth())
                        }
                        is SpeakerModelState.Error -> {
                            Text(sm.message, color = AiraColors.CoralAlert, fontSize = 11.sp)
                            HeaderPill("Retry 22 MB Pack", active = true, activeColor = AiraColors.ArcCyan) { speakerVerifier.ensureModelAsync() }
                        }
                        SpeakerModelState.NotInstalled -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Download 22 MB NeMo SpeakerNet to lock wake & commands to your voice.", color = AiraColors.InkSecondary, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                Spacer(modifier = Modifier.width(6.dp))
                                HeaderPill("Download", active = true, activeColor = AiraColors.ArcCyan) { speakerVerifier.ensureModelAsync() }
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Only listen to Owner ($creatorName)", color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("Stealth-ignores other voices saying \"Hey AYRA\".", color = AiraColors.InkSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = ownerVoiceOnly,
                            colors = airaSwitchColors(),
                            onCheckedChange = { on ->
                                if (on && !speakerVerifier.isModelReady) {
                                    speakerVerifier.ensureModelAsync()
                                }
                                ownerVoiceOnly = on
                                orchestrator.permissions.requireOwnerVoice = on
                            }
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            enabled = trainingStep == 0 && speakerModelState is SpeakerModelState.Ready,
                            onClick = {
                                if (!hasMic) {
                                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                                    return@Button
                                }
                                val act = context as? Activity
                                val runEnrollment: () -> Unit = {
                                    scope.launch {
                                        AiraRuntime.audioArbitrator.acquireForForegroundCommand(800L)
                                        val prompts = listOf(
                                            "\"Hey AYRA, check my device status\"",
                                            "\"Hey AYRA, turn on the flashlight\"",
                                            "\"AYRA, what are today's prayer times\""
                                        )
                                        val clips = ArrayList<ShortArray>(3)
                                        try {
                                            for (idx in 1..3) {
                                                trainingStep = idx
                                                trainStatus = "Sample $idx/3 — Say ${prompts[idx - 1]}…"
                                                val pcm = withContext(Dispatchers.IO) {
                                                    WakeWordService.recordEnrollmentSample(context, 2200) { lvl ->
                                                        trainLevel = lvl
                                                    }
                                                }
                                                clips.add(pcm)
                                            }
                                            val prof = withContext(Dispatchers.Default) {
                                                speakerVerifier.enrollOwnerSamples(clips, sensitivity)
                                            }
                                            enrolledCount = prof.samples.size
                                            ownerVoiceOnly = true
                                            orchestrator.permissions.requireOwnerVoice = true
                                            trainStatus = "Owner voiceprint encrypted & locked! (thresh=${"%.2f".format(prof.threshold)})"
                                        } catch (exc: Throwable) {
                                            clips.forEach { it.fill(0) }
                                            trainStatus = "Enrollment failed: ${exc.message}"
                                        } finally {
                                            trainingStep = 0
                                            trainLevel = 0f
                                            AiraRuntime.audioArbitrator.releaseForegroundCommand(orchestrator.permissions.wakeWordEnabled)
                                            if (orchestrator.permissions.wakeWordEnabled) {
                                                WakeWordService.sendAction(context, WakeWordService.ACTION_RESUME_WAKE)
                                            }
                                        }
                                    }
                                }
                                if (act != null) {
                                    OwnerDeviceAuthenticator.authenticateOwner(
                                        activity = act,
                                        title = "Enroll Owner Voiceprint",
                                        subtitle = "Confirm device owner before recording voice biometrics",
                                        onAuthenticated = runEnrollment,
                                        onFailed = { msg -> trainStatus = msg }
                                    )
                                } else {
                                    runEnrollment()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                        ) {
                            Text(if (trainingStep > 0) "Recording $trainingStep/3…" else "Enroll My Voiceprint (3×)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (enrolledCount > 0) {
                            HeaderPill("Reset", active = false, activeColor = AiraColors.CoralAlert) {
                                val act = context as? Activity
                                val clearFn = {
                                    speakerVerifier.clearOwnerProfile()
                                    enrolledCount = 0
                                    ownerVoiceOnly = false
                                    orchestrator.permissions.requireOwnerVoice = false
                                    trainStatus = "Owner voiceprint cleared."
                                }
                                if (act != null) {
                                    OwnerDeviceAuthenticator.authenticateOwner(
                                        activity = act,
                                        title = "Reset Owner Voiceprint",
                                        onAuthenticated = clearFn,
                                        onFailed = { msg -> trainStatus = msg }
                                    )
                                } else clearFn()
                            }
                        }
                    }
                }
                if (trainingStep > 0) {
                    LinearProgressIndicator(
                        progress = { trainLevel },
                        color = AiraColors.EmeraldOk,
                        trackColor = AiraColors.SlateElevated,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (trainStatus.isNotEmpty()) {
                    Text(trainStatus, color = AiraColors.EmeraldOk, fontSize = 12.sp)
                }
            }
        }

        // Voice Output (TTS) & Creator Identity Card
        item {
            SectionCard(title = "Voice Output & Identity") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AiraColors.SlateElevated)
                        .border(
                            1.dp,
                            if (neuralState is NeuralVoiceState.Ready) AiraColors.EmeraldOk.copy(alpha = 0.45f) else AiraColors.ArcCyan.copy(alpha = 0.4f),
                            RoundedCornerShape(12.dp)
                        )
                        .padding(11.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    when (val nst = neuralState) {
                        is NeuralVoiceState.Ready -> {
                            val preset = NeuralVoiceManager.presetById(nst.presetId)
                            Text("Built-In Neural Voice Ready · ${preset.shortLabel}", color = AiraColors.EmeraldOk, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                            Text("100% offline Sherpa-ONNX neural voice — works with zero Android system TTS installed.", color = AiraColors.InkSecondary, fontSize = 11.sp)
                        }
                        is NeuralVoiceState.Downloading -> {
                            Text("Downloading 20 MB Offline Neural Voice (${nst.detail})…", color = AiraColors.ArcCyanBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            LinearProgressIndicator(
                                progress = { nst.progress },
                                color = AiraColors.ArcCyan,
                                trackColor = AiraColors.SlateSurface,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        is NeuralVoiceState.Error -> {
                            Text(nst.message, color = AiraColors.CoralAlert, fontSize = 11.5.sp)
                            HeaderPill("Retry 20 MB Neural Voice", active = true, activeColor = AiraColors.ArcCyan) {
                                neuralVoice.ensureVoicePackAsync(selectedVoicePreset)
                            }
                        }
                        NeuralVoiceState.NotInstalled -> {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Built-In Offline Neural Voice (20 MB)", color = AiraColors.InkPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                    Text("Self-contained voice engine — no Google TTS service needed.", color = AiraColors.InkSecondary, fontSize = 11.sp)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                HeaderPill("Download", active = true, activeColor = AiraColors.ArcCyan) {
                                    neuralVoice.ensureVoicePackAsync(selectedVoicePreset)
                                }
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NeuralVoiceManager.PRESETS.forEach { preset ->
                            HeaderPill(
                                label = preset.shortLabel,
                                active = selectedVoicePreset == preset.id,
                                activeColor = AiraColors.ArcCyan
                            ) {
                                selectedVoicePreset = preset.id
                                neuralVoice.selectPreset(preset.id)
                            }
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Spoken Voice Status", color = AiraColors.InkPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text(
                            ttsStatus,
                            color = if (voiceOut.ready) AiraColors.EmeraldOk else AiraColors.AmberCaution,
                            fontSize = 11.5.sp
                        )
                    }
                    HeaderPill("Test", active = voiceOut.ready, activeColor = AiraColors.ArcCyan) {
                        voiceOut.speak("Hey $creatorName, my offline neural voice is active and ready.")
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    HeaderPill("System TTS", active = false, activeColor = AiraColors.AmberCaution) {
                        voiceOut.retryInit()
                        openSettingsSafely(context, Intent("com.android.settings.TTS_SETTINGS"))
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Follow-up listening", color = AiraColors.InkPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        Text("After replying, gently stay open for \"turn it off\" or \"close it\".", color = AiraColors.InkSecondary, fontSize = 11.sp)
                    }
                    Switch(
                        checked = followUpEnabled,
                        colors = airaSwitchColors(),
                        onCheckedChange = { enabled ->
                            followUpEnabled = enabled
                            orchestrator.permissions.conversationalFollowUp = enabled
                        }
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = creatorName,
                        onValueChange = { creatorName = it },
                        label = { Text("Creator Name") },
                        singleLine = true,
                        colors = airaFieldColors(),
                        modifier = Modifier.weight(1f)
                    )
                    HeaderPill("Save", active = true, activeColor = AiraColors.ArcCyan) {
                        orchestrator.permissions.userName = creatorName
                        Toast.makeText(context, "Saved: ${orchestrator.permissions.userName}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        // System Setup Checklist (pending items stand out, ready items stay compact)
        item {
            SectionCard(title = "Realme Android 16 Setup") {
                SetupRow("Microphone", "Voice commands & wake word", hasMic, if (hasMic) "Ready" else "Grant") {
                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                }
                SetupRow("Fix Google Speech Mic", "If Error 9 appears: grant Mic to Google Speech Services", false, "Open") {
                    openAppInfo(context, "com.google.android.tts")
                }
                SetupRow("Default Assistant", "Power button summons Siri-style HUD", isDefaultAssistant, if (isDefaultAssistant) "Ready" else "Set") {
                    openSettingsSafely(context, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                }
                SetupRow("Screen Control", "Offline screen reading, tap, scroll & type", hasA11y, if (hasA11y) "Ready" else "Enable") {
                    openSettingsSafely(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                SetupRow("Restricted Settings", "Android 16: App Info → ⋮ → Allow restricted settings", hasA11y, "App Info") {
                    openAppInfo(context, context.packageName)
                }
                SetupRow("Realme Auto-Launch", "Lets AIRA auto-start after phone restart & swipe-close", false, "Open") {
                    openRealmeAutoStart(context)
                }
                SetupRow("Battery Unrestricted", "Stops Realme UI killing wake service", ignoringBattery, if (ignoringBattery) "Ready" else "Open") {
                    openSettingsSafely(
                        context,
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:${context.packageName}"))
                    )
                }
                SetupRow("Display Over Apps", "Windowless holographic HUD over any app", hasOverlay, if (hasOverlay) "Ready" else "Enable") {
                    openSettingsSafely(
                        context,
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).setData(Uri.parse("package:${context.packageName}"))
                    )
                }
                SetupRow("Exact Alarms", "Punctual reminders & daily Azaan/wake schedules", hasExactAlarms, if (hasExactAlarms) "Ready" else "Allow") {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        openSettingsSafely(
                            context,
                            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).setData(Uri.parse("package:${context.packageName}"))
                        )
                    }
                }
                SetupRow("Silent & DND Policy", "Lets AYRA set Silent mode & Focus rules", hasDndPolicy, if (hasDndPolicy) "Ready" else "Allow") {
                    openSettingsSafely(context, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                }
                SetupRow("Display Brightness/Rotate", "Direct brightness, auto-rotate & screen timeout", canWriteSettings, if (canWriteSettings) "Ready" else "Allow") {
                    openSettingsSafely(
                        context,
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).setData(Uri.parse("package:${context.packageName}"))
                    )
                }
                SetupRow("Contacts (Optional)", "Call or WhatsApp by name (e.g. Mom)", hasContacts, if (hasContacts) "Ready" else "Allow") {
                    contactsPerm.launch(Manifest.permission.READ_CONTACTS)
                }
            }
        }

        // Revocable Permissions
        item {
            SectionCard(title = "App Capabilities (Revocable)") {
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
                    Text("Revoke All", color = AiraColors.CoralAlert, fontSize = 12.sp)
                }
            }
        }

        // Memory Notes
        item {
            SectionCard(title = "Saved Memory Notes (${memoryNotes.size})") {
                if (memoryNotes.isEmpty()) {
                    Text("Say \"remember that…\" in chat to store local notes.", color = AiraColors.InkSecondary, fontSize = 12.sp)
                } else {
                    memoryNotes.forEach { note ->
                        Text("• $note", color = AiraColors.InkPrimary, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            orchestrator.database.clearMemoryNotes()
                            memoryNotes = emptyList()
                        }
                    ) { Text("Clear Notes", fontSize = 12.sp) }
                }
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
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (!isUser && !entry.badge.isNullOrBlank()) {
                Text(entry.badge, color = AiraColors.ArcCyanBright, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(entry.text, color = AiraColors.InkPrimary, fontSize = 14.sp, lineHeight = 20.sp)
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
            .padding(horizontal = 11.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = if (active) activeColor else AiraColors.InkSecondary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AiraColors.SlateSurface)
            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(16.dp))
            .padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text(title, color = AiraColors.ArcCyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column {
        Text(label, color = AiraColors.InkMuted, fontSize = 10.sp)
        Text(value, color = AiraColors.InkPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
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
            .padding(horizontal = 11.dp, vertical = if (active) 7.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (active) AiraColors.EmeraldOk else AiraColors.AmberCaution)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (!active) Text(desc, color = AiraColors.InkSecondary, fontSize = 11.sp)
        }
        Spacer(modifier = Modifier.width(8.dp))
        HeaderPill(buttonLabel, active = active, activeColor = AiraColors.EmeraldOk, onClick = onClick)
    }
}

private fun openRealmeAutoStart(context: Context) {
    val candidates = listOf(
        ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
        ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
        ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
        ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
        ComponentName("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity")
    )
    for (comp in candidates) {
        try {
            val intent = Intent().setComponent(comp).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return
        } catch (_: Exception) {}
    }
    openAppInfo(context, context.packageName)
}

private fun openAppInfo(context: Context, packageName: String) {
    openSettingsSafely(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.parse("package:$packageName"))
    )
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
