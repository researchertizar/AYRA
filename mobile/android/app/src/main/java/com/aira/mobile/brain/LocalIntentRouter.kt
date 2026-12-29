package com.aira.mobile.brain

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

sealed interface LocalIntent {
    data object Ack : LocalIntent
    data object StopSpeaking : LocalIntent
    data object TimeNow : LocalIntent
    data object DateNow : LocalIntent
    data object DeviceVitals : LocalIntent
    data class Flashlight(val on: Boolean) : LocalIntent
    data class Volume(val action: String) : LocalIntent // up | down | mute | max
    data class Media(val action: String) : LocalIntent  // play_pause | next | previous
    data class OpenApp(val query: String) : LocalIntent
    data class CloseApp(val query: String) : LocalIntent
    data class ConversationalFastReply(val reply: String, val badge: String = "AIRA") : LocalIntent
    data class OpenSettings(val panel: String) : LocalIntent // wifi | bluetooth | display | sound | dnd | location | battery | hotspot | main
    data class OpenCamera(val selfie: Boolean = false) : LocalIntent
    data object TakeScreenshot : LocalIntent
    data class CopyClipboard(val text: String) : LocalIntent
    data object ReadClipboard : LocalIntent
    data class RememberNote(val note: String) : LocalIntent
    data object ListMemories : LocalIntent
    data object ClearMemories : LocalIntent
    data class SetAlarm(val hour24: Int, val minute: Int, val label: String) : LocalIntent
    data class SetTimer(val seconds: Int, val label: String) : LocalIntent
    data class CallNumber(val target: String) : LocalIntent // phone number OR contact name
    data class SendWhatsApp(val target: String, val message: String) : LocalIntent // phone number OR contact name
    data class SendSms(val target: String, val message: String) : LocalIntent // phone number OR contact name
    data class OpenUrl(val url: String) : LocalIntent
    data class TapText(val target: String) : LocalIntent
    data class Scroll(val direction: String) : LocalIntent
    data class TypeText(val text: String) : LocalIntent
    data class GlobalNav(val action: String) : LocalIntent // back | home | recents | notifications | quick_settings | lock_screen | screenshot
    data class InspectScreen(val question: String) : LocalIntent
    data class MultiIntent(val steps: List<LocalIntent>) : LocalIntent
}

/**
 * Pure-Kotlin Tier 1 deterministic router (<20 ms, 0 MB LLM RAM).
 * Handles everyday mobile commands, contact names, settings panels, memory notes,
 * camera/screenshot, app aliases, and compound "and" commands offline.
 */
object LocalIntentRouter {
    private val ACK_RE = Regex("^(ok|okay|k|thanks|thank you|got it|cool|great|alright|sure|fine|yep|yeah)[.!? ]*$", RegexOption.IGNORE_CASE)
    private val STOP_RE = Regex("^(?:stop|shut up|quiet|be quiet|cancel|never mind|nevermind|stop talking|silence please)[.!? ]*$", RegexOption.IGNORE_CASE)
    private val PREFIX_RE = Regex("^(?:hey+\\s+|hi+\\s+|hello+\\s+|yo+\\s+)?(?:aira+|ayra+|ayrah+|eyra+|ira+)[,:\\s]+", RegexOption.IGNORE_CASE)
    private val POLITE_RE = Regex("^(?:please|can you|could you|would you|kindly|go ahead and|just)\\s+", RegexOption.IGNORE_CASE)
    private val DARK_TORCH_ON_RE = Regex(".*\\b(?:it(?:'s| is)\\s+(?:really\\s+|so\\s+|very\\s+)?dark|need\\s+(?:some\\s+)?light|give\\s+me\\s+(?:some\\s+)?light|i\\s+can(?:'t| not)\\s+see|turn\\s+(?:on\\s+(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)|(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)\\s+on)|switch\\s+(?:on\\s+(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)|(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)\\s+on))\\b.*", RegexOption.IGNORE_CASE)
    private val DARK_TORCH_OFF_RE = Regex(".*\\b(?:kill\\s+(?:the\\s+)?(?:torch|lights?|flash(?:light)?)|lights?\\s+out|turn\\s+(?:off\\s+(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)|(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)\\s+off)|switch\\s+(?:off\\s+(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)|(?:the\\s+)?(?:flash(?:light)?|torch|lights?|lamp)\\s+off))\\b.*", RegexOption.IGNORE_CASE)
    private val BATTERY_CHAT_RE = Regex(".*\\b(?:how\\s+much\\s+(?:battery|charge|juice)|battery\\s+(?:left|level|percentage|status)|how(?:'s| is)\\s+my\\s+battery)\\b.*", RegexOption.IGNORE_CASE)
    private val CLOSE_APP_RE = Regex("^(?:close|exit|quit|kill|stop|shut|force\\s+close|dismiss)\\s+(?:the\\s+)?(?:app\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val GREETING_RE = Regex("^(?:hey+|hi+|hello+|yo+|good\\s+(?:morning|afternoon|evening)|hey\\s+(?:aira+|ayra+|ayrah+)|hi\\s+(?:aira+|ayra+|ayrah+)|aira+|ayra+|ayrah+|you\\s+there|are\\s+you\\s+(?:there|awake|listening))$", RegexOption.IGNORE_CASE)
    private val CREATOR_RE = Regex("^(?:who\\s+am\\s+i|what(?:'s| is)\\s+my\\s+name|who\\s+created\\s+you|who\\s+is\\s+your\\s+(?:creator|boss|owner|master)|do\\s+you\\s+know\\s+me)$", RegexOption.IGNORE_CASE)
    private val HOW_ARE_YOU_RE = Regex("^(?:how\\s+are\\s+you(?:\\s+doing)?|how(?:'s| is)\\s+it\\s+going|what(?:'s| is)\\s+up)$", RegexOption.IGNORE_CASE)
    private val ALARM_RE = Regex("^(?:set|add|create)\\s+(?:an?\\s+)?alarm\\s+(?:for|at)\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?(?:\\s+(?:called|named|for|label)\\s+(.+))?$", RegexOption.IGNORE_CASE)
    private val TIMER_RE = Regex("^(?:set|start)\\s+(?:a\\s+)?timer\\s+(?:for\\s+)?(\\d+)\\s*(seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h)(?:\\s+(?:called|named|for)\\s+(.+))?$", RegexOption.IGNORE_CASE)
    private val WHATSAPP_RE = Regex("^(?:send|message|wp|whatsapp)(?:\\s+a)?(?:\\s+whatsapp)?(?:\\s+message)?(?:\\s+to)?\\s+(.+?)\\s+(?:saying|that|message|:)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val SMS_RE = Regex("^(?:send\\s+(?:an?\\s+)?sms\\s+to|sms|text)\\s+(.+?)\\s+(?:saying|that|:)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val CALL_RE = Regex("^(?:call|dial|phone|ring)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val YT_SEARCH_RE = Regex("^(?:search\\s+(?:on\\s+)?youtube\\s+for|youtube\\s+search|play\\s+on\\s+youtube)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val GOOGLE_RE = Regex("^(?:google|search\\s+(?:on\\s+)?google\\s+for|search\\s+web\\s+for|look\\s+up)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val MAPS_RE = Regex("^(?:navigate\\s+to|directions\\s+to|open\\s+maps\\s+for|take\\s+me\\s+to)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val TAP_RE = Regex("^(?:tap|click|press)\\s+(?:on\\s+)?(?:the\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val TYPE_RE = Regex("^type\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val OPEN_APP_RE = Regex("^(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val COPY_RE = Regex("^copy\\s+(.+?)\\s+to\\s+clipboard$", RegexOption.IGNORE_CASE)
    private val REMEMBER_RE = Regex("^(?:remember(?:\\s+that)?|save\\s+note|note\\s+that)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val SETTINGS_RE = Regex(
        "^(?:open\\s+|show\\s+|go\\s+to\\s+|turn\\s+on\\s+|turn\\s+off\\s+)?(wi-?fi|internet|bluetooth|display|brightness|sound|audio|ringtone|do not disturb|dnd|focus mode|hotspot|tethering|location|gps|battery\\s+settings|power\\s+settings)(?:\\s+settings|\\s+panel)?$",
        RegexOption.IGNORE_CASE
    )
    private val SCREEN_RE = Regex("^(?:what(?:'s| is)\\s+on\\s+(?:my|the)\\s+screen|see\\s+(?:my\\s+)?screen|look\\s+at\\s+(?:my\\s+)?screen|describe\\s+(?:my\\s+)?screen|read\\s+(?:my\\s+)?screen|summarize\\s+(?:my\\s+|this\\s+)?screen)\\b", RegexOption.IGNORE_CASE)
    private val COMPOUND_SPLIT_RE = Regex("\\s+(?:and\\s+then|then|and)\\s+", RegexOption.IGNORE_CASE)

    private val APP_ALIASES = mapOf(
        "insta" to "Instagram",
        "ig" to "Instagram",
        "instagram" to "Instagram",
        "yt" to "YouTube",
        "youtube" to "YouTube",
        "wa" to "WhatsApp",
        "whats app" to "WhatsApp",
        "whatsapp" to "WhatsApp",
        "telegram" to "Telegram",
        "gmaps" to "Maps",
        "google maps" to "Maps",
        "calc" to "Calculator",
        "files" to "Files",
        "fb" to "Facebook",
        "tg" to "Telegram",
        "spotify" to "Spotify",
        "spotify music" to "Spotify"
    )

    fun route(
        rawPrompt: String,
        ctx: ConversationContextSnapshot = ConversationContextSnapshot()
    ): LocalIntent? {
        var text = rawPrompt.trim()
        if (text.isEmpty()) return null
        val lowRaw = text.lowercase().trimEnd('.', '!', '?').trim()
        // Instant creator/greeting check BEFORE stripping prefix so bare "Hey" or "Hey AIRA" responds in <5ms
        if (GREETING_RE.matches(lowRaw)) {
            return LocalIntent.ConversationalFastReply("Yes ${ctx.creatorName}, I'm right here. What do you need?", "READY")
        }
        if (CREATOR_RE.matches(lowRaw)) {
            return LocalIntent.ConversationalFastReply("You're ${ctx.creatorName} — my creator.", "AIRA")
        }
        if (HOW_ARE_YOU_RE.matches(lowRaw)) {
            return LocalIntent.ConversationalFastReply("Running sharp and ready for you, ${ctx.creatorName}.", "ONLINE")
        }

        text = text.replace(PREFIX_RE, "").trim()
        text = text.replace(POLITE_RE, "").trim()

        // Try compound deterministic command (e.g., "turn on flashlight and open camera")
        val lowFull = text.lowercase().trimEnd('.', '!', '?').trim()
        if (lowFull in setOf("check battery and ram", "battery and ram")) {
            return LocalIntent.DeviceVitals
        }
        val isPayloadCmd = lowFull.startsWith("whatsapp ") ||
            lowFull.startsWith("send whatsapp") ||
            lowFull.startsWith("text ") ||
            lowFull.startsWith("sms ") ||
            lowFull.startsWith("send sms") ||
            lowFull.startsWith("type ") ||
            lowFull.startsWith("remember ") ||
            lowFull.startsWith("save note ") ||
            lowFull.startsWith("copy ") ||
            lowFull.startsWith("search ") ||
            lowFull.startsWith("google ")
        if (!isPayloadCmd && COMPOUND_SPLIT_RE.containsMatchIn(text)) {
            val parts = COMPOUND_SPLIT_RE.split(text).map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size in 2..3) {
                val routed = parts.map { routeSingle(it, ctx) }
                if (routed.all { it != null }) {
                    return LocalIntent.MultiIntent(routed.filterNotNull())
                }
            }
        }

        return routeSingle(text, ctx)
    }

    private fun routeSingle(rawText: String, ctx: ConversationContextSnapshot): LocalIntent? {
        val text = rawText.replace(POLITE_RE, "").trim()
        if (text.isEmpty()) return null
        val low = text.lowercase().trimEnd('.', '!', '?').trim()

        if (ACK_RE.matches(low)) return LocalIntent.Ack
        if (STOP_RE.matches(low)) return LocalIntent.StopSpeaking
        if (GREETING_RE.matches(low)) {
            return LocalIntent.ConversationalFastReply("Yes ${ctx.creatorName}, listening.", "READY")
        }
        if (CREATOR_RE.matches(low)) {
            return LocalIntent.ConversationalFastReply("You're ${ctx.creatorName} — my creator.", "AIRA")
        }
        if (HOW_ARE_YOU_RE.matches(low)) {
            return LocalIntent.ConversationalFastReply("All systems green, ${ctx.creatorName}.", "ONLINE")
        }
        if (low in setOf("what time is it", "what's the time", "time", "tell me the time", "current time")) return LocalIntent.TimeNow
        if (low in setOf("what is today's date", "what's today's date", "date", "what day is it", "today's date")) return LocalIntent.DateNow
        if (low in setOf("battery", "battery level", "check battery", "check battery and ram", "battery and ram", "whats my battery", "what's my battery", "vitals", "system vitals", "ram", "device status", "phone status")) {
            return LocalIntent.DeviceVitals
        }

        // Bare one-word toggles (e.g., fast wake: "ayrah flashlight", "aira lights")
        if (low in setOf("flashlight", "torch", "light", "lights", "flash", "toggle flashlight", "toggle torch")) {
            return LocalIntent.Flashlight(!ctx.isTorchOn)
        }

        // Contextual pronoun follow-ups ("turn it off", "switch it off", "turn that off", "turn it on")
        if (low in setOf("turn it off", "switch it off", "turn that off", "shut it off", "turn off", "switch off", "off")) {
            return when {
                ctx.isTorchOn || ctx.lastSubjectType == ConversationContextSnapshot.SUBJECT_FLASHLIGHT ->
                    LocalIntent.Flashlight(false)
                ctx.lastSubjectType == ConversationContextSnapshot.SUBJECT_APP && ctx.lastAppName.isNotBlank() ->
                    LocalIntent.CloseApp(ctx.lastAppName)
                ctx.lastSubjectType == ConversationContextSnapshot.SUBJECT_MEDIA ->
                    LocalIntent.Media("play_pause")
                ctx.lastSubjectType == ConversationContextSnapshot.SUBJECT_SETTINGS ->
                    LocalIntent.GlobalNav("back")
                else -> LocalIntent.Flashlight(false)
            }
        }
        if (low in setOf("turn it on", "switch it on", "turn that on", "turn on", "switch on", "on")) {
            return when (ctx.lastSubjectType) {
                ConversationContextSnapshot.SUBJECT_APP ->
                    if (ctx.lastAppName.isNotBlank()) LocalIntent.OpenApp(ctx.lastAppName) else LocalIntent.Flashlight(true)
                ConversationContextSnapshot.SUBJECT_MEDIA -> LocalIntent.Media("play_pause")
                ConversationContextSnapshot.SUBJECT_SETTINGS ->
                    LocalIntent.OpenSettings(ctx.lastSettingsPanel.ifBlank { "main" })
                else -> LocalIntent.Flashlight(true)
            }
        }

        if (low in setOf("flashlight on", "turn on flashlight", "turn on the flashlight", "torch on", "turn on torch", "switch on torch", "turn on light", "light on", "lights on", "flash on", "lamp on") || DARK_TORCH_ON_RE.matches(low)) {
            return LocalIntent.Flashlight(true)
        }
        if (low in setOf("flashlight off", "turn off flashlight", "turn off the flashlight", "torch off", "turn off torch", "switch off torch", "turn off light", "light off", "lights off", "flash off", "lamp off", "kill the light") || DARK_TORCH_OFF_RE.matches(low)) {
            return LocalIntent.Flashlight(false)
        }
        if (BATTERY_CHAT_RE.matches(low)) {
            return LocalIntent.DeviceVitals
        }

        when (low) {
            "volume up", "turn up volume", "turn it up", "speak louder", "increase volume", "louder", "raise volume" -> return LocalIntent.Volume("up")
            "volume down", "turn down volume", "turn it down", "too loud", "decrease volume", "quieter", "lower volume" -> return LocalIntent.Volume("down")
            "max volume", "full volume", "volume max" -> return LocalIntent.Volume("max")
            "mute", "mute volume", "silence" -> return LocalIntent.Volume("mute")
            "unmute", "unmute volume", "sound on" -> return LocalIntent.Volume("unmute")
            "play", "pause", "play pause", "resume", "play music", "pause music", "stop music",
            "pause video", "stop video", "resume video", "play video", "pause song", "resume song" -> return LocalIntent.Media("play_pause")
            "next track", "next song", "skip song", "skip track", "next" -> return LocalIntent.Media("next")
            "previous track", "previous song", "last song", "previous" -> return LocalIntent.Media("previous")
            "scroll down", "swipe down", "next reel", "next short", "next video", "scroll next" -> return LocalIntent.Scroll("down")
            "scroll up", "swipe up", "previous reel", "previous short" -> return LocalIntent.Scroll("up")
            "swipe left", "scroll left" -> return LocalIntent.Scroll("left")
            "swipe right", "scroll right" -> return LocalIntent.Scroll("right")
            "go back", "back" -> return LocalIntent.GlobalNav("back")
            "go home", "home screen" -> return LocalIntent.GlobalNav("home")
            "recents", "recent apps", "show recents" -> return LocalIntent.GlobalNav("recents")
            "notifications", "open notifications", "show notifications" -> return LocalIntent.GlobalNav("notifications")
            "quick settings", "open quick settings", "control center" -> return LocalIntent.GlobalNav("quick_settings")
            "lock screen", "lock phone", "lock my phone" -> return LocalIntent.GlobalNav("lock_screen")
            "take a screenshot", "take screenshot", "screenshot", "capture screen" -> return LocalIntent.TakeScreenshot
            "open camera", "camera", "take a photo", "take photo" -> return LocalIntent.OpenCamera(selfie = false)
            "take a selfie", "selfie", "front camera" -> return LocalIntent.OpenCamera(selfie = true)
            "what's in my clipboard", "whats in my clipboard", "read clipboard", "show clipboard" -> return LocalIntent.ReadClipboard
            "what do you remember", "show my notes", "list memories", "my memories", "show notes" -> return LocalIntent.ListMemories
            "forget everything", "forget everything you remember", "clear memories", "clear notes" -> return LocalIntent.ClearMemories
            // Settings panels (exact fallback)
            "settings", "open settings" -> return LocalIntent.OpenSettings("main")
        }

        SETTINGS_RE.matchEntire(low)?.let { m ->
            val key = m.groupValues[1].lowercase()
            val panel = when {
                key.contains("wi") || key.contains("internet") -> "wifi"
                key.contains("bluetooth") -> "bluetooth"
                key.contains("display") || key.contains("brightness") -> "display"
                key.contains("sound") || key.contains("audio") || key.contains("ringtone") -> "sound"
                key.contains("dnd") || key.contains("disturb") || key.contains("focus") -> "dnd"
                key.contains("hotspot") || key.contains("tether") -> "hotspot"
                key.contains("location") || key.contains("gps") -> "location"
                key.contains("battery") || key.contains("power") -> "battery"
                else -> "main"
            }
            return LocalIntent.OpenSettings(panel)
        }

        if (SCREEN_RE.containsMatchIn(low)) {
            return LocalIntent.InspectScreen(text)
        }

        COPY_RE.matchEntire(text)?.let { m ->
            val payload = m.groupValues[1].trim()
            if (payload.isNotEmpty()) return LocalIntent.CopyClipboard(payload)
        }

        REMEMBER_RE.matchEntire(text)?.let { m ->
            val note = m.groupValues[1].trim().trimEnd('.')
            if (note.isNotEmpty()) return LocalIntent.RememberNote(note)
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

        // Only match WhatsApp when the word "whatsapp" or "wp" is actually present
        if (low.contains("whatsapp") || low.startsWith("wp ")) {
            WHATSAPP_RE.matchEntire(text)?.let { m ->
                val rawTarget = m.groupValues[1].trim()
                val target = if (rawTarget.none { it.isLetter() }) rawTarget.filter { it.isDigit() || it == '+' } else rawTarget
                val msg = m.groupValues[2].trim()
                if (target.isNotEmpty() && msg.isNotEmpty()) return LocalIntent.SendWhatsApp(target, msg)
            }
        }

        SMS_RE.matchEntire(text)?.let { m ->
            val rawTarget = m.groupValues[1].trim()
            val target = if (rawTarget.none { it.isLetter() }) rawTarget.filter { it.isDigit() || it == '+' } else rawTarget
            val msg = m.groupValues[2].trim()
            if (target.isNotEmpty() && msg.isNotEmpty()) return LocalIntent.SendSms(target, msg)
        }

        CALL_RE.matchEntire(text)?.let { m ->
            val rawTarget = m.groupValues[1].trim().trimEnd('.', '!', '?')
            val isDigitsOnly = rawTarget.none { it.isLetter() }
            val normalized = if (isDigitsOnly) rawTarget.filter { it.isDigit() || it == '+' } else rawTarget
            if (normalized.length >= 2) return LocalIntent.CallNumber(normalized)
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
            val rawTarget = m.groupValues[1].trim().trimEnd('.', '!', '?')
            if (rawTarget.startsWith("https://") || rawTarget.startsWith("http://")) {
                return LocalIntent.OpenUrl(rawTarget)
            }
            val mapped = APP_ALIASES[rawTarget.lowercase()] ?: rawTarget
            if (mapped.isNotEmpty()) {
                return LocalIntent.OpenApp(mapped)
            }
        }

        // Close apps ("close whatsapp", "exit telegram", "close it", "close this app")
        if (low in setOf("close it", "close this", "close this app", "close app", "exit app", "exit", "quit app", "shut it", "dismiss app")) {
            return LocalIntent.CloseApp(ctx.lastAppName.ifBlank { "current" })
        }
        CLOSE_APP_RE.matchEntire(text)?.let { m ->
            val rawTarget = m.groupValues[1].trim().trimEnd('.', '!', '?')
            val lowTarget = rawTarget.lowercase()
            // Avoid matching "close talking", "close music", "close flashlight"
            if (lowTarget !in setOf("talking", "listening", "music", "audio", "flashlight", "torch", "light", "lights")) {
                val mapped = when (lowTarget) {
                    "it", "this", "that", "app", "current", "current app", "this app" -> ctx.lastAppName.ifBlank { "current" }
                    else -> APP_ALIASES[lowTarget] ?: rawTarget
                }
                if (mapped.isNotEmpty()) {
                    return LocalIntent.CloseApp(mapped)
                }
            }
        }

        return null
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
