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
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.brain.ModelCatalog
import com.aira.mobile.memory.ChatEntry
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

private val BgDeep = Color(0xFF060A12)
private val SurfaceCard = Color(0xFF0C1524)
private val CyanGlow = Color(0xFF22D3EE)
private val CyanSoft = Color(0xFF67E8F9)
private val TextMain = Color(0xFFF1F5F9)
private val TextMuted = Color(0xFF94A3B8)

class MainActivity : ComponentActivity(), ComponentCallbacks2 {
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        orchestrator = AiraOrchestrator(applicationContext)
        speech = SpeechEngine(applicationContext)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = BgDeep,
                    surface = SurfaceCard,
                    primary = CyanGlow,
                    onBackground = TextMain,
                    onSurface = TextMain
                )
            ) {
                AiraApp(orchestrator = orchestrator, speech = speech)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            orchestrator.releaseOnMemoryPressure()
        }
    }

    override fun onDestroy() {
        speech.destroy()
        orchestrator.unloadLlm()
        super.onDestroy()
    }
}

@Composable
private fun AiraApp(orchestrator: AiraOrchestrator, speech: SpeechEngine) {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(
        containerColor = BgDeep,
        bottomBar = {
            NavigationBar(containerColor = SurfaceCard) {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.Home, contentDescription = "Chat") },
                    label = { Text("AIRA") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.Star, contentDescription = "Models") },
                    label = { Text("Models") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Lock, contentDescription = "Permissions") },
                    label = { Text("Privacy") }
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Filled.Build, contentDescription = "Realme Setup") },
                    label = { Text("Realme") }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(BgDeep)
        ) {
            when (tab) {
                0 -> ChatScreen(orchestrator, speech)
                1 -> ModelsScreen(orchestrator)
                2 -> PermissionsScreen(orchestrator)
                else -> RealmeSetupScreen(orchestrator)
            }
        }
    }
}

@Composable
private fun JarvisOrb(listening: Boolean, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "orb")
    val pulse by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = if (listening) 1.15f else 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (listening) 650 else 1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )
    Canvas(modifier = modifier.size(72.dp)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val r = (size.minDimension / 2f) * 0.72f * pulse
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(CyanSoft.copy(alpha = 0.55f), Color.Transparent),
                center = center,
                radius = r * 1.35f
            ),
            radius = r * 1.35f,
            center = center
        )
        drawCircle(color = CyanGlow, radius = r * 0.82f, center = center, style = Stroke(width = 4f))
        drawCircle(color = CyanSoft, radius = r * 0.45f, center = center)
    }
}

@Composable
private fun ChatScreen(orchestrator: AiraOrchestrator, speech: SpeechEngine) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val messages = remember {
        mutableStateListOf<ChatEntry>().apply { addAll(orchestrator.database.recentMessages(40)) }
    }
    var input by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Local-first · Ready") }
    var listening by remember { mutableStateOf(false) }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            listening = true
            status = "Listening…"
            speech.listenOnce(
                onResult = { heard ->
                    listening = false
                    status = "Thinking…"
                    scope.launch {
                        val reply = orchestrator.handlePrompt(heard)
                        messages.clear()
                        messages.addAll(orchestrator.database.recentMessages(40))
                        status = "Local-first · Ready"
                        speech.speak(reply)
                    }
                },
                onError = { err ->
                    listening = false
                    status = err
                }
            )
        } else {
            status = "Microphone permission required for voice."
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            JarvisOrb(listening = listening, modifier = Modifier.size(56.dp))
            Spacer(modifier = Modifier.width(10.dp))
            Column {
                Text("AIRA", color = CyanSoft, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(status, color = TextMuted, fontSize = 12.sp)
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(messages, key = { it.id }) { entry ->
                val isUser = entry.role == "user"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                ) {
                    Box(
                        modifier = Modifier
                            .background(
                                if (isUser) Color(0xFF0E2A3F) else SurfaceCard,
                                RoundedCornerShape(14.dp)
                            )
                            .border(
                                1.dp,
                                if (isUser) CyanGlow.copy(alpha = 0.45f) else Color(0xFF1E293B),
                                RoundedCornerShape(14.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                    ) {
                        Text(entry.text, color = TextMain, fontSize = 14.sp)
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Ask AIRA anything…") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            IconButton(
                onClick = {
                    val hasMic = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasMic) {
                        listening = true
                        status = "Listening…"
                        speech.listenOnce(
                            onResult = { heard ->
                                listening = false
                                status = "Thinking…"
                                scope.launch {
                                    val reply = orchestrator.handlePrompt(heard)
                                    messages.clear()
                                    messages.addAll(orchestrator.database.recentMessages(40))
                                    status = "Local-first · Ready"
                                    speech.speak(reply)
                                }
                            },
                            onError = { err ->
                                listening = false
                                status = err
                            }
                        )
                    } else {
                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "Voice", tint = CyanGlow)
            }
            IconButton(
                onClick = {
                    val text = input.trim()
                    if (text.isNotEmpty()) {
                        input = ""
                        status = "Thinking…"
                        scope.launch {
                            orchestrator.handlePrompt(text)
                            messages.clear()
                            messages.addAll(orchestrator.database.recentMessages(40))
                            status = "Local-first · Ready"
                        }
                    }
                }
            ) {
                Icon(Icons.Filled.Send, contentDescription = "Send", tint = CyanGlow)
            }
        }
    }
}

@Composable
private fun ModelsScreen(orchestrator: AiraOrchestrator) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val am = remember { context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager }
    val memInfo = remember { ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }
    val totalRamGb = (memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
    val recommended = remember { ModelCatalog.recommendedModelForRamGb(totalRamGb) }
    var installed by remember { mutableStateOf(orchestrator.installedModels()) }
    var statusMsg by remember { mutableStateOf("Auto-detected ~${totalRamGb} GB RAM · Lazy load + 90s idle unload") }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            statusMsg = "Importing model into app-private storage…"
            scope.launch(Dispatchers.IO) {
                try {
                    val dest = File(orchestrator.llm.modelsDir(), "imported-${System.currentTimeMillis()}.task")
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        dest.outputStream().use { out -> inp.copyTo(out) }
                    }
                    withContext(Dispatchers.Main) {
                        installed = orchestrator.installedModels()
                        statusMsg = "Imported ${dest.name} successfully."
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
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Local On-Device Models", color = CyanSoft, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(statusMsg, color = TextMuted, fontSize = 12.sp)
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = BgDeep)
                ) {
                    Text("Import .task Model")
                }
                OutlinedButton(
                    onClick = {
                        orchestrator.unloadLlm()
                        statusMsg = "Unloaded LLM weights from RAM (standby mode)."
                    }
                ) {
                    Text("Free RAM")
                }
            }
        }
        items(ModelCatalog.ALL) { spec ->
            val isRec = spec.id == recommended.id
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, if (isRec) CyanGlow else Color(0xFF1E293B), RoundedCornerShape(12.dp))
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        if (isRec) "${spec.displayName}  ★ RECOMMENDED" else spec.displayName,
                        color = if (isRec) CyanSoft else TextMain,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text("Min RAM: ${spec.ramMinGb} GB · Size: ~${spec.approxSizeMb} MB · Vision: ${if (spec.supportsVision) "Yes" else "No"}", color = TextMuted, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(spec.description, color = TextMain, fontSize = 13.sp)
                }
            }
        }
        item {
            Text("Installed (${installed.size})", color = CyanSoft, fontWeight = FontWeight.SemiBold)
            if (installed.isEmpty()) {
                Text("None yet. Download a LiteRT .task file and tap 'Import .task Model'.", color = TextMuted, fontSize = 12.sp)
            } else {
                installed.forEach { file ->
                    Text("• ${file.name} (${file.length() / (1024 * 1024)} MB)", color = TextMain, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun PermissionsScreen(orchestrator: AiraOrchestrator) {
    val states = remember {
        AiraPermission.entries.associateWith { mutableStateOf(orchestrator.permissions.isGranted(it)) }
    }
    var apiKey by remember { mutableStateOf(orchestrator.permissions.cloudApiKey) }
    var model by remember { mutableStateOf(orchestrator.permissions.cloudModel) }
    var savedNote by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Permissions & Privacy", color = CyanSoft, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("Every capability is explicit and revocable anytime. API keys stay in Android Keystore.", color = TextMuted, fontSize = 12.sp)
        }
        items(AiraPermission.entries) { perm ->
            val checkedState = states.getValue(perm)
            Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(perm.title, color = TextMain, fontWeight = FontWeight.SemiBold)
                        Text(perm.description, color = TextMuted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = checkedState.value,
                        onCheckedChange = { enabled ->
                            checkedState.value = enabled
                            orchestrator.permissions.setGranted(perm, enabled)
                        }
                    )
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Optional Cloud Fallback (OpenRouter / Gemini)", color = CyanSoft, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(value = model, onValueChange = { model = it }, label = { Text("Model ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = apiKey, onValueChange = { apiKey = it }, label = { Text("API Key (stored encrypted)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                orchestrator.permissions.cloudModel = model.trim()
                                orchestrator.permissions.cloudApiKey = apiKey.trim()
                                savedNote = "Saved encrypted."
                            }
                        ) { Text("Save") }
                        if (savedNote.isNotEmpty()) Text(savedNote, color = CyanSoft, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun RealmeSetupScreen(orchestrator: AiraOrchestrator) {
    val context = LocalContext.current
    var wakeOn by remember { mutableStateOf(orchestrator.permissions.wakeWordEnabled) }
    val pm = remember { context.getSystemService(Context.POWER_SERVICE) as PowerManager }
    val ignoringBattery = pm.isIgnoringBatteryOptimizations(context.packageName)

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            ContextCompat.startForegroundService(context, Intent(context, WakeWordService::class.java))
            wakeOn = true
            orchestrator.permissions.wakeWordEnabled = true
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("Realme 13 5G Setup", color = CyanSoft, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("Realme UI aggressively sleeps background apps. Complete these toggles so 'Hey AIRA' stays responsive with minimal battery.", color = TextMuted, fontSize = 12.sp)
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Background Wake Word ('Hey AIRA')", color = TextMain, fontWeight = FontWeight.SemiBold)
                        Text("Runs a lightweight foreground microphone standby service.", color = TextMuted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = wakeOn,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                if (ok) {
                                    ContextCompat.startForegroundService(context, Intent(context, WakeWordService::class.java))
                                    wakeOn = true
                                    orchestrator.permissions.wakeWordEnabled = true
                                } else {
                                    micPerm.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            } else {
                                context.stopService(Intent(context, WakeWordService::class.java))
                                wakeOn = false
                                orchestrator.permissions.wakeWordEnabled = false
                            }
                        }
                    )
                }
            }
        }
        item {
            SetupActionButton(
                title = if (ignoringBattery) "1. Battery Unrestricted ✓" else "1. Set Battery → Unrestricted",
                desc = "Prevents Realme UI from killing AIRA in standby."
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        item {
            SetupActionButton(
                title = "2. Display Over Other Apps",
                desc = "Allows AIRA's floating cyan HUD to appear over any app."
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        item {
            SetupActionButton(
                title = "3. Enable AIRA Screen Control (Accessibility)",
                desc = "Unlocks offline tap/scroll/type and on-demand screenshots."
            ) {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        item {
            SetupActionButton(
                title = "4. Set Default Digital Assistant",
                desc = "Lets Power-button / assist gesture launch AIRA like Gemini/Siri."
            ) {
                context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        item {
            SetupActionButton(
                title = "5. App Info (Enable Auto-launch / Allow Background)",
                desc = "Inside Realme UI: Battery usage → Allow background activity + Auto-launch."
            ) {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}

@Composable
private fun SetupActionButton(title: String, desc: String, onClick: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(title, color = TextMain, fontWeight = FontWeight.SemiBold)
            Text(desc, color = TextMuted, fontSize = 12.sp)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(onClick = onClick) {
                Text("Open Setting")
            }
        }
    }
}
