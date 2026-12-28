package com.aira.mobile.actions

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.view.KeyEvent
import com.aira.mobile.brain.LocalIntent
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Executes Tier 1 native Android intents, system controls, and Accessibility actions
 * behind revocable PermissionStore categories.
 */
class AndroidActionExecutor(
    private val context: Context,
    private val permissions: PermissionStore
) {
    fun execute(intent: LocalIntent): String = when (intent) {
        LocalIntent.Ack -> "Standing by."
        LocalIntent.TimeNow -> {
            val fmt = SimpleDateFormat("h:mm a", Locale.getDefault())
            "It's ${fmt.format(Date())}."
        }
        LocalIntent.DateNow -> {
            val fmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault())
            "Today is ${fmt.format(Date())}."
        }
        LocalIntent.DeviceVitals -> readVitals()
        is LocalIntent.Flashlight -> requireSystem { toggleFlashlight(intent.on) }
        is LocalIntent.Volume -> requireSystem { adjustVolume(intent.action) }
        is LocalIntent.Media -> requireSystem { sendMediaKey(intent.action) }
        is LocalIntent.OpenApp -> requireSystem { launchApp(intent.query) }
        is LocalIntent.SetAlarm -> requireSystem { setAlarm(intent.hour24, intent.minute, intent.label) }
        is LocalIntent.SetTimer -> requireSystem { setTimer(intent.seconds, intent.label) }
        is LocalIntent.OpenUrl -> requireSystem { openUrl(intent.url) }
        is LocalIntent.CallNumber -> requireCallsSms { startCall(intent.target) }
        is LocalIntent.SendWhatsApp -> requireCallsSms { openWhatsApp(intent.target, intent.message) }
        is LocalIntent.SendSms -> requireCallsSms { openSms(intent.target, intent.message) }
        is LocalIntent.TapText -> requireA11y { svc ->
            val hit = svc.tapByText(intent.target)
            if (hit != null) "Tapped $hit." else "I couldn't find '${intent.target}' on screen."
        }
        is LocalIntent.Scroll -> requireA11y { svc ->
            if (svc.scroll(intent.direction)) "Scrolled ${intent.direction}." else "Couldn't scroll."
        }
        is LocalIntent.TypeText -> requireA11y { svc ->
            if (svc.typeIntoFocused(intent.text)) "Typed." else "Tap an input box first, then try again."
        }
        is LocalIntent.GlobalNav -> requireA11y { svc ->
            if (svc.performGlobal(intent.action)) "Done." else "Couldn't perform ${intent.action}."
        }
        is LocalIntent.InspectScreen -> "VISION_REQUEST"
    }

    private inline fun requireSystem(block: () -> String): String =
        if (permissions.isGranted(AiraPermission.SYSTEM_APPS)) block()
        else "Enable 'Apps & System Controls' in Permissions first."

    private inline fun requireCallsSms(block: () -> String): String =
        if (permissions.isGranted(AiraPermission.CALLS_SMS)) block()
        else "Enable 'Calls, SMS & WhatsApp' in Permissions first."

    private inline fun requireA11y(block: (AiraAccessibilityService) -> String): String {
        if (!permissions.isGranted(AiraPermission.ACCESSIBILITY)) {
            return "Enable 'Screen Control (Accessibility)' in Permissions first."
        }
        val svc = AiraAccessibilityService.instance
            ?: return "Turn on AIRA Screen Control in Android Accessibility settings (see Realme Setup tab)."
        return block(svc)
    }

    private fun readVitals(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mem)
        val availGb = mem.availMem / (1024.0 * 1024.0 * 1024.0)
        val totalGb = mem.totalMem / (1024.0 * 1024.0 * 1024.0)
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        return String.format(
            Locale.getDefault(),
            "Battery %d%%, RAM %.1f GB free of %.1f GB.",
            pct,
            availGb,
            totalGb
        )
    }

    private fun toggleFlashlight(on: Boolean): String {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "No flashlight found on this device."
        return try {
            cm.setTorchMode(camId, on)
            if (on) "Flashlight on." else "Flashlight off."
        } catch (_: Exception) {
            "Couldn't toggle flashlight right now."
        }
    }

    private fun adjustVolume(action: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (action) {
            "up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
        }
        return "Volume updated."
    }

    private fun sendMediaKey(action: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val code = when (action) {
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return "Done."
    }

    private fun launchApp(query: String): String {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val needle = query.trim().lowercase()
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == needle }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(needle) }
            ?: apps.firstOrNull { it.activityInfo.packageName.lowercase().contains(needle) }
            ?: return "I couldn't find an installed app named '$query'."
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return "Found ${match.loadLabel(pm)}, but couldn't launch it."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return "Opening ${match.loadLabel(pm)}."
    }

    private fun setAlarm(hour24: Int, minute: Int, label: String): String {
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour24)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(i)
            String.format(Locale.getDefault(), "Alarm set for %02d:%02d.", hour24, minute)
        } catch (_: Exception) {
            "Couldn't open the Clock app to set that alarm."
        }
    }

    private fun setTimer(seconds: Int, label: String): String {
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(i)
            "Timer started for $seconds seconds."
        } catch (_: Exception) {
            "Couldn't start that timer."
        }
    }

    private fun openUrl(url: String): String {
        val parsed = Uri.parse(url)
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            return "Blocked non-web URL."
        }
        val i = Intent(Intent.ACTION_VIEW, parsed).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
        return "Opening."
    }

    private fun startCall(number: String): String {
        // Use ACTION_DIAL by default so the user confirms before placing a cellular call.
        val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
        return "Ready to call $number — tap dial to confirm."
    }

    private fun openWhatsApp(number: String, message: String): String {
        val digits = number.filter { it.isDigit() }
        val encoded = URLEncoder.encode(message, StandardCharsets.UTF_8.name())
        val uri = Uri.parse("https://wa.me/$digits?text=$encoded")
        val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(i)
            "Opened WhatsApp message — tap send to confirm."
        } catch (_: Exception) {
            "WhatsApp doesn't appear to be installed."
        }
    }

    private fun openSms(number: String, message: String): String {
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
            putExtra("sms_body", message)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
        return "SMS drafted for $number — tap send to confirm."
    }
}
