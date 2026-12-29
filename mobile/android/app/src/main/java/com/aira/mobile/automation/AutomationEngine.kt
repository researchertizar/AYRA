package com.aira.mobile.automation

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.aira.mobile.AiraRuntime
import com.aira.mobile.MainActivity
import com.aira.mobile.R
import com.aira.mobile.actions.PermissionStore
import com.aira.mobile.core.AutomationRuleDraft
import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.memory.AiraDatabase
import com.aira.mobile.memory.PersistedAutomationRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * General-Purpose Persistent Event & Dynamic Data Automation Runtime (Spec §8).
 *
 * Executes ALL time, recurring, dynamic-data (Azaan/prayer, solar sunrise/sunset, HTTPS JSON API),
 * and temporary-restoration ("vibrate for 1 hour") workflows locally without repeated LLM inference!
 */
class AutomationEngine(
    private val context: Context,
    private val database: AiraDatabase,
    private val permissions: PermissionStore,
    private val logger: AiraLogger
) {
    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun currentPrayerConfig(): PrayerConfig = PrayerConfig(
        latitude = permissions.prayerLatitude,
        longitude = permissions.prayerLongitude,
        locationLabel = permissions.prayerLocationLabel,
        convention = PrayerConvention.fromName(permissions.prayerMethod),
        asrJuristic = AsrJuristic.fromName(permissions.prayerAsrJuristic)
    )

    fun canScheduleExact(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { alarmManager.canScheduleExactAlarms() } catch (_: Exception) { false }
        } else {
            true
        }

    fun formatTimestamp(epochMs: Long): String =
        SimpleDateFormat("EEE, h:mm a", Locale.getDefault()).format(Date(epochMs))

    /**
     * Computes a human-readable preview before the owner approves a proposed automation rule.
     */
    fun buildApprovalPreview(draft: AutomationRuleDraft, nowMs: Long = System.currentTimeMillis()): String {
        val nextMs = computeNextRunMs(draft, nowMs)
        val exactTag = if (canScheduleExact()) "Exact schedule" else "Approximate (grant Exact Alarms in Control)"
        return when (draft.triggerKind) {
            "dynamic_prayer" -> {
                val offStr = when {
                    draft.offsetMinutes < 0 -> "${-draft.offsetMinutes} min before "
                    draft.offsetMinutes > 0 -> "${draft.offsetMinutes} min after "
                    else -> "at "
                }
                "Create daily rule '${draft.name}' ($offStr${draft.prayerName.uppercase(Locale.US)} · ${permissions.prayerLocationLabel})? Next trigger: ${formatTimestamp(nextMs)} ($exactTag)."
            }
            "dynamic_solar" ->
                "Create solar rule '${draft.name}' (${draft.prayerName.ifBlank { "sunset" }})? Next trigger: ${formatTimestamp(nextMs)} ($exactTag)."
            "dynamic_http_json" ->
                "Create live API monitor '${draft.name}' checking ${draft.jsonField} == ${draft.targetValue} on ${draft.apiUrl.take(40)}?"
            else ->
                "Create recurring rule '${draft.name}' (${draft.recurrence})? Next trigger: ${formatTimestamp(nextMs)} ($exactTag)."
        }
    }

    fun computeNextRunMs(draft: AutomationRuleDraft, nowMs: Long = System.currentTimeMillis()): Long {
        return when (draft.triggerKind) {
            "dynamic_prayer", "dynamic_solar" -> {
                val target = draft.prayerName.ifBlank { "fajr" }
                PrayerTimeCalculator.resolveNextOccurrenceMs(
                    nowMs = nowMs,
                    prayerOrSolarName = target,
                    offsetMinutes = draft.offsetMinutes,
                    config = currentPrayerConfig()
                )
            }
            "once", "temp_restore" -> {
                if (draft.delaySeconds > 0) {
                    nowMs + draft.delaySeconds * 1_000L
                } else {
                    computeNextClockTimeMs(nowMs, draft.hour24.coerceIn(0, 23), draft.minute.coerceIn(0, 59), weekdaysOnly = false)
                }
            }
            "dynamic_http_json" -> {
                // Poll approved HTTPS JSON feed every 15 minutes (deferrable check)
                nowMs + 15L * 60_000L
            }
            else -> {
                val h = if (draft.hour24 in 0..23) draft.hour24 else 8
                val m = draft.minute.coerceIn(0, 59)
                computeNextClockTimeMs(nowMs, h, m, weekdaysOnly = draft.recurrence == "weekdays")
            }
        }
    }

    fun createReminder(title: String, dueAtMs: Long): Pair<Long, Boolean> {
        val id = database.insertReminder(title, dueAtMs)
        val exact = scheduleOsAlarm(
            requestCode = REMINDER_REQ_BASE + (id % 50_000).toInt(),
            triggerAtMs = dueAtMs,
            isWakeAlarm = false,
            intent = Intent(appContext, AutomationReceiver::class.java).apply {
                action = AutomationReceiver.ACTION_FIRE_REMINDER
                putExtra(AutomationReceiver.EXTRA_ID, id)
            }
        )
        logger.i("AUTO", "Scheduled reminder #$id '$title' for ${formatTimestamp(dueAtMs)} (exact=$exact)")
        return id to exact
    }

    fun registerApprovedRule(draft: AutomationRuleDraft, nowMs: Long = System.currentTimeMillis()): PersistedAutomationRule? {
        val nextMs = computeNextRunMs(draft, nowMs)
        val id = database.upsertAutomationRule(draft, nextMs)
        val saved = database.getAutomationRule(id) ?: return null
        scheduleRuleAlarm(saved)
        logger.i("AUTO", "Registered rule #$id '${saved.name}' (${saved.triggerKind}) -> next=${formatTimestamp(nextMs)}")
        return saved
    }

    /**
     * Schedules a temporary ringer restoration rule ("put my phone on vibrate for 1 hour")
     * encoding `expectedAppliedMode:previousMode` so manual user changes in between are respected!
     */
    fun scheduleTemporaryRingerRestore(
        expectedAppliedMode: Int,
        previousMode: Int,
        durationMinutes: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val triggerAt = nowMs + durationMinutes.coerceIn(1, 1440) * 60_000L
        val draft = AutomationRuleDraft(
            name = "Restore Ringer Mode",
            triggerKind = "temp_restore",
            delaySeconds = durationMinutes * 60,
            recurrence = "once",
            actionToolId = "audio.ringer.restore_if_unchanged",
            actionArgs = mapOf("label" to "$expectedAppliedMode:$previousMode")
        )
        val id = database.upsertAutomationRule(draft, triggerAt)
        database.getAutomationRule(id)?.let { scheduleRuleAlarm(it) }
    }

    fun toggleRule(ruleId: Long, enabled: Boolean) {
        val existing = database.getAutomationRule(ruleId) ?: return
        if (!enabled) {
            cancelRuleOsAlarm(ruleId)
            database.setRuleEnabled(ruleId, false, 0L)
        } else {
            val nextMs = computeNextForSavedRule(existing, System.currentTimeMillis())
            database.setRuleEnabled(ruleId, true, nextMs)
            database.getAutomationRule(ruleId)?.let { scheduleRuleAlarm(it) }
        }
    }

    fun deleteRule(ruleId: Long) {
        cancelRuleOsAlarm(ruleId)
        database.deleteAutomationRule(ruleId)
    }

    /**
     * Reconciles every active reminder & dynamic rule on boot, timezone/clock change, or app launch.
     */
    fun reconcileAll(reason: String) {
        val now = System.currentTimeMillis()
        var scheduledCount = 0
        for (rem in database.activeReminders(50)) {
            if (rem.dueAtMs <= now - 5 * 60_000L) {
                // Missed reminder while phone was off -> deliver polite late notification once, no burst
                deliverNotification("Missed Reminder", rem.title, speakOut = false)
                database.markReminderFired(rem.id)
            } else {
                val fireAt = maxOf(rem.dueAtMs, now + 3_000L)
                scheduleOsAlarm(
                    requestCode = REMINDER_REQ_BASE + (rem.id % 50_000).toInt(),
                    triggerAtMs = fireAt,
                    isWakeAlarm = false,
                    intent = Intent(appContext, AutomationReceiver::class.java).apply {
                        action = AutomationReceiver.ACTION_FIRE_REMINDER
                        putExtra(AutomationReceiver.EXTRA_ID, rem.id)
                    }
                )
                scheduledCount++
            }
        }

        for (rule in database.listAutomationRules()) {
            if (!rule.enabled) continue
            val nextMs = if (rule.nextRunAtMs > now + 2_000L && rule.triggerKind != "dynamic_prayer" && rule.triggerKind != "dynamic_solar") {
                rule.nextRunAtMs
            } else if (rule.triggerKind == "temp_restore" && rule.nextRunAtMs <= now) {
                handleRuleTriggered(rule.id, rule.generation)
                continue
            } else {
                computeNextForSavedRule(rule, now)
            }
            database.updateRuleScheduleAndDedup(rule.id, nextMs)
            scheduleRuleAlarm(rule.copy(nextRunAtMs = nextMs))
            scheduledCount++
        }
        logger.i("AUTO", "Reconciled $scheduledCount schedules (reason=$reason)")
    }

    fun handleReminderTriggered(reminderId: Long) {
        val rem = database.getReminderById(reminderId) ?: return
        if (rem.state != "SCHEDULED") return
        database.markReminderFired(reminderId)
        database.recordAction("reminder.fire", rem.title, "Delivered scheduled reminder", "REMINDER")
        deliverNotification("AYRA Reminder", rem.title, speakOut = true)
    }

    fun handleRuleTriggered(ruleId: Long, firedGeneration: Int) {
        val rule = database.getAutomationRule(ruleId) ?: return
        if (!rule.enabled || rule.generation != firedGeneration) {
            logger.i("AUTO", "Ignored stale alarm generation for rule #$ruleId")
            return
        }
        val now = System.currentTimeMillis()
        val occurrenceMin = (if (rule.nextRunAtMs > 0) rule.nextRunAtMs else now) / 60_000L
        if (rule.lastFiredOccurrenceMin == occurrenceMin) {
            logger.i("AUTO", "Deduplicated duplicate alarm fire for rule #$ruleId")
            return
        }

        // Execute rule action locally (zero cloud LLM needed!)
        when {
            rule.triggerKind == "temp_restore" && rule.actionToolId == "audio.ringer.restore_if_unchanged" -> {
                val parts = rule.actionLabel.split(':')
                val expectedMode = parts.getOrNull(0)?.toIntOrNull()
                val prevMode = parts.getOrNull(1)?.toIntOrNull()
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (expectedMode != null && prevMode != null) {
                    if (shouldRestoreTemporaryRinger(am.ringerMode, expectedMode)) {
                        try {
                            am.ringerMode = prevMode
                            logger.i("AUTO", "Restored previous ringer mode ($prevMode)")
                        } catch (_: Exception) {}
                    } else {
                        logger.i("AUTO", "Skipped ringer restore — owner manually changed ringer in the meantime")
                    }
                }
                database.deleteAutomationRule(ruleId)
                return
            }
            rule.triggerKind == "dynamic_http_json" -> {
                val matched = checkHttpsJsonCondition(rule.apiUrl, rule.jsonField, rule.targetValue)
                if (matched) {
                    deliverNotification(rule.name, rule.actionLabel.ifBlank { "${rule.jsonField} reached ${rule.targetValue}" }, speakOut = true)
                    database.recordAction("automation.api", rule.name, "API condition matched", "API TRIGGER")
                }
            }
            else -> {
                val title = if (rule.triggerKind == "dynamic_prayer") {
                    "AYRA · ${rule.prayerName.replaceFirstChar { it.titlecase(Locale.US) }}"
                } else {
                    "AYRA · ${rule.name}"
                }
                val msg = rule.actionLabel.ifBlank { rule.name }
                deliverNotification(title, msg, speakOut = true)
                database.recordAction("automation.fire", rule.name, "Executed scheduled rule: $msg", "AUTOMATION")
            }
        }

        if (rule.recurrence == "once") {
            database.updateRuleScheduleAndDedup(ruleId, 0L, firedOccurrenceMin = occurrenceMin, enabled = false)
        } else {
            val nextMs = computeNextForSavedRule(rule, now + 61_000L)
            database.updateRuleScheduleAndDedup(ruleId, nextMs, firedOccurrenceMin = occurrenceMin)
            scheduleRuleAlarm(rule.copy(nextRunAtMs = nextMs))
            logger.i("AUTO", "Rescheduled dynamic rule #$ruleId '${rule.name}' -> ${formatTimestamp(nextMs)}")
        }
    }

    private fun computeNextForSavedRule(rule: PersistedAutomationRule, nowMs: Long): Long {
        val draft = AutomationRuleDraft(
            name = rule.name,
            triggerKind = rule.triggerKind,
            hour24 = rule.hour24,
            minute = rule.minute,
            prayerName = rule.prayerName,
            offsetMinutes = rule.offsetMinutes,
            recurrence = rule.recurrence,
            apiUrl = rule.apiUrl,
            jsonField = rule.jsonField,
            targetValue = rule.targetValue,
            actionToolId = rule.actionToolId,
            actionArgs = mapOf("label" to rule.actionLabel)
        )
        return computeNextRunMs(draft, nowMs)
    }

    private fun scheduleRuleAlarm(rule: PersistedAutomationRule) {
        if (rule.nextRunAtMs <= 0L) return
        val isWake = rule.actionToolId == "alarm.create" || rule.name.contains("wake", ignoreCase = true)
        scheduleOsAlarm(
            requestCode = RULE_REQ_BASE + (rule.id % 50_000).toInt(),
            triggerAtMs = rule.nextRunAtMs,
            isWakeAlarm = isWake && rule.triggerKind != "dynamic_http_json",
            intent = Intent(appContext, AutomationReceiver::class.java).apply {
                action = AutomationReceiver.ACTION_FIRE_RULE
                putExtra(AutomationReceiver.EXTRA_ID, rule.id)
                putExtra(AutomationReceiver.EXTRA_GENERATION, rule.generation)
            }
        )
    }

    private fun cancelRuleOsAlarm(ruleId: Long) {
        val pi = PendingIntent.getBroadcast(
            appContext,
            RULE_REQ_BASE + (ruleId % 50_000).toInt(),
            Intent(appContext, AutomationReceiver::class.java).setAction(AutomationReceiver.ACTION_FIRE_RULE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try { alarmManager.cancel(pi) } catch (_: Exception) {}
    }

    private fun scheduleOsAlarm(
        requestCode: Int,
        triggerAtMs: Long,
        isWakeAlarm: Boolean,
        intent: Intent
    ): Boolean {
        val pi = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return try {
            if (canScheduleExact()) {
                if (isWakeAlarm) {
                    val showIntent = PendingIntent.getActivity(
                        appContext,
                        requestCode,
                        Intent(appContext, MainActivity::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMs, showIntent), pi)
                } else {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                }
                true
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                false
            }
        } catch (exc: Throwable) {
            logger.w("AUTO", "Exact alarm fallback to inexact: ${exc.message}")
            try { alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) } catch (_: Exception) {}
            false
        }
    }

    private fun deliverNotification(title: String, body: String, speakOut: Boolean) {
        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    REMINDER_CHANNEL_ID,
                    "AYRA Reminders & Automations",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
            val openPi = PendingIntent.getActivity(
                appContext,
                910,
                Intent(appContext, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appContext, REMINDER_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aira_orb)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 10_000).toInt() + 4000, notif)
        } catch (_: Exception) {}

        if (speakOut) {
            try {
                AiraRuntime.voiceOut(appContext).speak("$title. $body")
            } catch (_: Exception) {}
        }
    }

    private fun checkHttpsJsonCondition(apiUrl: String, field: String, expected: String): Boolean {
        if (!apiUrl.lowercase(Locale.US).startsWith("https://") || field.isBlank()) return false
        return try {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = false
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return false
            }
            val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(32_768) }
            conn.disconnect()
            val m = Regex("\"${Regex.escape(field)}\"\\s*:\\s*\"?([^\",}\\s]+)\"?").find(raw)
            m?.groupValues?.get(1)?.equals(expected, ignoreCase = true) == true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val REMINDER_CHANNEL_ID = "ayra_reminders_high"
        private const val REMINDER_REQ_BASE = 20_000
        private const val RULE_REQ_BASE = 80_000

        fun shouldRestoreTemporaryRinger(currentRingerMode: Int, expectedAyraAppliedMode: Int): Boolean =
            currentRingerMode == expectedAyraAppliedMode

        fun computeNextClockTimeMs(
            nowMs: Long,
            hour24: Int,
            minute: Int,
            weekdaysOnly: Boolean,
            timeZone: TimeZone = TimeZone.getDefault()
        ): Long {
            val cal = Calendar.getInstance(timeZone).apply {
                timeInMillis = nowMs
                set(Calendar.HOUR_OF_DAY, hour24)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (cal.timeInMillis <= nowMs + 5_000L) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            if (weekdaysOnly) {
                while (cal.get(Calendar.DAY_OF_WEEK) in setOf(Calendar.SATURDAY, Calendar.SUNDAY)) {
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            return cal.timeInMillis
        }
    }
}

/**
 * Explicit non-exported/system-event alarm & schedule reconciliation receiver (Spec §2.3 & §8.2).
 */
class AutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val engine = AiraRuntime.orchestrator(context).automation
                when (act) {
                    ACTION_FIRE_REMINDER -> {
                        val id = intent.getLongExtra(EXTRA_ID, -1L)
                        if (id > 0) engine.handleReminderTriggered(id)
                    }
                    ACTION_FIRE_RULE -> {
                        val id = intent.getLongExtra(EXTRA_ID, -1L)
                        val gen = intent.getIntExtra(EXTRA_GENERATION, 1)
                        if (id > 0) engine.handleRuleTriggered(id, gen)
                    }
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                        engine.reconcileAll("receiver:${act.substringAfterLast('.')}")
                    }
                }
            } catch (exc: Throwable) {
                try { AiraRuntime.logger(context).e("AUTO", "AutomationReceiver error", exc) } catch (_: Exception) {}
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_FIRE_REMINDER = "com.aira.mobile.action.FIRE_REMINDER"
        const val ACTION_FIRE_RULE = "com.aira.mobile.action.FIRE_RULE"
        const val EXTRA_ID = "extra_item_id"
        const val EXTRA_GENERATION = "extra_rule_generation"
    }
}
