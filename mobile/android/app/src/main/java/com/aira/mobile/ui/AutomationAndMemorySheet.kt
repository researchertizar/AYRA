package com.aira.mobile.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.automation.PrayerTimeCalculator
import com.aira.mobile.core.AutomationRuleDraft
import com.aira.mobile.core.MemoryKind
import com.aira.mobile.core.MemorySensitivity
import com.aira.mobile.core.ModelProposal
import com.aira.mobile.core.PendingApproval
import com.aira.mobile.memory.MemoryAndLearningEngine
import com.aira.mobile.memory.ProactiveSuggestion
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@Composable
fun PendingApprovalBanner(
    pending: PendingApproval,
    onApprove: () -> Unit,
    onCancel: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1E1910))
            .border(1.dp, AiraColors.AmberCaution, RoundedCornerShape(16.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "OWNER CONFIRMATION · ${pending.risk.name}",
                color = AiraColors.AmberCaution,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            Text("30s token", color = AiraColors.InkMuted, fontSize = 10.sp)
        }
        Text(pending.summary, color = AiraColors.InkPrimary, fontSize = 13.sp, lineHeight = 18.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onApprove,
                colors = ButtonDefaults.buttonColors(containerColor = AiraColors.EmeraldOk, contentColor = AiraColors.ObsidianVoid)
            ) {
                Text("Approve", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
            Button(
                onClick = onCancel,
                colors = ButtonDefaults.buttonColors(containerColor = AiraColors.SlateElevated, contentColor = AiraColors.CoralAlert)
            ) {
                Text("Cancel", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun ProactiveSuggestionsStrip(
    suggestions: List<ProactiveSuggestion>,
    onRunPrompt: (String) -> Unit,
    onDismiss: (String) -> Unit
) {
    if (suggestions.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
        suggestions.forEach { sug ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(AiraColors.SlateSurface)
                    .border(1.dp, AiraColors.ArcCyan.copy(alpha = 0.35f), RoundedCornerShape(13.dp))
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(sug.title, color = AiraColors.ArcCyanBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Text(sug.subtitle, color = AiraColors.InkSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(modifier = Modifier.width(6.dp))
                MiniPill("Run", AiraColors.ArcCyan) { onRunPrompt(sug.actionPrompt) }
                Spacer(modifier = Modifier.width(4.dp))
                MiniPill("×", AiraColors.InkMuted) { onDismiss(sug.key) }
            }
        }
    }
}

/**
 * Dedicated Automation, Reminders, Dynamic Prayer/API Workflows & Self-Learning Memory Screen.
 */
@Composable
fun AutomationsAndMemoryScreen(orchestrator: AiraOrchestrator) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val exactReady = remember(tick) { orchestrator.automation.canScheduleExact() }
    val reminders = remember(tick) { orchestrator.database.activeReminders(25) }
    val rules = remember(tick) {
        orchestrator.database.listAutomationRules().filter { it.triggerKind != "temp_restore" }
    }
    val memories = remember(tick) { orchestrator.database.listStructuredMemories(30) }

    var cityLabel by remember { mutableStateOf(orchestrator.permissions.prayerLocationLabel) }
    var method by remember { mutableStateOf(orchestrator.permissions.prayerMethod) }
    var asrMode by remember { mutableStateOf(orchestrator.permissions.prayerAsrJuristic) }

    var shortcutPhrase by remember { mutableStateOf("") }
    var shortcutTarget by remember { mutableStateOf("") }

    val prayerSchedule = remember(tick, cityLabel, method, asrMode) {
        val cal = Calendar.getInstance()
        PrayerTimeCalculator.computeForDate(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            orchestrator.automation.currentPrayerConfig()
        )
    }

    val locPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            refreshFromCoarseLocation(context, orchestrator) { newCity ->
                cityLabel = newCity
                tick++
            }
        } else {
            Toast.makeText(context, "Using saved coordinates ($cityLabel).", Toast.LENGTH_SHORT).show()
        }
    }

    val fmt = remember { SimpleDateFormat("EEE, MMM d · h:mm a", Locale.getDefault()) }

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
                    Text("Automate & Memory", color = AiraColors.InkPrimary, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text(
                        if (exactReady) "Exact Alarm Engine Ready · Zero-LLM background triggers"
                        else "Approximate mode — tap Exact Alarms to grant punctual wakeups",
                        color = if (exactReady) AiraColors.EmeraldOk else AiraColors.AmberCaution,
                        fontSize = 11.5.sp
                    )
                }
                if (!exactReady && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MiniPill("Exact Alarms", AiraColors.AmberCaution) {
                        try {
                            context.startActivity(
                                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                                    .setData(Uri.parse("package:${context.packageName}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        // 1. Active Reminders & Dynamic Rules
        item {
            CardBox("Active Reminders & Dynamic Workflows (${reminders.size + rules.size})") {
                if (reminders.isEmpty() && rules.isEmpty()) {
                    Text(
                        "Say \"Remind me in 20 minutes to call Mom\" or \"Remind me 15 minutes before Maghrib every day\" — or add a quick dynamic template below.",
                        color = AiraColors.InkSecondary,
                        fontSize = 12.sp
                    )
                }
                reminders.forEach { rem ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(AiraColors.SlateElevated)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rem.title, color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("Due: ${fmt.format(Date(rem.dueAtMs))}", color = AiraColors.ArcCyanBright, fontSize = 11.sp)
                        }
                        MiniPill("Delete", AiraColors.CoralAlert) {
                            orchestrator.database.deleteReminder(rem.id)
                            tick++
                        }
                    }
                }
                rules.forEach { rule ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(AiraColors.SlateElevated)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.name, color = AiraColors.InkPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            val nextTxt = if (rule.enabled && rule.nextRunAtMs > 0) fmt.format(Date(rule.nextRunAtMs)) else "Paused"
                            Text("${rule.triggerKind} · Next: $nextTxt", color = AiraColors.InkSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = rule.enabled,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = AiraColors.ObsidianVoid,
                                checkedTrackColor = AiraColors.ArcCyan
                            ),
                            onCheckedChange = { on ->
                                orchestrator.automation.toggleRule(rule.id, on)
                                tick++
                            }
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        MiniPill("×", AiraColors.CoralAlert) {
                            orchestrator.automation.deleteRule(rule.id)
                            tick++
                        }
                    }
                }

                // 1-tap starter templates
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MiniPill("+ Fajr -20m Alarm", AiraColors.ArcCyan) {
                        orchestrator.automation.registerApprovedRule(
                            AutomationRuleDraft(
                                name = "Fajr Wake-Up (-20m)",
                                triggerKind = "dynamic_prayer",
                                prayerName = "fajr",
                                offsetMinutes = -20,
                                recurrence = "daily",
                                actionToolId = "alarm.create",
                                actionArgs = mapOf("label" to "Fajr prayer in 20 minutes")
                            )
                        )
                        tick++
                    }
                    MiniPill("+ Maghrib -15m", AiraColors.ArcCyan) {
                        orchestrator.automation.registerApprovedRule(
                            AutomationRuleDraft(
                                name = "Maghrib Reminder (-15m)",
                                triggerKind = "dynamic_prayer",
                                prayerName = "maghrib",
                                offsetMinutes = -15,
                                recurrence = "daily",
                                actionArgs = mapOf("label" to "Maghrib prayer in 15 minutes")
                            )
                        )
                        tick++
                    }
                    MiniPill("+ Sunset Alert", AiraColors.EmeraldOk) {
                        orchestrator.automation.registerApprovedRule(
                            AutomationRuleDraft(
                                name = "Daily Sunset",
                                triggerKind = "dynamic_solar",
                                prayerName = "maghrib",
                                offsetMinutes = 0,
                                recurrence = "daily",
                                actionArgs = mapOf("label" to "Sunset time")
                            )
                        )
                        tick++
                    }
                }
            }
        }

        // 2. Dynamic Solar & Prayer Reference Provider
        item {
            CardBox("Dynamic Solar & Prayer Schedule ($cityLabel)") {
                Text(
                    "Fajr ${prayerSchedule.formatHm(prayerSchedule.fajrMinOfDay)} · Sunrise ${prayerSchedule.formatHm(prayerSchedule.sunriseMinOfDay)} · Dhuhr ${prayerSchedule.formatHm(prayerSchedule.dhuhrMinOfDay)}",
                    color = AiraColors.InkPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    "Asr ${prayerSchedule.formatHm(prayerSchedule.asrMinOfDay)} · Maghrib ${prayerSchedule.formatHm(prayerSchedule.maghribMinOfDay)} · Isha ${prayerSchedule.formatHm(prayerSchedule.ishaMinOfDay)}",
                    color = AiraColors.ArcCyanBright,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium
                )

                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("KARACHI", "MWL", "ISNA", "UMM_AL_QURA").forEach { m ->
                        MiniPill(m, if (method == m) AiraColors.EmeraldOk else AiraColors.InkMuted) {
                            method = m
                            orchestrator.permissions.prayerMethod = m
                            orchestrator.automation.reconcileAll("prayer_method_changed")
                            tick++
                        }
                    }
                    MiniPill(asrMode, AiraColors.ArcCyan) {
                        asrMode = if (asrMode == "SHAFII") "HANAFI" else "SHAFII"
                        orchestrator.permissions.prayerAsrJuristic = asrMode
                        orchestrator.automation.reconcileAll("asr_changed")
                        tick++
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = cityLabel,
                        onValueChange = { cityLabel = it },
                        label = { Text("Location Label") },
                        singleLine = true,
                        colors = fieldColors(),
                        modifier = Modifier.weight(1f)
                    )
                    MiniPill("Save", AiraColors.ArcCyan) {
                        orchestrator.permissions.prayerLocationLabel = cityLabel
                        tick++
                    }
                    MiniPill("GPS Sync", AiraColors.EmeraldOk) {
                        val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        if (hasLoc) {
                            refreshFromCoarseLocation(context, orchestrator) { newCity ->
                                cityLabel = newCity
                                tick++
                            }
                        } else {
                            locPerm.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                        }
                    }
                }
            }
        }

        // 3. Self-Learning Shortcuts, Corrections & Encrypted Memory
        item {
            CardBox("Learned Shortcuts & Encrypted Memory (${memories.size})") {
                Text(
                    "Teach AYRA your own phrases offline (e.g. \"prayer mode\" -> \"put phone on vibrate for 25 minutes\").",
                    color = AiraColors.InkSecondary,
                    fontSize = 11.5.sp
                )
                OutlinedTextField(
                    value = shortcutPhrase,
                    onValueChange = { shortcutPhrase = it },
                    label = { Text("When I say… (e.g. prayer mode)") },
                    singleLine = true,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = shortcutTarget,
                    onValueChange = { shortcutTarget = it },
                    label = { Text("AYRA should run… (e.g. put phone on vibrate for 25 minutes)") },
                    singleLine = true,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    enabled = shortcutPhrase.isNotBlank() && shortcutTarget.isNotBlank(),
                    onClick = {
                        val trig = MemoryAndLearningEngine.normalizePhrase(shortcutPhrase)
                        val cmd = shortcutTarget.trim()
                        orchestrator.database.saveStructuredMemory(
                            ModelProposal.MemoryProposal(
                                kind = MemoryKind.ALIAS,
                                content = "When you say \"$trig\" -> $cmd",
                                triggerPhrase = trig,
                                targetCommand = cmd,
                                sensitivity = MemoryAndLearningEngine.classifySensitivity(cmd)
                            )
                        )
                        shortcutPhrase = ""
                        shortcutTarget = ""
                        tick++
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AiraColors.ArcCyan, contentColor = AiraColors.ObsidianVoid)
                ) {
                    Text("Save Learned Shortcut", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }

                memories.forEach { rec ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(11.dp))
                            .background(AiraColors.SlateElevated)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val sensTag = if (rec.sensitivity == MemorySensitivity.LOCAL_ONLY_SENSITIVE) " · LOCAL-ONLY ENCRYPTED" else ""
                            Text("${rec.kind.name}$sensTag", color = AiraColors.ArcCyanBright, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            Text(rec.content, color = AiraColors.InkPrimary, fontSize = 12.5.sp)
                        }
                        MiniPill("×", AiraColors.CoralAlert) {
                            orchestrator.database.deleteStructuredMemory(rec.id)
                            tick++
                        }
                    }
                }
            }
        }
    }
}

private fun refreshFromCoarseLocation(
    context: Context,
    orchestrator: AiraOrchestrator,
    onUpdated: (String) -> Unit
) {
    try {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val loc = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstNotNullOfOrNull { p ->
                try { lm.getLastKnownLocation(p) } catch (_: SecurityException) { null }
            }
        if (loc != null) {
            orchestrator.permissions.prayerLatitude = loc.latitude
            orchestrator.permissions.prayerLongitude = loc.longitude
            val label = String.format(Locale.US, "%.2f°N, %.2f°E", loc.latitude, loc.longitude)
            orchestrator.permissions.prayerLocationLabel = label
            orchestrator.automation.reconcileAll("coarse_location_sync")
            onUpdated(label)
            Toast.makeText(context, "Updated coordinates: $label", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "No cached OS location yet — turn on Location briefly and retry.", Toast.LENGTH_SHORT).show()
        }
    } catch (exc: Exception) {
        Toast.makeText(context, "Location sync failed: ${exc.message}", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun CardBox(title: String, content: @Composable () -> Unit) {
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
private fun MiniPill(label: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(99.dp))
            .airaPressScale(0.93f, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(label, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = AiraColors.ArcCyan,
    unfocusedBorderColor = AiraColors.GlassBorder,
    focusedTextColor = AiraColors.InkPrimary,
    unfocusedTextColor = AiraColors.InkPrimary,
    cursorColor = AiraColors.ArcCyan
)
