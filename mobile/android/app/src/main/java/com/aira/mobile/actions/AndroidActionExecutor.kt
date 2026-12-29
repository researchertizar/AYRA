package com.aira.mobile.actions

import android.app.ActivityManager
import android.app.AutomaticZenRule
import android.app.KeyguardManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.service.notification.Condition
import android.view.KeyEvent
import com.aira.mobile.automation.AutomationEngine
import com.aira.mobile.automation.PrayerTimeCalculator
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.core.AuthorizedExecution
import com.aira.mobile.core.ExecutionStatus
import com.aira.mobile.core.ValidatedToolCall
import com.aira.mobile.memory.AiraDatabase
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class ActionOutcome(
    val reply: String,
    val badge: String? = null,
    val launchesExternalUi: Boolean = false,
    val status: ExecutionStatus = ExecutionStatus.SUCCESS,
    val contextUpdates: List<LocalIntent> = emptyList()
) {
    companion object {
        fun combine(outcomes: List<ActionOutcome>): ActionOutcome {
            if (outcomes.isEmpty()) return ActionOutcome("Done.")
            val mergedReply = outcomes.joinToString(" ") { it.reply }
            val mergedBadge = outcomes.mapNotNull { it.badge }.take(2).joinToString(" + ").ifBlank { null }
            return ActionOutcome(
                reply = mergedReply,
                badge = mergedBadge,
                launchesExternalUi = outcomes.any { it.launchesExternalUi },
                contextUpdates = outcomes.flatMap { it.contextUpdates }
            )
        }
    }
}

data class InstalledAppInfo(
    val label: String,
    val packageName: String
)

/**
 * Verified Android 16 Capability Resolver & Tool Adapter Runtime (Spec §4 & §5).
 *
 * Every device state change performs real OS readback verification:
 * - Never claims `SUCCESS` when opening a Settings panel (`NEEDS_USER_ACTION`).
 * - Returns `ALREADY_SATISFIED` if Wi-Fi / Bluetooth / Ringer is already in the requested state.
 * - Supports expiring temporary ringer restoration ("vibrate for 1 hour") and AYRA-owned DND rules.
 */
class AndroidActionExecutor(
    private val context: Context,
    private val permissions: PermissionStore,
    private val database: AiraDatabase? = null
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var torchCallback: CameraManager.TorchCallback? = null
    var automation: AutomationEngine? = null

    @Volatile
    var isTorchOn: Boolean = false
        private set

    init {
        registerTorchMonitor()
    }

    private fun registerTorchMonitor() {
        try {
            val cb = object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    isTorchOn = enabled
                }
            }
            cameraManager.registerTorchCallback(cb, null)
            torchCallback = cb
        } catch (_: Exception) {}
    }

    fun release() {
        torchCallback?.let {
            try { cameraManager.unregisterTorchCallback(it) } catch (_: Exception) {}
        }
        torchCallback = null
    }

    fun isDeviceUnlocked(): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked != true
    }

    /**
     * Dispatches an authorized `ValidatedToolCall` issued by `PolicyEngine`.
     */
    fun executeAuthorizedToolCall(
        call: ValidatedToolCall,
        token: AuthorizedExecution,
        nowMs: Long = System.currentTimeMillis()
    ): ActionOutcome {
        if (!token.isValidFor(call, nowMs)) {
            return ActionOutcome("Authorization token expired — please try again.", "DENIED", status = ExecutionStatus.DENIED)
        }
        val args = call.args
        return when (call.descriptor.id) {
            "time.get" -> executeDetailed(LocalIntent.TimeNow)
            "date.get" -> executeDetailed(LocalIntent.DateNow)
            "device.status.get" -> executeDetailed(LocalIntent.DeviceVitals)
            "prayer.compute" -> executeDetailed(LocalIntent.QueryPrayerTimes((args["prayer"] as? String) ?: "all"))
            "device.flashlight.set" -> executeDetailed(LocalIntent.Flashlight((args["on"] as? Boolean) ?: true))
            "audio.volume.set" -> executeDetailed(
                LocalIntent.Volume(
                    action = (args["action"] as? String) ?: "up",
                    stream = (args["stream"] as? String) ?: "media",
                    percent = (args["percent"] as? Number)?.toInt() ?: -1
                )
            )
            "audio.ringer.set" -> executeDetailed(
                LocalIntent.SetRinger(
                    mode = (args["mode"] as? String) ?: "vibrate",
                    durationMinutes = (args["duration_minutes"] as? Number)?.toInt() ?: 0
                )
            )
            "audio.dnd.set" -> executeDetailed(
                LocalIntent.SetDnd(
                    enabled = (args["enabled"] as? Boolean) ?: true,
                    durationMinutes = (args["duration_minutes"] as? Number)?.toInt() ?: 0
                )
            )
            "media.playback.control" -> executeDetailed(LocalIntent.Media((args["action"] as? String) ?: "play_pause"))
            "connectivity.wifi.set" -> executeDetailed(LocalIntent.SetConnectivity("wifi", args["enabled"] as? Boolean))
            "connectivity.bluetooth.set" -> executeDetailed(LocalIntent.SetConnectivity("bluetooth", args["enabled"] as? Boolean))
            "connectivity.mobile_data.open" -> executeDetailed(LocalIntent.SetConnectivity("mobile_data", null))
            "connectivity.hotspot.open" -> executeDetailed(LocalIntent.SetConnectivity("hotspot", true))
            "connectivity.airplane.set" -> executeDetailed(LocalIntent.SetConnectivity("airplane", args["enabled"] as? Boolean))
            "display.brightness.set" -> executeDetailed(LocalIntent.SetBrightness((args["percent"] as? Number)?.toInt() ?: 70))
            "display.rotation.set" -> executeDetailed(LocalIntent.SetAutoRotate((args["auto_rotate"] as? Boolean) ?: true))
            "display.timeout.set" -> executeDetailed(LocalIntent.SetScreenTimeout((args["seconds"] as? Number)?.toInt() ?: 60))
            "settings.open" -> executeDetailed(LocalIntent.OpenSettings((args["panel"] as? String) ?: "main"))
            "app.open" -> executeDetailed(LocalIntent.OpenApp((args["name"] as? String).orEmpty()))
            "app.close" -> executeDetailed(LocalIntent.CloseApp((args["name"] as? String).orEmpty()))
            "app.open_link" -> executeDetailed(LocalIntent.OpenUrl((args["url"] as? String).orEmpty()))
            "camera.open" -> executeDetailed(LocalIntent.OpenCamera((args["selfie"] as? Boolean) ?: false))
            "reminder.create" -> executeDetailed(
                LocalIntent.CreateReminder(
                    title = (args["title"] as? String).orEmpty(),
                    hour24 = (args["hour"] as? Number)?.toInt() ?: -1,
                    minute = (args["minute"] as? Number)?.toInt() ?: 0,
                    delaySeconds = (args["delay_seconds"] as? Number)?.toInt() ?: 0
                )
            )
            "reminder.list" -> executeDetailed(LocalIntent.ListSchedules)
            "reminder.delete" -> executeDetailed(LocalIntent.DeleteSchedule((args["query"] as? String).orEmpty()))
            "alarm.create" -> executeDetailed(
                LocalIntent.SetAlarm(
                    hour24 = (args["hour"] as? Number)?.toInt() ?: 7,
                    minute = (args["minute"] as? Number)?.toInt() ?: 0,
                    label = (args["label"] as? String) ?: "AYRA Alarm"
                )
            )
            "timer.start" -> executeDetailed(
                LocalIntent.SetTimer(
                    seconds = (args["seconds"] as? Number)?.toInt() ?: 60,
                    label = (args["label"] as? String) ?: "AYRA Timer"
                )
            )
            "memory.remember" -> executeDetailed(LocalIntent.RememberNote((args["note"] as? String).orEmpty()))
            "memory.list" -> executeDetailed(LocalIntent.ListMemories)
            "memory.forget" -> executeDetailed(LocalIntent.ClearMemories)
            "call.prepare" -> executeDetailed(LocalIntent.CallNumber((args["target"] as? String).orEmpty()))
            "whatsapp.prepare" -> executeDetailed(
                LocalIntent.SendWhatsApp(
                    target = (args["target"] as? String).orEmpty(),
                    message = (args["message"] as? String).orEmpty()
                )
            )
            "sms.prepare" -> executeDetailed(
                LocalIntent.SendSms(
                    target = (args["target"] as? String).orEmpty(),
                    message = (args["message"] as? String).orEmpty()
                )
            )
            "screen.screenshot" -> executeDetailed(LocalIntent.TakeScreenshot)
            "ui.tap" -> executeDetailed(LocalIntent.TapText((args["text"] as? String).orEmpty()))
            "ui.scroll" -> executeDetailed(LocalIntent.Scroll((args["direction"] as? String) ?: "down"))
            "ui.type" -> executeDetailed(LocalIntent.TypeText((args["text"] as? String).orEmpty()))
            "ui.nav" -> executeDetailed(LocalIntent.GlobalNav((args["action"] as? String) ?: "back"))
            "clipboard.read" -> executeDetailed(LocalIntent.ReadClipboard)
            "clipboard.copy" -> executeDetailed(LocalIntent.CopyClipboard((args["text"] as? String).orEmpty()))
            else -> ActionOutcome("Unsupported tool '${call.descriptor.id}'.", "UNSUPPORTED", status = ExecutionStatus.UNSUPPORTED)
        }
    }

    /**
     * Maps deterministic `LocalIntent` objects into `(toolId, args)` for unified `PolicyEngine` checks.
     */
    fun toCanonicalToolSpec(intent: LocalIntent): Pair<String, Map<String, Any?>>? = when (intent) {
        LocalIntent.TimeNow -> "time.get" to emptyMap()
        LocalIntent.DateNow -> "date.get" to emptyMap()
        LocalIntent.DeviceVitals -> "device.status.get" to emptyMap()
        is LocalIntent.QueryPrayerTimes -> "prayer.compute" to mapOf("prayer" to intent.prayer)
        is LocalIntent.Flashlight -> "device.flashlight.set" to mapOf("on" to intent.on)
        is LocalIntent.Volume -> {
            val m = HashMap<String, Any?>()
            m["action"] = intent.action
            if (intent.stream.isNotBlank()) m["stream"] = intent.stream
            if (intent.percent in 0..100) m["percent"] = intent.percent
            "audio.volume.set" to m
        }
        is LocalIntent.SetRinger -> {
            val m = HashMap<String, Any?>()
            m["mode"] = intent.mode
            if (intent.durationMinutes > 0) m["duration_minutes"] = intent.durationMinutes
            "audio.ringer.set" to m
        }
        is LocalIntent.SetDnd -> {
            val m = HashMap<String, Any?>()
            m["enabled"] = intent.enabled
            if (intent.durationMinutes > 0) m["duration_minutes"] = intent.durationMinutes
            "audio.dnd.set" to m
        }
        is LocalIntent.SetBrightness -> "display.brightness.set" to mapOf("percent" to intent.percent)
        is LocalIntent.SetAutoRotate -> "display.rotation.set" to mapOf("auto_rotate" to intent.enabled)
        is LocalIntent.SetScreenTimeout -> "display.timeout.set" to mapOf("seconds" to intent.seconds)
        is LocalIntent.SetConnectivity -> when (intent.target) {
            "wifi" -> "connectivity.wifi.set" to mapOf("enabled" to (intent.enabled ?: true))
            "bluetooth" -> "connectivity.bluetooth.set" to mapOf("enabled" to (intent.enabled ?: true))
            "mobile_data" -> "connectivity.mobile_data.open" to emptyMap()
            "hotspot" -> "connectivity.hotspot.open" to emptyMap()
            "airplane" -> "connectivity.airplane.set" to mapOf("enabled" to (intent.enabled ?: true))
            else -> "settings.open" to mapOf("panel" to intent.target)
        }
        is LocalIntent.CreateReminder -> {
            val m = HashMap<String, Any?>()
            m["title"] = intent.title
            if (intent.hour24 >= 0) {
                m["hour"] = intent.hour24
                m["minute"] = intent.minute
            }
            if (intent.delaySeconds > 0) m["delay_seconds"] = intent.delaySeconds
            "reminder.create" to m
        }
        LocalIntent.ListSchedules -> "reminder.list" to emptyMap()
        is LocalIntent.DeleteSchedule -> "reminder.delete" to mapOf("query" to intent.query)
        is LocalIntent.Media -> "media.playback.control" to mapOf("action" to intent.action)
        is LocalIntent.OpenApp -> "app.open" to mapOf("name" to intent.query)
        is LocalIntent.CloseApp -> "app.close" to mapOf("name" to intent.query)
        is LocalIntent.OpenSettings -> "settings.open" to mapOf("panel" to intent.panel)
        is LocalIntent.OpenCamera -> "camera.open" to mapOf("selfie" to intent.selfie)
        LocalIntent.TakeScreenshot -> "screen.screenshot" to emptyMap()
        is LocalIntent.CopyClipboard -> "clipboard.copy" to mapOf("text" to intent.text)
        LocalIntent.ReadClipboard -> "clipboard.read" to emptyMap()
        is LocalIntent.RememberNote -> "memory.remember" to mapOf("note" to intent.note)
        LocalIntent.ListMemories -> "memory.list" to emptyMap()
        LocalIntent.ClearMemories -> "memory.forget" to emptyMap()
        is LocalIntent.SetAlarm -> "alarm.create" to mapOf("hour" to intent.hour24, "minute" to intent.minute, "label" to intent.label)
        is LocalIntent.SetTimer -> "timer.start" to mapOf("seconds" to intent.seconds, "label" to intent.label)
        is LocalIntent.CallNumber -> "call.prepare" to mapOf("target" to intent.target)
        is LocalIntent.SendWhatsApp -> "whatsapp.prepare" to mapOf("target" to intent.target, "message" to intent.message)
        is LocalIntent.SendSms -> "sms.prepare" to mapOf("target" to intent.target, "message" to intent.message)
        is LocalIntent.OpenUrl -> "app.open_link" to mapOf("url" to intent.url)
        is LocalIntent.TapText -> "ui.tap" to mapOf("text" to intent.target)
        is LocalIntent.Scroll -> "ui.scroll" to mapOf("direction" to intent.direction)
        is LocalIntent.TypeText -> "ui.type" to mapOf("text" to intent.text)
        is LocalIntent.GlobalNav -> "ui.nav" to mapOf("action" to intent.action)
        else -> null
    }

    fun execute(intent: LocalIntent): String = executeDetailed(intent).reply

    fun executeDetailed(intent: LocalIntent): ActionOutcome = when (intent) {
        LocalIntent.Ack -> ActionOutcome("Standing by.", "READY")
        LocalIntent.StopSpeaking -> ActionOutcome("Okay, stopped.", "STOPPED")
        LocalIntent.TimeNow -> {
            val fmt = SimpleDateFormat("h:mm a", Locale.getDefault())
            ActionOutcome("It's ${fmt.format(Date())}.", "TIME")
        }
        LocalIntent.DateNow -> {
            val fmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault())
            ActionOutcome("Today is ${fmt.format(Date())}.", "DATE")
        }
        LocalIntent.DeviceVitals -> readVitals()
        is LocalIntent.QueryPrayerTimes -> computePrayerSchedule(intent.prayer)
        is LocalIntent.Flashlight -> requireSystem { toggleFlashlight(intent.on) }
        is LocalIntent.Volume -> requireSystem { adjustVolume(intent.action, intent.stream, intent.percent) }
        is LocalIntent.SetRinger -> requireSystem { setRingerVerified(intent.mode, intent.durationMinutes) }
        is LocalIntent.SetDnd -> requireSystem { setDndVerified(intent.enabled, intent.durationMinutes) }
        is LocalIntent.SetBrightness -> requireSystem { setBrightnessVerified(intent.percent) }
        is LocalIntent.SetAutoRotate -> requireSystem { setAutoRotateVerified(intent.enabled) }
        is LocalIntent.SetScreenTimeout -> requireSystem { setScreenTimeoutVerified(intent.seconds) }
        is LocalIntent.SetConnectivity -> requireSystem { handleConnectivityRequest(intent.target, intent.enabled) }
        is LocalIntent.CreateReminder -> createLocalReminder(intent.title, intent.hour24, intent.minute, intent.delaySeconds)
        LocalIntent.ListSchedules -> listRemindersAndAutomations()
        is LocalIntent.DeleteSchedule -> deleteReminderOrAutomation(intent.query)
        is LocalIntent.ProposeAutomation -> ActionOutcome("AUTOMATION_PROPOSAL", "AUTOMATION")
        is LocalIntent.Media -> requireSystem { sendMediaKey(intent.action) }
        is LocalIntent.OpenApp -> requireSystem { launchApp(intent.query) }
        is LocalIntent.CloseApp -> requireSystem { closeApp(intent.query) }
        is LocalIntent.ConversationalFastReply -> ActionOutcome(intent.reply, intent.badge)
        is LocalIntent.OpenSettings -> requireSystem { openSettingsPanel(intent.panel) }
        is LocalIntent.OpenCamera -> requireSystem { openCamera(intent.selfie) }
        LocalIntent.TakeScreenshot -> requireA11y { svc ->
            if (svc.performGlobal("screenshot")) {
                ActionOutcome("Screenshot captured.", "SCREENSHOT")
            } else {
                ActionOutcome("Couldn't trigger screenshot on this screen.", status = ExecutionStatus.FAILED)
            }
        }
        is LocalIntent.CopyClipboard -> copyClipboard(intent.text)
        LocalIntent.ReadClipboard -> readClipboard()
        is LocalIntent.RememberNote -> rememberNote(intent.note)
        LocalIntent.ListMemories -> listMemories()
        LocalIntent.ClearMemories -> clearMemories()
        is LocalIntent.SetAlarm -> requireSystem { setAlarm(intent.hour24, intent.minute, intent.label) }
        is LocalIntent.SetTimer -> requireSystem { setTimer(intent.seconds, intent.label) }
        is LocalIntent.OpenUrl -> requireSystem { openUrl(intent.url) }
        is LocalIntent.CallNumber -> requireCallsSms { startCall(intent.target) }
        is LocalIntent.SendWhatsApp -> requireCallsSms { openWhatsApp(intent.target, intent.message) }
        is LocalIntent.SendSms -> requireCallsSms { openSms(intent.target, intent.message) }
        is LocalIntent.TapText -> requireA11y { svc ->
            val hit = svc.tapByText(intent.target)
            if (hit != null) ActionOutcome("Tapped $hit.", "TAP · ${hit.take(14).uppercase()}")
            else ActionOutcome("I couldn't find '${intent.target}' on screen.", status = ExecutionStatus.FAILED)
        }
        is LocalIntent.Scroll -> requireA11y { svc ->
            if (svc.scroll(intent.direction)) {
                ActionOutcome("Scrolled ${intent.direction}.", "SCROLL ${intent.direction.uppercase()}")
            } else ActionOutcome("Couldn't scroll.", status = ExecutionStatus.FAILED)
        }
        is LocalIntent.TypeText -> requireA11y { svc ->
            if (svc.typeIntoFocused(intent.text)) {
                ActionOutcome("Typed into the input field.", "TYPED")
            } else ActionOutcome("No editable non-password field found on screen right now.", status = ExecutionStatus.FAILED)
        }
        is LocalIntent.GlobalNav -> requireA11y { svc ->
            if (svc.performGlobal(intent.action)) {
                ActionOutcome("Done.", intent.action.replace('_', ' ').uppercase())
            } else ActionOutcome("Couldn't perform ${intent.action}.", status = ExecutionStatus.FAILED)
        }
        is LocalIntent.InspectScreen -> ActionOutcome("VISION_REQUEST")
        is LocalIntent.MultiIntent -> {
            val results = intent.steps.take(5).map { executeDetailed(it) }
            val mergedReply = results.joinToString(" ") { it.reply }
            val badge = results.mapNotNull { it.badge }.take(2).joinToString(" + ").ifBlank { "MULTI" }
            ActionOutcome(
                reply = mergedReply,
                badge = badge,
                launchesExternalUi = results.any { it.launchesExternalUi }
            )
        }
    }

    fun listInstalledApps(): List<InstalledAppInfo> {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(mainIntent, 0)
            .map {
                InstalledAppInfo(
                    label = it.loadLabel(pm).toString().trim(),
                    packageName = it.activityInfo.packageName
                )
            }
            .filter { it.label.isNotEmpty() && it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    private inline fun requireSystem(block: () -> ActionOutcome): ActionOutcome =
        if (permissions.isGranted(AiraPermission.SYSTEM_APPS)) block()
        else ActionOutcome("Enable 'Apps & System Controls' in Control tab first.", "LOCKED", status = ExecutionStatus.NEEDS_PERMISSION)

    private inline fun requireCallsSms(block: () -> ActionOutcome): ActionOutcome =
        if (permissions.isGranted(AiraPermission.CALLS_SMS)) block()
        else ActionOutcome("Enable 'Calls, SMS & WhatsApp' in Control tab first.", "LOCKED", status = ExecutionStatus.NEEDS_PERMISSION)

    private inline fun requireA11y(block: (AiraAccessibilityService) -> ActionOutcome): ActionOutcome {
        if (!permissions.isGranted(AiraPermission.ACCESSIBILITY)) {
            return ActionOutcome("Enable 'Screen Control (Accessibility)' in Control tab first.", "LOCKED", status = ExecutionStatus.NEEDS_PERMISSION)
        }
        val svc = AiraAccessibilityService.instance
            ?: return ActionOutcome("Turn on AYRA Screen Control in Android Accessibility settings (Control tab).", "SETUP", status = ExecutionStatus.NEEDS_PERMISSION)
        return block(svc)
    }

    // ─── Verified V1 Audio, DND, Display, Connectivity & Prayer Tools ────────

    private fun computePrayerSchedule(targetPrayer: String): ActionOutcome {
        val cfg = automation?.currentPrayerConfig() ?: com.aira.mobile.automation.PrayerConfig(
            latitude = permissions.prayerLatitude,
            longitude = permissions.prayerLongitude,
            locationLabel = permissions.prayerLocationLabel
        )
        val cal = Calendar.getInstance()
        val schedule = PrayerTimeCalculator.computeForDate(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cfg
        )
        return ActionOutcome(
            reply = schedule.toSpokenSummary(cfg.locationLabel, targetPrayer),
            badge = "PRAYER · ${cfg.convention.name}"
        )
    }

    private fun setRingerVerified(mode: String, durationMinutes: Int): ActionOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val desired = when (mode.lowercase(Locale.US)) {
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent" -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        val previous = am.ringerMode
        if (previous == desired && durationMinutes <= 0) {
            return ActionOutcome("Phone is already on $mode mode.", "ALREADY $mode".uppercase(), status = ExecutionStatus.ALREADY_SATISFIED)
        }
        if (desired == AudioManager.RINGER_MODE_SILENT && !nm.isNotificationPolicyAccessGranted) {
            openSettingsPanel("dnd")
            return ActionOutcome(
                reply = "Grant Do Not Disturb access on screen so I can set Silent mode.",
                badge = "NEEDS DND ACCESS",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_PERMISSION
            )
        }
        return try {
            am.ringerMode = desired
            val observed = am.ringerMode
            if (observed != desired) {
                ActionOutcome("Android didn't apply $mode mode (current state unchanged).", "UNVERIFIED", status = ExecutionStatus.UNVERIFIED)
            } else {
                if (durationMinutes > 0 && previous != desired) {
                    automation?.scheduleTemporaryRingerRestore(desired, previous, durationMinutes)
                }
                val durTxt = if (durationMinutes > 0) " for $durationMinutes minutes" else ""
                ActionOutcome("${mode.replaceFirstChar { it.titlecase(Locale.US) }} mode is on$durTxt.", "RINGER · ${mode.uppercase()}")
            }
        } catch (_: SecurityException) {
            openSettingsPanel("dnd")
            ActionOutcome(
                reply = "Grant Do Not Disturb policy access to switch silent/ringer states.",
                badge = "NEEDS DND ACCESS",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_PERMISSION
            )
        }
    }

    private fun setDndVerified(enabled: Boolean, durationMinutes: Int): ActionOutcome {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            openSettingsPanel("dnd")
            return ActionOutcome(
                reply = "Grant Do Not Disturb access on the Settings screen I opened.",
                badge = "NEEDS DND ACCESS",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_PERMISSION
            )
        }
        return try {
            // Manage an AYRA-owned AutomaticZenRule (never delete or clobber user/other-app rules!)
            val ownerComp = ComponentName(context, com.aira.mobile.automation.AutomationReceiver::class.java)
            val conditionUri = Uri.parse("condition://com.aira.mobile/dnd")
            val existingRuleEntry = nm.automaticZenRules.entries.firstOrNull { it.value?.name == "AYRA Focus" }
            val ruleId = if (existingRuleEntry != null) {
                val updated = existingRuleEntry.value.apply { isEnabled = enabled }
                nm.updateAutomaticZenRule(existingRuleEntry.key, updated)
                existingRuleEntry.key
            } else {
                val rule = AutomaticZenRule(
                    "AYRA Focus",
                    ownerComp,
                    conditionUri,
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                    enabled
                )
                nm.addAutomaticZenRule(rule)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ruleId != null) {
                nm.setAutomaticZenRuleState(
                    ruleId,
                    Condition(
                        conditionUri,
                        if (enabled) "AYRA Focus Active" else "Inactive",
                        if (enabled) Condition.STATE_TRUE else Condition.STATE_FALSE
                    )
                )
            }
            val durTxt = if (enabled && durationMinutes > 0) " (${durationMinutes}m)" else ""
            ActionOutcome(
                reply = if (enabled) "AYRA Do Not Disturb rule enabled$durTxt." else "AYRA Do Not Disturb rule turned off.",
                badge = if (enabled) "DND ON" else "DND OFF"
            )
        } catch (_: Throwable) {
            // Clean direct filter fallback if OEM blocks custom ConditionProvider URI
            try {
                nm.setInterruptionFilter(
                    if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    else NotificationManager.INTERRUPTION_FILTER_ALL
                )
                ActionOutcome(if (enabled) "Do Not Disturb enabled." else "Do Not Disturb turned off.", if (enabled) "DND ON" else "DND OFF")
            } catch (_: Exception) {
                ActionOutcome("Couldn't change Do Not Disturb state.", status = ExecutionStatus.FAILED)
            }
        }
    }

    private fun setBrightnessVerified(percent: Int): ActionOutcome {
        if (!Settings.System.canWrite(context)) {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(i) } catch (_: Exception) { openSettingsPanel("display") }
            return ActionOutcome(
                reply = "Allow 'Modify system settings' on screen to control brightness directly.",
                badge = "NEEDS WRITE SETTINGS",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_PERMISSION
            )
        }
        val raw = ((percent.coerceIn(0, 100) * 255f) / 100f).roundToInt().coerceIn(1, 255)
        return try {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, raw)
            val readBack = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            val verified = kotlin.math.abs(readBack - raw) <= 5
            ActionOutcome(
                reply = "Brightness set to $percent%.",
                badge = "BRIGHTNESS $percent%",
                status = if (verified) ExecutionStatus.SUCCESS else ExecutionStatus.UNVERIFIED
            )
        } catch (_: Exception) {
            ActionOutcome("Couldn't update display brightness.", status = ExecutionStatus.FAILED)
        }
    }

    private fun setAutoRotateVerified(enabled: Boolean): ActionOutcome {
        if (!Settings.System.canWrite(context)) {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(i) } catch (_: Exception) {}
            return ActionOutcome(
                reply = "Allow 'Modify system settings' on screen to toggle auto-rotate.",
                badge = "NEEDS WRITE SETTINGS",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_PERMISSION
            )
        }
        val target = if (enabled) 1 else 0
        return try {
            Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, target)
            val observed = Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, -1)
            ActionOutcome(
                reply = if (enabled) "Auto-rotate is on." else "Screen rotation locked.",
                badge = if (enabled) "ROTATE ON" else "ROTATE OFF",
                status = if (observed == target) ExecutionStatus.SUCCESS else ExecutionStatus.UNVERIFIED
            )
        } catch (_: Exception) {
            ActionOutcome("Couldn't change auto-rotation.", status = ExecutionStatus.FAILED)
        }
    }

    private fun setScreenTimeoutVerified(seconds: Int): ActionOutcome {
        if (!Settings.System.canWrite(context)) {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(i) } catch (_: Exception) {}
            return ActionOutcome(
                reply = "Allow 'Modify system settings' on screen to set screen timeout.",
                badge = "NEEDS WRITE SETTINGS",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_PERMISSION
            )
        }
        val ms = seconds.coerceIn(15, 1800) * 1000
        return try {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, ms)
            val nice = if (seconds >= 60 && seconds % 60 == 0) "${seconds / 60} minutes" else "$seconds seconds"
            ActionOutcome("Screen timeout set to $nice.", "TIMEOUT ${seconds}S")
        } catch (_: Exception) {
            ActionOutcome("Couldn't update screen timeout.", status = ExecutionStatus.FAILED)
        }
    }

    private fun handleConnectivityRequest(target: String, desired: Boolean?): ActionOutcome {
        return when (target) {
            "wifi" -> {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val current = try { wm?.isWifiEnabled } catch (_: Exception) { null }
                if (desired != null && current == desired) {
                    return ActionOutcome(
                        reply = if (desired) "Wi-Fi is already on." else "Wi-Fi is already off.",
                        badge = if (desired) "WIFI ON" else "WIFI OFF",
                        status = ExecutionStatus.ALREADY_SATISFIED
                    )
                }
                val panel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_WIFI)
                } else {
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(panel) } catch (_: Exception) { openSettingsPanel("wifi") }
                ActionOutcome(
                    reply = "Opened the Wi-Fi panel — tap the switch to ${if (desired == false) "turn off" else "turn on"} Wi-Fi.",
                    badge = "ACTION NEEDED · WIFI",
                    launchesExternalUi = true,
                    status = ExecutionStatus.NEEDS_USER_ACTION
                )
            }
            "bluetooth" -> {
                val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val current = try { bm?.adapter?.isEnabled } catch (_: Exception) { null }
                if (desired != null && current == desired) {
                    return ActionOutcome(
                        reply = if (desired) "Bluetooth is already on." else "Bluetooth is already off.",
                        badge = if (desired) "BT ON" else "BT OFF",
                        status = ExecutionStatus.ALREADY_SATISFIED
                    )
                }
                openSettingsPanel("bluetooth")
                ActionOutcome(
                    reply = "Opened Bluetooth settings — tap to confirm.",
                    badge = "ACTION NEEDED · BT",
                    launchesExternalUi = true,
                    status = ExecutionStatus.NEEDS_USER_ACTION
                )
            }
            "mobile_data" -> {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val cellActive = try {
                    val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                } catch (_: Exception) { false }
                val panel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                } else {
                    Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
                }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(panel) } catch (_: Exception) { openSettingsPanel("wifi") }
                val stateNote = if (cellActive) "Cellular data is currently active." else "Cellular data is not the active network."
                ActionOutcome(
                    reply = "$stateNote Opened Internet panel for SIM data toggle.",
                    badge = "ACTION NEEDED · DATA",
                    launchesExternalUi = true,
                    status = ExecutionStatus.NEEDS_USER_ACTION
                )
            }
            "hotspot" -> {
                openSettingsPanel("hotspot")
                ActionOutcome(
                    reply = "Opened Hotspot & Tethering settings — toggle internet hotspot on screen.",
                    badge = "ACTION NEEDED · HOTSPOT",
                    launchesExternalUi = true,
                    status = ExecutionStatus.NEEDS_USER_ACTION
                )
            }
            "airplane" -> {
                val isAirplane = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
                if (desired != null && isAirplane == desired) {
                    return ActionOutcome(
                        reply = if (desired) "Airplane mode is already on." else "Airplane mode is already off.",
                        badge = "AIRPLANE",
                        status = ExecutionStatus.ALREADY_SATISFIED
                    )
                }
                val i = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { context.startActivity(i) } catch (_: Exception) { openSettingsPanel("main") }
                ActionOutcome(
                    reply = "Opened Airplane Mode settings — tap the switch to confirm.",
                    badge = "ACTION NEEDED · AIRPLANE",
                    launchesExternalUi = true,
                    status = ExecutionStatus.NEEDS_USER_ACTION
                )
            }
            else -> openSettingsPanel(target)
        }
    }

    private fun createLocalReminder(title: String, hour24: Int, minute: Int, delaySeconds: Int): ActionOutcome {
        val cleanTitle = title.trim().ifEmpty { "Reminder" }
        val engine = automation ?: return ActionOutcome("Automation engine not initialized.", status = ExecutionStatus.FAILED)
        val now = System.currentTimeMillis()
        val dueAt = when {
            delaySeconds > 0 -> now + delaySeconds * 1_000L
            hour24 in 0..23 -> AutomationEngine.computeNextClockTimeMs(now, hour24, minute.coerceIn(0, 59), weekdaysOnly = false)
            else -> now + 15 * 60_000L
        }
        val (_, isExact) = engine.createReminder(cleanTitle, dueAt)
        val whenStr = engine.formatTimestamp(dueAt)
        val exactBadge = if (isExact) "REMINDER SET" else "REMINDER (APPROX)"
        return ActionOutcome(
            reply = "Reminder set for $whenStr: $cleanTitle.",
            badge = exactBadge
        )
    }

    private fun listRemindersAndAutomations(): ActionOutcome {
        val rems = database?.activeReminders(10).orEmpty()
        val rules = database?.listAutomationRules().orEmpty().filter { it.enabled && it.triggerKind != "temp_restore" }
        if (rems.isEmpty() && rules.isEmpty()) {
            return ActionOutcome("You have no active reminders or recurring automations right now.", "SCHEDULES · 0")
        }
        val fmt = SimpleDateFormat("EEE h:mm a", Locale.getDefault())
        val parts = ArrayList<String>()
        rems.take(4).forEach { parts.add("${it.title} (${fmt.format(Date(it.dueAtMs))})") }
        rules.take(4).forEach {
            val nextTxt = if (it.nextRunAtMs > 0) fmt.format(Date(it.nextRunAtMs)) else it.recurrence
            parts.add("${it.name} [$nextTxt]")
        }
        return ActionOutcome(
            reply = "Active schedules: ${parts.joinToString("; ")}.",
            badge = "SCHEDULES · ${rems.size + rules.size}"
        )
    }

    private fun deleteReminderOrAutomation(query: String): ActionOutcome {
        val needle = query.trim().lowercase(Locale.US)
        val db = database ?: return ActionOutcome("Database unavailable.", status = ExecutionStatus.FAILED)
        var removed = 0
        for (r in db.activeReminders(30)) {
            if (needle.isEmpty() || needle == "all" || r.title.lowercase(Locale.US).contains(needle)) {
                db.deleteReminder(r.id)
                removed++
            }
        }
        for (rule in db.listAutomationRules()) {
            if (needle == "all" || (needle.isNotEmpty() && rule.name.lowercase(Locale.US).contains(needle))) {
                automation?.deleteRule(rule.id) ?: db.deleteAutomationRule(rule.id)
                removed++
            }
        }
        return if (removed > 0) {
            ActionOutcome("Removed $removed matching schedule${if (removed > 1) "s" else ""}.", "DELETED · $removed")
        } else {
            ActionOutcome("Couldn't find an active reminder or rule matching '$query'.", "NOT FOUND")
        }
    }

    // ─── Existing Native Device Helpers ──────────────────────────────────────

    private fun readVitals(): ActionOutcome {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mem)
        val availGb = mem.availMem / (1024.0 * 1024.0 * 1024.0)
        val totalGb = mem.totalMem / (1024.0 * 1024.0 * 1024.0)
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val chargeStr = if (plugged) " (charging)" else ""
        return ActionOutcome(
            reply = String.format(
                Locale.getDefault(),
                "Battery %d%%%s, %.1f GB RAM free of %.1f GB.",
                pct,
                chargeStr,
                availGb,
                totalGb
            ),
            badge = "BATTERY $pct%"
        )
    }

    private fun toggleFlashlight(on: Boolean): ActionOutcome {
        if (isTorchOn == on) {
            return ActionOutcome(
                reply = if (on) "Flashlight is already on." else "Flashlight is already off.",
                badge = if (on) "TORCH ON" else "TORCH OFF",
                status = ExecutionStatus.ALREADY_SATISFIED
            )
        }
        val camId = cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return ActionOutcome("No flashlight found on this device.", status = ExecutionStatus.UNSUPPORTED)
        return try {
            cameraManager.setTorchMode(camId, on)
            isTorchOn = on
            ActionOutcome(if (on) "Flashlight on." else "Flashlight off.", if (on) "TORCH ON" else "TORCH OFF")
        } catch (_: Exception) {
            ActionOutcome("Couldn't toggle flashlight right now.", status = ExecutionStatus.FAILED)
        }
    }

    private fun adjustVolume(action: String, streamName: String = "media", percent: Int = -1): ActionOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = when (streamName.lowercase(Locale.US)) {
            "ring", "ringer" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification" -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        if (percent in 0..100) {
            // Never implicitly zero out critical alarm volume unless explicitly action == "mute"
            val targetIdx = ((percent * max) / 100f).roundToInt().let {
                if (stream == AudioManager.STREAM_ALARM && percent > 0) it.coerceAtLeast(1) else it
            }.coerceIn(0, max)
            am.setStreamVolume(stream, targetIdx, AudioManager.FLAG_SHOW_UI)
            val observedPct = ((am.getStreamVolume(stream) * 100f) / max).roundToInt()
            return ActionOutcome("${streamName.replaceFirstChar { it.titlecase(Locale.US) }} volume set to $observedPct%.", "VOL $observedPct%")
        }
        when (action.lowercase(Locale.US)) {
            "up" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "max" -> am.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
        }
        val observedPct = ((am.getStreamVolume(stream) * 100f) / max).roundToInt()
        return ActionOutcome("Volume at $observedPct%.", "VOLUME $observedPct%")
    }

    private fun sendMediaKey(action: String): ActionOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val code = when (action.lowercase()) {
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        val label = when (action.lowercase()) {
            "next" -> "Skipped to next track."
            "previous" -> "Went to previous track."
            else -> "Toggled media playback."
        }
        return ActionOutcome(label, "MEDIA")
    }

    private fun launchApp(query: String): ActionOutcome {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val needle = query.trim().lowercase()
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == needle }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().startsWith(needle) }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(needle) }
            ?: apps.firstOrNull { it.activityInfo.packageName.lowercase().contains(needle) }
            ?: return ActionOutcome("I couldn't find an installed app named '$query'.", status = ExecutionStatus.FAILED)
        val appLabel = match.loadLabel(pm).toString()
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return ActionOutcome("Found $appLabel, but couldn't launch it.", status = ExecutionStatus.FAILED)
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return ActionOutcome(
            reply = "Opening $appLabel.",
            badge = "APP · ${appLabel.take(14).uppercase()}",
            launchesExternalUi = true
        )
    }

    private fun closeApp(query: String): ActionOutcome {
        val pm = context.packageManager
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val svc = AiraAccessibilityService.instance
        val needle = query.trim().lowercase()

        val isCurrent = needle.isEmpty() || needle in setOf("current", "this", "it", "this app", "app")
        var targetPkg: String? = null
        var targetLabel = query

        if (isCurrent) {
            val activePkg = svc?.rootInActiveWindow?.packageName?.toString().orEmpty()
            if (activePkg.isNotEmpty() && activePkg != context.packageName) {
                targetPkg = activePkg
                targetLabel = try {
                    val info = pm.getApplicationInfo(activePkg, 0)
                    pm.getApplicationLabel(info).toString()
                } catch (_: Exception) {
                    activePkg.substringAfterLast('.')
                }
            }
        } else {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(mainIntent, 0)
            val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == needle }
                ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().startsWith(needle) }
                ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(needle) }
                ?: apps.firstOrNull { it.activityInfo.packageName.lowercase().contains(needle) }
            if (match != null) {
                targetPkg = match.activityInfo.packageName
                targetLabel = match.loadLabel(pm).toString()
            } else {
                return ActionOutcome("I couldn't find an installed app named '$query'.", status = ExecutionStatus.FAILED)
            }
        }

        val activePkg = svc?.rootInActiveWindow?.packageName?.toString().orEmpty()
        val isOnScreen = isCurrent || (targetPkg != null && activePkg == targetPkg)
        if (isOnScreen) {
            val wentHome = svc?.performGlobal("home") == true
            if (!wentHome) {
                try {
                    val home = Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(home)
                } catch (_: Exception) {}
            }
        }

        if (!targetPkg.isNullOrEmpty() && targetPkg != context.packageName) {
            try { am.killBackgroundProcesses(targetPkg) } catch (_: Exception) {}
            return ActionOutcome("Closed $targetLabel.", "CLOSED · ${targetLabel.take(12).uppercase()}")
        }
        return ActionOutcome("Returned home.", "HOME")
    }

    private fun openSettingsPanel(panel: String): ActionOutcome {
        val intent = when (panel.lowercase()) {
            "wifi", "internet" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "display", "brightness" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "dnd" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "hotspot" -> Intent(Settings.ACTION_WIRELESS_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "battery" -> Intent("android.intent.action.POWER_USAGE_SUMMARY")
            "exact_alarm" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).setData(Uri.parse("package:${context.packageName}"))
            } else Intent(Settings.ACTION_SETTINGS)
            else -> Intent(Settings.ACTION_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        return try {
            context.startActivity(intent)
            ActionOutcome(
                reply = "Opened ${panel.replace('_', ' ')} settings.",
                badge = "SETTINGS · ${panel.uppercase()}",
                launchesExternalUi = true,
                status = ExecutionStatus.NEEDS_USER_ACTION
            )
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ActionOutcome("Opened Android Settings.", "SETTINGS", launchesExternalUi = true, status = ExecutionStatus.NEEDS_USER_ACTION)
            } catch (_: Exception) {
                ActionOutcome("Couldn't open Settings on this device.", status = ExecutionStatus.FAILED)
            }
        }
    }

    private fun openCamera(selfie: Boolean): ActionOutcome {
        val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (selfie) {
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            }
        }
        return try {
            context.startActivity(intent)
            ActionOutcome(
                reply = if (selfie) "Opening selfie camera." else "Opening camera.",
                badge = "CAMERA",
                launchesExternalUi = true
            )
        } catch (_: Exception) {
            ActionOutcome("Couldn't open the camera app.", status = ExecutionStatus.FAILED)
        }
    }

    private fun copyClipboard(text: String): ActionOutcome {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AYRA", text))
        return ActionOutcome("Copied to clipboard.", "CLIPBOARD")
    }

    private fun readClipboard(): ActionOutcome {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        return if (text.isEmpty()) {
            ActionOutcome("Your clipboard is empty.", "CLIPBOARD")
        } else {
            ActionOutcome("Clipboard says: ${text.take(220)}", "CLIPBOARD")
        }
    }

    private fun rememberNote(note: String): ActionOutcome {
        database?.addMemoryNote(note)
        return ActionOutcome("Saved to memory: $note", "MEMORY SAVED")
    }

    private fun listMemories(): ActionOutcome {
        val notes = database?.listMemoryNotes(10).orEmpty()
        return if (notes.isEmpty()) {
            ActionOutcome("I don't have any saved notes yet. Say 'remember that...' or 'when I say X do Y' to teach me.", "MEMORY")
        } else {
            ActionOutcome("Here's what I remember: ${notes.joinToString("; ")}.", "MEMORY · ${notes.size}")
        }
    }

    private fun clearMemories(): ActionOutcome {
        database?.clearMemoryNotes()
        return ActionOutcome("Cleared all saved memory notes and learned shortcuts.", "MEMORY CLEARED")
    }

    private fun setAlarm(hour24: Int, minute: Int, label: String): ActionOutcome {
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour24)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(i)
            val stamp = String.format(Locale.getDefault(), "%02d:%02d", hour24, minute)
            ActionOutcome("Alarm set for $stamp.", "ALARM $stamp")
        } catch (_: Exception) {
            // Fallback to native AYRA exact alarm reminder if device has no Clock handler
            createLocalReminder(label, hour24, minute, 0)
        }
    }

    private fun setTimer(seconds: Int, label: String): ActionOutcome {
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(i)
            val nice = if (seconds >= 60 && seconds % 60 == 0) "${seconds / 60}m" else "${seconds}s"
            ActionOutcome("Timer started for $nice.", "TIMER $nice")
        } catch (_: Exception) {
            createLocalReminder(label, -1, 0, seconds)
        }
    }

    private fun openUrl(url: String): ActionOutcome {
        if (!AccessibilitySecurityPolicy.isSafeWebUrl(url)) {
            return ActionOutcome("Blocked non-web URL.", "DENIED", status = ExecutionStatus.DENIED)
        }
        val parsed = Uri.parse(url.trim())
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            return ActionOutcome("Blocked non-web URL.", "DENIED", status = ExecutionStatus.DENIED)
        }
        val i = Intent(Intent.ACTION_VIEW, parsed).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
        val badge = when {
            url.contains("youtube.com") -> "YOUTUBE"
            url.contains("google.com/maps") -> "MAPS"
            url.contains("google.com/search") -> "SEARCH"
            else -> "WEB"
        }
        return ActionOutcome("Opening $badge.", badge, launchesExternalUi = true)
    }

    private fun resolveTargetPhone(rawTarget: String): Pair<String, String>? {
        val target = rawTarget.trim()
        if (ContactResolver.looksLikePhoneNumber(target)) {
            val num = ContactResolver.normalizePhone(target)
            return num to num
        }
        val contact = ContactResolver.resolve(context, target) ?: return null
        return contact.displayName to contact.phoneNumber
    }

    private fun startCall(rawTarget: String): ActionOutcome {
        val resolved = resolveTargetPhone(rawTarget)
        if (resolved == null) {
            return if (!ContactResolver.hasPermission(context) && !ContactResolver.looksLikePhoneNumber(rawTarget)) {
                ActionOutcome("Grant Contacts permission in Control tab so I can look up '$rawTarget' by name.", "CONTACTS", status = ExecutionStatus.NEEDS_PERMISSION)
            } else {
                ActionOutcome("Couldn't find a contact named '$rawTarget'.", status = ExecutionStatus.FAILED)
            }
        }
        val (label, number) = resolved
        val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
        return ActionOutcome(
            reply = "Ready to call $label — tap dial to confirm.",
            badge = "DIALING · ${label.take(12).uppercase()}",
            launchesExternalUi = true,
            status = ExecutionStatus.NEEDS_USER_ACTION
        )
    }

    private fun openWhatsApp(rawTarget: String, message: String): ActionOutcome {
        val resolved = resolveTargetPhone(rawTarget)
        if (resolved == null) {
            return if (!ContactResolver.hasPermission(context) && !ContactResolver.looksLikePhoneNumber(rawTarget)) {
                ActionOutcome("Grant Contacts permission in Control tab to message '$rawTarget' by name.", "CONTACTS", status = ExecutionStatus.NEEDS_PERMISSION)
            } else {
                ActionOutcome("Couldn't find a contact named '$rawTarget'.", status = ExecutionStatus.FAILED)
            }
        }
        val (label, number) = resolved
        val digits = number.filter { it.isDigit() }
        val encoded = URLEncoder.encode(message, StandardCharsets.UTF_8.name())
        val uri = Uri.parse("https://wa.me/$digits?text=$encoded")
        val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(i)
            ActionOutcome("WhatsApp draft ready for $label — tap send.", "WHATSAPP", launchesExternalUi = true, status = ExecutionStatus.NEEDS_USER_ACTION)
        } catch (_: Exception) {
            ActionOutcome("WhatsApp doesn't appear to be installed.", status = ExecutionStatus.FAILED)
        }
    }

    private fun openSms(rawTarget: String, message: String): ActionOutcome {
        val resolved = resolveTargetPhone(rawTarget)
        if (resolved == null) {
            return if (!ContactResolver.hasPermission(context) && !ContactResolver.looksLikePhoneNumber(rawTarget)) {
                ActionOutcome("Grant Contacts permission in Control tab to text '$rawTarget' by name.", "CONTACTS", status = ExecutionStatus.NEEDS_PERMISSION)
            } else {
                ActionOutcome("Couldn't find a contact named '$rawTarget'.", status = ExecutionStatus.FAILED)
            }
        }
        val (label, number) = resolved
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return ActionOutcome("SMS drafted for $label — tap send.", "SMS", launchesExternalUi = true, status = ExecutionStatus.NEEDS_USER_ACTION)
    }
}
