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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aira.mobile.actions.AiraAccessibilityService
import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.brain.ModelCatalog
import com.aira.mobile.hud.OverlayHudService
import com.aira.mobile.memory.ChatEntry
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

private val BgDeep = Color(0xFF060A12)
private val SurfaceCard = Color(0xFF0C1524)
private val CyanGlow = Color(0xFF22D3EE)
private val CyanSoft = Color(0xFF67E8F9)
private val GreenOk = Color(0xFF34D399)
private val AmberWarn = Color(0xFFFBBF24)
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
private fun StatusChip(active: Boolean, activeText: String = "ACTIVE", inactiveText: String = "OFF") {
    val color = if (active) GreenOk else AmberWarn
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(99.dp))
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(99.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            if (active) activeText else inactiveText,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ChatScreen(orchestrator: AiraOrchestrator, speech: SpeechEngine) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val messages = remember {
        mutableStateListOf<ChatEntry>().apply { addAll(orchestrator.database.recentMessages(40)) }
    }
    var input by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Local-first · Ready (silent standby)") }
    var listening by remember { mutableStateOf(false) }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    fun startVoice() {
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
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoice() else status = "Microphone permission required for voice."
    }

    Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            JarvisOrb(listening = listening, modifier = Modifier.size(54.dp))
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("AIRA", color = CyanSoft, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(status, color = TextMuted, fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = {
                    if (Settings.canDrawOverlays(context)) {
                        ContextCompat.startForegroundService(context, Intent(context, OverlayHudService::class.java))
                    } else {
                        status = "Enable 'Display Over Other Apps' in Realme tab first."
                    }
                }
            ) {
                Text("HUD", fontSize = 12.sp)
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (messages.isEmpty()) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("Try saying or typing:", color = CyanSoft, fontWeight = FontWeight.SemiBold)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text("• \"Turn on flashlight\"\n• \"Open YouTube\"\n• \"Set alarm for 7:30 am\"\n• \"Check battery\"\n• \"Scroll down\" / \"Go back\"", color = TextMuted, fontSize = 13.sp)
                        }
                    }
                }
            }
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
                    if (hasMic) startVoice() else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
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
    var downloadingId by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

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
                        statusMsg = "Imported ${dest.name} (${dest.length() / (1024 * 1024)} MB)."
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
            if (downloadingId != null) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(progress = { downloadProgress }, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = {
                        downloadJob?.cancel()
                        downloadingId = null
                        downloadProgress = 0f
                        statusMsg = "Download cancelled."
                    }
                ) {
                    Text("Cancel Download")
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = BgDeep)
                ) {
                    Text("Import .task")
                }
                OutlinedButton(
                    onClick = {
                        orchestrator.unloadLlm()
                        statusMsg = "Unloaded LLM weights from RAM."
                    }
                ) {
                    Text("Free RAM")
                }
            }
        }
        items(ModelCatalog.ALL) { spec ->
            val isRec = spec.id == recommended.id
            val isThisDownloading = downloadingId == spec.id
            Card(
                colors = CardDefaults.cardColors(containerColor = SurfaceCard),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, if (isRec) CyanGlow else Color(0xFF1E293B), RoundedCornerShape(12.dp))
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        if (isRec) "${spec.displayName}  ★ RECOMMENDED" else spec.displayName,
                        color = if (isRec) CyanSoft else TextMain,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Min RAM: ${spec.ramMinGb} GB · ~${spec.approxSizeMb} MB · Vision: ${if (spec.supportsVision) "Yes" else "No"}",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                    Text(spec.description, color = TextMain, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (spec.directDownloadUrl.isNotBlank()) {
                            Button(
                                enabled = downloadingId == null,
                                onClick = {
                                    downloadingId = spec.id
                                    downloadProgress = 0f
                                    statusMsg = "Connecting to download ${spec.displayName}…"
                                    downloadJob = scope.launch(Dispatchers.IO) {
                                        val tmp = File(orchestrator.llm.modelsDir(), "${spec.fileName}.tmp")
                                        val dest = File(orchestrator.llm.modelsDir(), spec.fileName)
                                        try {
                                            val conn = (URL(spec.directDownloadUrl).openConnection() as HttpURLConnection).apply {
                                                instanceFollowRedirects = true
                                                connectTimeout = 20_000
                                                readTimeout = 30_000
                                            }
                                            val code = conn.responseCode
                                            if (code !in 200..299) {
                                                throw RuntimeException("Server returned HTTP $code")
                                            }
                                            val total = conn.contentLengthLong
                                            var done = 0L
                                            conn.inputStream.use { inp ->
                                                tmp.outputStream().use { out ->
                                                    val buf = ByteArray(64 * 1024)
                                                    while (true) {
                                                        val n = inp.read(buf)
                                                        if (n <= 0) break
                                                        out.write(buf, 0, n)
                                                        done += n
                                                        if (total > 0) {
                                                            val pct = (done.toFloat() / total).coerceIn(0f, 1f)
                                                            withContext(Dispatchers.Main) {
                                                                downloadProgress = pct
                                                                statusMsg = "Downloading ${spec.displayName}: ${done / (1024 * 1024)} / ${total / (1024 * 1024)} MB"
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            conn.disconnect()
                                            if (dest.exists()) dest.delete()
                                            tmp.renameTo(dest)
                                            withContext(Dispatchers.Main) {
                                                installed = orchestrator.installedModels()
                                                downloadingId = null
                                                downloadProgress = 1f
                                                statusMsg = "Downloaded ${dest.name} — ready to use offline!"
                                            }
                                        } catch (_: CancellationException) {
                                            tmp.delete()
                                        } catch (exc: Throwable) {
                                            tmp.delete()
                                            withContext(Dispatchers.Main) {
                                                downloadingId = null
                                                statusMsg = "Download failed: ${exc.message}"
                                            }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = BgDeep)
                            ) {
                                Text(if (isThisDownloading) "Downloading…" else "Download")
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(spec.downloadHintUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        ) {
                            Text("Open Page")
                        }
                    }
                }
            }
        }
        item {
            Text("Installed (${installed.size})", color = CyanSoft, fontWeight = FontWeight.SemiBold)
            if (installed.isEmpty()) {
                Text("None installed yet. Tap Download on Qwen2.5 1.5B (no login) or Open Page + Import .task for Gemma.", color = TextMuted, fontSize = 12.sp)
            }
        }
        items(installed, key = { it.absolutePath }) { file ->
            Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(file.name, color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("${file.length() / (1024 * 1024)} MB", color = TextMuted, fontSize = 11.sp)
                    }
                    IconButton(
                        onClick = {
                            orchestrator.unloadLlm()
                            file.delete()
                            installed = orchestrator.installedModels()
                            statusMsg = "Deleted ${file.name}."
                        }
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = AmberWarn)
                    }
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
            Text("App-level controls (all revocable). To see live Android OS permissions, check the Realme tab.", color = TextMuted, fontSize = 12.sp)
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
private fun RealmeSetupScreen(orchestrator: AiraOrchestrator) {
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
    val ignoringBattery = remember(refreshTick) {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)
    }
    val hasOverlay = remember(refreshTick) { Settings.canDrawOverlays(context) }
    val hasA11y = remember(refreshTick) { AiraAccessibilityService.instance != null }
    val isDefaultAssistant = remember(refreshTick) {
        val raw = Settings.Secure.getString(context.contentResolver, "assistant").orEmpty()
        raw.contains(context.packageName)
    }
    var standbyOn by remember(refreshTick) { mutableStateOf(WakeWordService.isRunning) }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refreshTick++ }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshTick++
        if (granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Realme 13 5G Live Status", color = CyanSoft, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("Auto-refreshes whenever you return from Settings.", color = TextMuted, fontSize = 12.sp)
                }
                OutlinedButton(onClick = { refreshTick++ }) { Text("Refresh") }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Silent Standby Notification", color = TextMain, fontWeight = FontWeight.SemiBold)
                        Text("Zero beeps/chimes. Gives one-tap Speak from any app.", color = TextMuted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = standbyOn,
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
            }
        }
        item {
            SetupActionCard(
                title = "Microphone Permission",
                desc = "Required to hear voice commands.",
                active = hasMic,
                buttonLabel = if (hasMic) "Granted" else "Grant Mic"
            ) {
                micPerm.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        item {
            SetupActionCard(
                title = "Battery → Unrestricted",
                desc = "Prevents Realme UI from sleeping AIRA.",
                active = ignoringBattery,
                buttonLabel = "Open Setting"
            ) {
                openSettingsSafely(
                    context,
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:${context.packageName}"))
                )
            }
        }
        item {
            SetupActionCard(
                title = "Display Over Other Apps",
                desc = "Required for floating cyan HUD overlay.",
                active = hasOverlay,
                buttonLabel = "Open Setting"
            ) {
                openSettingsSafely(
                    context,
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        .setData(Uri.parse("package:${context.packageName}"))
                )
            }
        }
        item {
            SetupActionCard(
                title = "AIRA Screen Control (Accessibility)",
                desc = "Unlocks offline tap/scroll/type and on-demand vision.",
                active = hasA11y,
                buttonLabel = "Open Accessibility"
            ) {
                openSettingsSafely(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        item {
            SetupActionCard(
                title = "Default Digital Assistant",
                desc = "Lets Power-button / assist gesture launch AIRA.",
                active = isDefaultAssistant,
                buttonLabel = "Open Assistant Settings"
            ) {
                openSettingsSafely(context, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            }
        }
        item {
            SetupActionCard(
                title = "App Info (Allow Restricted Settings)",
                desc = "On Android 16: tap ⋮ top-right → Allow restricted settings before enabling Accessibility.",
                active = hasA11y,
                activeText = "READY",
                inactiveText = "CHECK",
                buttonLabel = "Open App Info"
            ) {
                openSettingsSafely(
                    context,
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:${context.packageName}"))
                )
            }
        }
    }
}

@Composable
private fun SetupActionCard(
    title: String,
    desc: String,
    active: Boolean,
    activeText: String = "ACTIVE ✓",
    inactiveText: String = "NOT ENABLED",
    buttonLabel: String,
    onClick: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceCard), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = TextMain, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                StatusChip(active = active, activeText = activeText, inactiveText = inactiveText)
            }
            Text(desc, color = TextMuted, fontSize = 12.sp)
            OutlinedButton(onClick = onClick) {
                Text(buttonLabel)
            }
        }
    }
}
