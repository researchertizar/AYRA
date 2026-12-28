package com.aira.mobile.brain

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

sealed interface LocalIntent {
    data object Ack : LocalIntent
    data object TimeNow : LocalIntent
    data object DateNow : LocalIntent
    data object DeviceVitals : LocalIntent
    data class Flashlight(val on: Boolean) : LocalIntent
    data class Volume(val action: String) : LocalIntent // up | down | mute
    data class Media(val action: String) : LocalIntent  // play_pause | next | previous
    data class OpenApp(val query: String) : LocalIntent
    data class SetAlarm(val hour24: Int, val minute: Int, val label: String) : LocalIntent
    data class SetTimer(val seconds: Int, val label: String) : LocalIntent
    data class CallNumber(val target: String) : LocalIntent
    data class SendWhatsApp(val target: String, val message: String) : LocalIntent
    data class SendSms(val target: String, val message: String) : LocalIntent
    data class OpenUrl(val url: String) : LocalIntent
    data class TapText(val target: String) : LocalIntent
    data class Scroll(val direction: String) : LocalIntent
    data class TypeText(val text: String) : LocalIntent
    data class GlobalNav(val action: String) : LocalIntent // back | home | recents | notifications
    data class InspectScreen(val question: String) : LocalIntent
}

/**
 * Pure-Kotlin Tier 1 deterministic router (<20 ms, 0 MB LLM RAM).
 * Handles everyday mobile commands instantly offline before waking the local LLM.
 */
object LocalIntentRouter {
    private val ACK_RE = Regex("^(ok|okay|k|thanks|thank you|got it|cool|great|alright|sure|fine|yep|yeah)[.!? ]*$", RegexOption.IGNORE_CASE)
    private val PREFIX_RE = Regex("^(?:hey\\s+|hi\\s+)?(?:aira|ayra)[,:\\s]+", RegexOption.IGNORE_CASE)
    private val POLITE_RE = Regex("^(?:please|can you|could you|would you)\\s+", RegexOption.IGNORE_CASE)
    private val ALARM_RE = Regex("^(?:set|add|create)\\s+(?:an?\\s+)?alarm\\s+(?:for|at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?(?:\\s+(?:called|named|for|label)\\s+(.+))?$", RegexOption.IGNORE_CASE)
    private val TIMER_RE = Regex("^(?:set|start)\\s+(?:a\\s+)?timer\\s+(?:for\\s+)?(\\d+)\\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)(?:\\s+(?:called|named|for)\\s+(.+))?$", RegexOption.IGNORE_CASE)
    private val WHATSAPP_RE = Regex("^(?:send|message)\\s+(?:a\\s+)?whatsapp(?:\\s+message)?\\s+to\\s+([+\\d\\s-]+?)\\s+(?:saying|that|:)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val SMS_RE = Regex("^(?:send|text)\\s+(?:an?\\s+)?sms\\s+to\\s+([+\\d\\s-]+?)\\s+(?:saying|that|:)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val CALL_RE = Regex("^call\\s+([+\\d\\s-]{3,})$", RegexOption.IGNORE_CASE)
    private val YT_SEARCH_RE = Regex("^(?:search\\s+(?:on\\s+)?youtube\\s+for|youtube\\s+search|play\\s+on\\s+youtube)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val GOOGLE_RE = Regex("^(?:google|search\\s+(?:on\\s+)?google\\s+for|search\\s+web\\s+for)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val MAPS_RE = Regex("^(?:navigate\\s+to|directions\\s+to|open\\s+maps\\s+for)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val TAP_RE = Regex("^(?:tap|click|press)\\s+(?:on\\s+)?(?:the\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val TYPE_RE = Regex("^type\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val OPEN_APP_RE = Regex("^(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val SCREEN_RE = Regex("^(?:what(?:'s| is)\\s+on\\s+(?:my|the)\\s+screen|see\\s+(?:my\\s+)?screen|look\\s+at\\s+(?:my\\s+)?screen|describe\\s+(?:my\\s+)?screen|read\\s+(?:my\\s+)?screen)\\b", RegexOption.IGNORE_CASE)

    fun route(rawPrompt: String): LocalIntent? {
        var text = rawPrompt.trim()
        if (text.isEmpty()) return null
        text = text.replace(PREFIX_RE, "").trim()
        text = text.replace(POLITE_RE, "").trim()
        val low = text.lowercase().trimEnd('.', '!', '?').trim()

        if (ACK_RE.matches(low)) return LocalIntent.Ack
        if (low in setOf("what time is it", "what's the time", "time", "tell me the time")) return LocalIntent.TimeNow
        if (low in setOf("what is today's date", "what's today's date", "date", "what day is it", "today's date")) return LocalIntent.DateNow
        if (low in setOf("battery", "battery level", "check battery", "vitals", "system vitals", "ram", "device status", "phone status")) {
            return LocalIntent.DeviceVitals
        }

        if (low in setOf("flashlight on", "turn on flashlight", "turn on the flashlight", "torch on", "turn on torch")) {
            return LocalIntent.Flashlight(true)
        }
        if (low in setOf("flashlight off", "turn off flashlight", "turn off the flashlight", "torch off", "turn off torch")) {
            return LocalIntent.Flashlight(false)
        }

        when (low) {
            "volume up", "turn up volume", "increase volume", "louder" -> return LocalIntent.Volume("up")
            "volume down", "turn down volume", "decrease volume", "quieter" -> return LocalIntent.Volume("down")
            "mute", "mute volume", "silence" -> return LocalIntent.Volume("mute")
            "play", "pause", "play pause", "resume" -> return LocalIntent.Media("play_pause")
            "next track", "next song", "skip song", "skip track" -> return LocalIntent.Media("next")
            "previous track", "previous song", "last song" -> return LocalIntent.Media("previous")
            "scroll down", "swipe down" -> return LocalIntent.Scroll("down")
            "scroll up", "swipe up" -> return LocalIntent.Scroll("up")
            "go back", "back" -> return LocalIntent.GlobalNav("back")
            "go home", "home screen" -> return LocalIntent.GlobalNav("home")
            "recents", "recent apps", "show recents" -> return LocalIntent.GlobalNav("recents")
            "notifications", "open notifications", "show notifications" -> return LocalIntent.GlobalNav("notifications")
        }

        if (SCREEN_RE.containsMatchIn(low)) {
            return LocalIntent.InspectScreen(text)
        }

        ALARM_RE.matchEntire(text)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3].lowercase()
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour in 0..23 && minute in 0..59) {
                val label = m.groupValues[4].ifBlank { "AIRA Alarm" }
                return LocalIntent.SetAlarm(hour, minute, label.trim())
            }
        }

        TIMER_RE.matchEntire(text)?.let { m ->
            val value = m.groupValues[1].toIntOrNull() ?: return@let
            val unit = m.groupValues[2].lowercase()
            val mult = when {
                unit.startsWith("h") -> 3600
                unit.startsWith("m") -> 60
                else -> 1
            }
            val secs = (value * mult).coerceIn(1, 86400)
            val label = m.groupValues[3].ifBlank { "AIRA Timer" }
            return LocalIntent.SetTimer(secs, label.trim())
        }

        WHATSAPP_RE.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].filter { it.isDigit() || it == '+' }
            val msg = m.groupValues[2].trim()
            if (target.length >= 6 && msg.isNotEmpty()) return LocalIntent.SendWhatsApp(target, msg)
        }

        SMS_RE.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].filter { it.isDigit() || it == '+' }
            val msg = m.groupValues[2].trim()
            if (target.length >= 3 && msg.isNotEmpty()) return LocalIntent.SendSms(target, msg)
        }

        CALL_RE.matchEntire(text)?.let { m ->
            val num = m.groupValues[1].filter { it.isDigit() || it == '+' }
            if (num.length >= 3) return LocalIntent.CallNumber(num)
        }

        YT_SEARCH_RE.matchEntire(text)?.let { m ->
            val q = encode(m.groupValues[1].trim())
            return LocalIntent.OpenUrl("https://www.youtube.com/results?search_query=$q")
        }

        GOOGLE_RE.matchEntire(text)?.let { m ->
            val q = encode(m.groupValues[1].trim())
            return LocalIntent.OpenUrl("https://www.google.com/search?q=$q")
        }

        MAPS_RE.matchEntire(text)?.let { m ->
            val q = encode(m.groupValues[1].trim())
            return LocalIntent.OpenUrl("https://www.google.com/maps/search/?api=1&query=$q")
        }

        TYPE_RE.matchEntire(text)?.let { m ->
            val payload = m.groupValues[1].trim()
            if (payload.isNotEmpty()) return LocalIntent.TypeText(payload)
        }

        TAP_RE.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim().trimEnd('.', '!', '?')
            if (target.isNotEmpty()) return LocalIntent.TapText(target)
        }

        OPEN_APP_RE.matchEntire(text)?.let { m ->
            val target = m.groupValues[1].trim().trimEnd('.', '!', '?')
            if (target.isNotEmpty() && !target.startsWith("http")) {
                return LocalIntent.OpenApp(target)
            }
            if (target.startsWith("https://") || target.startsWith("http://")) {
                return LocalIntent.OpenUrl(target)
            }
        }

        return null
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
