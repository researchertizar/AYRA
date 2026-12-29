package com.aira.mobile.actions

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.memory.AiraDatabase
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ActionOutcome(
    val reply: String,
    val badge: String? = null,
    val launchesExternalUi: Boolean = false
)

data class InstalledAppInfo(
    val label: String,
    val packageName: String
)

/**
 * Executes Tier 1 native Android intents, contact-aware calls/WhatsApp/SMS,
 * settings panels, camera/screenshot, clipboard, memory notes, and Accessibility actions.
 */
class AndroidActionExecutor(
    private val context: Context,
    private val permissions: PermissionStore,
    private val database: AiraDatabase? = null
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var torchCallback: CameraManager.TorchCallback? = null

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
        } catch (_: Exception) {
            // Optional hardware callback
        }
    }

    fun release() {
        torchCallback?.let {
            try {
                cameraManager.unregisterTorchCallback(it)
            } catch (_: Exception) {
                // Best effort
            }
        }
        torchCallback = null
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
        is LocalIntent.Flashlight -> requireSystem { toggleFlashlight(intent.on) }
        is LocalIntent.Volume -> requireSystem { adjustVolume(intent.action) }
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
                ActionOutcome("Couldn't trigger screenshot on this screen.")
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
            else ActionOutcome("I couldn't find '${intent.target}' on screen.")
        }
        is LocalIntent.Scroll -> requireA11y { svc ->
            if (svc.scroll(intent.direction)) {
                ActionOutcome("Scrolled ${intent.direction}.", "SCROLL ${intent.direction.uppercase()}")
            } else ActionOutcome("Couldn't scroll.")
        }
        is LocalIntent.TypeText -> requireA11y { svc ->
            if (svc.typeIntoFocused(intent.text)) {
                ActionOutcome("Typed into the input field.", "TYPED")
            } else ActionOutcome("No editable text field found on screen right now.")
        }
        is LocalIntent.GlobalNav -> requireA11y { svc ->
            if (svc.performGlobal(intent.action)) {
                ActionOutcome("Done.", intent.action.replace('_', ' ').uppercase())
            } else ActionOutcome("Couldn't perform ${intent.action}.")
        }
        is LocalIntent.InspectScreen -> ActionOutcome("VISION_REQUEST")
        is LocalIntent.MultiIntent -> {
            val results = intent.steps.take(3).map { executeDetailed(it) }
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
        else ActionOutcome("Enable 'Apps & System Controls' in System tab first.", "LOCKED")

    private inline fun requireCallsSms(block: () -> ActionOutcome): ActionOutcome =
        if (permissions.isGranted(AiraPermission.CALLS_SMS)) block()
        else ActionOutcome("Enable 'Calls, SMS & WhatsApp' in System tab first.", "LOCKED")

    private inline fun requireA11y(block: (AiraAccessibilityService) -> ActionOutcome): ActionOutcome {
        if (!permissions.isGranted(AiraPermission.ACCESSIBILITY)) {
            return ActionOutcome("Enable 'Screen Control (Accessibility)' in System tab first.", "LOCKED")
        }
        val svc = AiraAccessibilityService.instance
            ?: return ActionOutcome("Turn on AIRA Screen Control in Android Accessibility settings (System tab).", "SETUP")
        return block(svc)
    }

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
        val camId = cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return ActionOutcome("No flashlight found on this device.")
        return try {
            cameraManager.setTorchMode(camId, on)
            isTorchOn = on
            ActionOutcome(if (on) "Flashlight on." else "Flashlight off.", if (on) "TORCH ON" else "TORCH OFF")
        } catch (_: Exception) {
            ActionOutcome("Couldn't toggle flashlight right now.")
        }
    }

    private fun adjustVolume(action: String): ActionOutcome {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (action.lowercase()) {
            "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "max" -> {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
            }
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
        }
        return ActionOutcome("Volume updated.", "VOLUME ${action.uppercase()}")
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
            ?: return ActionOutcome("I couldn't find an installed app named '$query'.")
        val appLabel = match.loadLabel(pm).toString()
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return ActionOutcome("Found $appLabel, but couldn't launch it.")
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

        // Resolve target package: either currently active foreground app OR named installed app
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
                return ActionOutcome("I couldn't find an installed app named '$query'.")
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
            try {
                am.killBackgroundProcesses(targetPkg)
            } catch (_: Exception) {}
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
            "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
            else -> Intent(Settings.ACTION_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        return try {
            context.startActivity(intent)
            ActionOutcome(
                reply = "Opened ${panel.replace('_', ' ')} settings.",
                badge = "SETTINGS · ${panel.uppercase()}",
                launchesExternalUi = true
            )
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                ActionOutcome("Opened Android Settings.", "SETTINGS", launchesExternalUi = true)
            } catch (_: Exception) {
                ActionOutcome("Couldn't open Settings on this device.")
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
            ActionOutcome("Couldn't open the camera app.")
        }
    }

    private fun copyClipboard(text: String): ActionOutcome {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AIRA", text))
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
        return ActionOutcome("Got it — I'll remember: $note", "MEMORY SAVED")
    }

    private fun listMemories(): ActionOutcome {
        val notes = database?.listMemoryNotes(10).orEmpty()
        return if (notes.isEmpty()) {
            ActionOutcome("I don't have any saved notes yet. Say 'remember that...' to save one.", "MEMORY")
        } else {
            ActionOutcome("Here's what I remember: ${notes.joinToString("; ")}.", "MEMORY · ${notes.size}")
        }
    }

    private fun clearMemories(): ActionOutcome {
        database?.clearMemoryNotes()
        return ActionOutcome("Cleared all saved notes.", "MEMORY CLEARED")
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
            ActionOutcome("Couldn't open the Clock app to set that alarm.")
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
            ActionOutcome("Couldn't start that timer.")
        }
    }

    private fun openUrl(url: String): ActionOutcome {
        if (!AccessibilitySecurityPolicy.isSafeWebUrl(url)) {
            return ActionOutcome("Blocked non-web URL.")
        }
        val parsed = Uri.parse(url.trim())
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            return ActionOutcome("Blocked non-web URL.")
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
                ActionOutcome("Grant Contacts permission in System tab so I can look up '$rawTarget' by name.", "CONTACTS")
            } else {
                ActionOutcome("Couldn't find a contact named '$rawTarget'.")
            }
        }
        val (label, number) = resolved
        val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
        return ActionOutcome(
            reply = "Ready to call $label — tap dial to confirm.",
            badge = "DIALING · ${label.take(12).uppercase()}",
            launchesExternalUi = true
        )
    }

    private fun openWhatsApp(rawTarget: String, message: String): ActionOutcome {
        val resolved = resolveTargetPhone(rawTarget)
        if (resolved == null) {
            return if (!ContactResolver.hasPermission(context) && !ContactResolver.looksLikePhoneNumber(rawTarget)) {
                ActionOutcome("Grant Contacts permission in System tab to message '$rawTarget' by name.", "CONTACTS")
            } else {
                ActionOutcome("Couldn't find a contact named '$rawTarget'.")
            }
        }
        val (label, number) = resolved
        val digits = number.filter { it.isDigit() }
        val encoded = URLEncoder.encode(message, StandardCharsets.UTF_8.name())
        val uri = Uri.parse("https://wa.me/$digits?text=$encoded")
        val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(i)
            ActionOutcome("WhatsApp draft ready for $label — tap send.", "WHATSAPP", launchesExternalUi = true)
        } catch (_: Exception) {
            ActionOutcome("WhatsApp doesn't appear to be installed.")
        }
    }

    private fun openSms(rawTarget: String, message: String): ActionOutcome {
        val resolved = resolveTargetPhone(rawTarget)
        if (resolved == null) {
            return if (!ContactResolver.hasPermission(context) && !ContactResolver.looksLikePhoneNumber(rawTarget)) {
                ActionOutcome("Grant Contacts permission in System tab to text '$rawTarget' by name.", "CONTACTS")
            } else {
                ActionOutcome("Couldn't find a contact named '$rawTarget'.")
            }
        }
        val (label, number) = resolved
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return ActionOutcome("SMS drafted for $label — tap send.", "SMS", launchesExternalUi = true)
    }
}
