package com.aira.mobile.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.diagnostics.LogLevel
import com.aira.mobile.memory.ActionAuditEntry
import com.aira.mobile.memory.ChatEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class LogsSubTab(val label: String) {
    CHATS("Chats"),
    ACTIONS("Actions"),
    SYSTEM("System Logs")
}

@Composable
fun HistoryAndLogsScreen(orchestrator: AiraOrchestrator) {
    val context = LocalContext.current
    val logger = orchestrator.logger
    val logVersion by logger.version.collectAsState()
    val msgVersion by orchestrator.messageVersion.collectAsState()

    var subTab by remember { mutableStateOf(LogsSubTab.SYSTEM) }
    var searchQuery by remember { mutableStateOf("") }
    var tagFilter by remember { mutableStateOf("ALL") }
    var errorOnly by remember { mutableStateOf(false) }

    var chatEntries by remember { mutableStateOf<List<ChatEntry>>(emptyList()) }
    var actionEntries by remember { mutableStateOf<List<ActionAuditEntry>>(emptyList()) }

    val logRecords = remember(logVersion, tagFilter, errorOnly) {
        logger.recent(
            limit = 250,
            minLevel = if (errorOnly) LogLevel.WARN else LogLevel.INFO,
            tagFilter = tagFilter
        )
    }

    LaunchedEffect(subTab, searchQuery, msgVersion) {
        if (subTab == LogsSubTab.CHATS) {
            chatEntries = orchestrator.database.searchMessages(searchQuery, limit = 150)
        } else if (subTab == LogsSubTab.ACTIONS) {
            actionEntries = orchestrator.database.recentActions(limit = 150)
        }
    }

    val timeFmt = remember { SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "History & Logs",
                    color = AiraColors.InkPrimary,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Full audit trail of chats, actions & device diagnostics",
                    color = AiraColors.InkSecondary,
                    fontSize = 11.5.sp
                )
            }
        }

        // Sub-tab segmented switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(AiraColors.SlateSurface)
                .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(14.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LogsSubTab.entries.forEach { tab ->
                val active = tab == subTab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (active) AiraColors.ArcCyan.copy(alpha = 0.16f) else Color.Transparent)
                        .airaPressScale(0.95f) { subTab = tab }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tab.label,
                        color = if (active) AiraColors.ArcCyanBright else AiraColors.InkMuted,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                    )
                }
            }
        }

        when (subTab) {
            LogsSubTab.CHATS -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(AiraColors.SlateElevated)
                            .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text("Search conversations…", color = AiraColors.InkMuted, fontSize = 12.5.sp)
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            textStyle = TextStyle(color = AiraColors.InkPrimary, fontSize = 12.5.sp),
                            singleLine = true,
                            cursorBrush = SolidColor(AiraColors.ArcCyan),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    SmallActionPill("Export", AiraColors.ArcCyan) {
                        val text = chatEntries.reversed().joinToString("\n\n") {
                            val who = if (it.role == "user") "You" else "AIRA"
                            "[${timeFmt.format(Date(it.createdAt))}] $who: ${it.text}"
                        }
                        shareText(context, "AIRA Chat History", text.ifBlank { "No saved chats yet." })
                    }
                    SmallActionPill("Clear", AiraColors.CoralAlert) {
                        orchestrator.clearChatHistory()
                        chatEntries = emptyList()
                    }
                }

                if (chatEntries.isEmpty()) {
                    EmptyPane("No matching messages yet.")
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 12.dp)
                    ) {
                        items(chatEntries, key = { it.id }) { entry ->
                            val isUser = entry.role == "user"
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(AiraColors.SlateSurface)
                                    .border(1.dp, if (isUser) AiraColors.ArcCyan.copy(alpha = 0.3f) else AiraColors.GlassBorder, RoundedCornerShape(14.dp))
                                    .clickable { copyToClipboard(context, "AIRA message", entry.text) }
                                    .padding(11.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        text = if (isUser) "YOU" else (entry.badge ?: "AIRA"),
                                        color = if (isUser) AiraColors.ArcCyanBright else AiraColors.EmeraldOk,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = timeFmt.format(Date(entry.createdAt)),
                                        color = AiraColors.InkMuted,
                                        fontSize = 10.sp
                                    )
                                }
                                Text(
                                    text = entry.text,
                                    color = AiraColors.InkPrimary,
                                    fontSize = 12.5.sp,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }
                }
            }

            LogsSubTab.ACTIONS -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${actionEntries.size} recorded actions",
                        color = AiraColors.InkSecondary,
                        fontSize = 12.sp
                    )
                    SmallActionPill("Clear Actions", AiraColors.CoralAlert) {
                        orchestrator.database.clearActions()
                        actionEntries = emptyList()
                    }
                }

                if (actionEntries.isEmpty()) {
                    EmptyPane("Actions you trigger (flashlight, apps, calls, screen reads) appear here.")
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(bottom = 12.dp)
                    ) {
                        items(actionEntries, key = { it.id }) { act ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(AiraColors.SlateSurface)
                                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(14.dp))
                                    .padding(11.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        "${act.tool} · ${act.statusBadge}",
                                        color = AiraColors.ArcCyanBright,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        timeFmt.format(Date(act.createdAt)),
                                        color = AiraColors.InkMuted,
                                        fontSize = 10.sp
                                    )
                                }
                                Text(
                                    "\"${act.triggerText}\"",
                                    color = AiraColors.InkSecondary,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    act.outcomeSummary,
                                    color = AiraColors.InkPrimary,
                                    fontSize = 12.5.sp
                                )
                            }
                        }
                    }
                }
            }

            LogsSubTab.SYSTEM -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("ALL", "WAKE", "AUDIO", "LLM", "ACTION", "SERVICE", "VOSK").forEach { tag ->
                        val active = tagFilter == tag && !errorOnly
                        SmallActionPill(tag, if (active) AiraColors.ArcCyan else AiraColors.InkMuted) {
                            errorOnly = false
                            tagFilter = tag
                        }
                    }
                    SmallActionPill("WARN/ERR", if (errorOnly) AiraColors.AmberCaution else AiraColors.InkMuted) {
                        errorOnly = !errorOnly
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${logRecords.size} events · aira.log",
                        color = AiraColors.InkSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f)
                    )
                    SmallActionPill("Copy", AiraColors.ArcCyan) {
                        copyToClipboard(context, "AIRA logs", logger.exportText())
                    }
                    SmallActionPill("Share", AiraColors.EmeraldOk) {
                        shareText(context, "AIRA Diagnostic Log (aira.log)", logger.exportText().ifBlank { "Log file is empty." })
                    }
                    SmallActionPill("Clear", AiraColors.CoralAlert) {
                        logger.clear()
                    }
                }

                if (logRecords.isEmpty()) {
                    EmptyPane("No diagnostic events match the current filter.")
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        contentPadding = PaddingValues(bottom = 12.dp)
                    ) {
                        items(logRecords.size) { idx ->
                            val rec = logRecords[idx]
                            val levelColor = when (rec.level) {
                                LogLevel.ERROR -> AiraColors.CoralAlert
                                LogLevel.WARN -> AiraColors.AmberCaution
                                LogLevel.INFO -> AiraColors.ArcCyan
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF080D16))
                                    .border(1.dp, AiraColors.GlassBorder, RoundedCornerShape(10.dp))
                                    .clickable { copyToClipboard(context, "Log entry", rec.formatLine()) }
                                    .padding(horizontal = 10.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = rec.formatLine(),
                                    color = levelColor,
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.5.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyPane(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = AiraColors.InkMuted,
            fontSize = 12.5.sp
        )
    }
}

@Composable
private fun SmallActionPill(
    label: String,
    color: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(99.dp))
            .airaPressScale(0.93f, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(label, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
}

private fun shareText(context: Context, title: String, content: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, content)
    }
    try {
        context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        Toast.makeText(context, "No sharing app found.", Toast.LENGTH_SHORT).show()
    }
}
