package com.aira.mobile.brain

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class ParsedAgentResponse(
    val spokenReply: String,
    val action: LocalIntent? = null
)

/**
 * Pure-Kotlin agent response parser (zero org.json dependency so it runs cleanly on JVM tests).
 * Strips <think>...</think> blocks from reasoning models and extracts optional
 * <action>{"tool":"..."}</action> tool calls into executable LocalIntent objects.
 */
object AgentActionParser {
    private val THINK_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val ACTION_TAG_RE = Regex("<action>\\s*(\\{[\\s\\S]*?\\})\\s*</action>", RegexOption.IGNORE_CASE)
    private val FENCED_JSON_RE = Regex("```json\\s*(\\{[\\s\\S]*?\\})\\s*```", RegexOption.IGNORE_CASE)
    private val STRING_FIELD_RE = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    private val BOOL_FIELD_RE = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE)
    private val NUM_FIELD_RE = Regex("\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?\\d+)")

    const val SYSTEM_TOOL_PROMPT = """
You are AIRA, a sharp, calm, concise personal Android assistant running on the user's phone.
When the user asks you to PERFORM a phone action, include ONE tag on its own line:
<action>{"tool":"NAME",...}</action>
Available tools:
- flashlight: {"tool":"flashlight","on":true|false}
- open_app: {"tool":"open_app","name":"YouTube"}
- close_app: {"tool":"close_app","name":"WhatsApp"}
- open_settings: {"tool":"open_settings","panel":"wifi|bluetooth|display|sound|dnd|hotspot|battery|location|main"}
- volume: {"tool":"volume","action":"up|down|mute|max"}
- media: {"tool":"media","action":"play_pause|next|previous"}
- set_alarm: {"tool":"set_alarm","hour":7,"minute":30,"label":"Wake up"}
- set_timer: {"tool":"set_timer","seconds":300,"label":"Timer"}
- call: {"tool":"call","target":"Mom or +9198..."}
- whatsapp: {"tool":"whatsapp","target":"Rahul","message":"On my way"}
- sms: {"tool":"sms","target":"Mom","message":"Reached safely"}
- search_web: {"tool":"search_web","query":"..."}
- search_youtube: {"tool":"search_youtube","query":"..."}
- maps: {"tool":"maps","query":"..."}
- tap: {"tool":"tap","text":"Subscribe"}
- scroll: {"tool":"scroll","direction":"down|up"}
- type: {"tool":"type","text":"hello"}
- nav: {"tool":"nav","action":"back|home|recents|notifications|quick_settings|lock_screen"}
- camera: {"tool":"camera","selfie":false}
- screenshot: {"tool":"screenshot"}
- remember: {"tool":"remember","note":"..."}
For normal conversation or questions, just reply in 1-3 short spoken-friendly sentences without an <action> tag.
"""

    fun parse(rawOutput: String): ParsedAgentResponse {
        val withoutThink = THINK_RE.replace(rawOutput, " ").trim()
        val actionMatch = ACTION_TAG_RE.find(withoutThink) ?: FENCED_JSON_RE.find(withoutThink)

        val intent = actionMatch?.let { m ->
            parseJsonToIntent(m.groupValues[1])
        }
        val cleanText = if (actionMatch != null) {
            withoutThink.removeRange(actionMatch.range)
        } else {
            withoutThink
        }
            .replace(Regex("\\s+"), " ")
            .trim()

        return ParsedAgentResponse(
            spokenReply = cleanText,
            action = intent
        )
    }

    private fun parseJsonToIntent(json: String): LocalIntent? {
        val strings = HashMap<String, String>()
        STRING_FIELD_RE.findAll(json).forEach { m ->
            strings[m.groupValues[1].lowercase()] = unescape(m.groupValues[2])
        }
        val bools = HashMap<String, Boolean>()
        BOOL_FIELD_RE.findAll(json).forEach { m ->
            bools[m.groupValues[1].lowercase()] = m.groupValues[2].equals("true", ignoreCase = true)
        }
        val nums = HashMap<String, Int>()
        NUM_FIELD_RE.findAll(json).forEach { m ->
            m.groupValues[2].toIntOrNull()?.let { nums[m.groupValues[1].lowercase()] = it }
        }

        return when (strings["tool"]?.lowercase()?.trim()) {
            "flashlight", "torch" -> LocalIntent.Flashlight(bools["on"] ?: true)
            "open_app", "app" -> strings["name"]?.takeIf { it.isNotBlank() }?.let { LocalIntent.OpenApp(it) }
            "close_app", "kill_app", "exit_app" -> LocalIntent.CloseApp(strings["name"]?.ifBlank { "current" } ?: "current")
            "open_settings", "settings" -> LocalIntent.OpenSettings(strings["panel"]?.ifBlank { "main" } ?: "main")
            "volume" -> LocalIntent.Volume(strings["action"]?.ifBlank { "up" } ?: "up")
            "media" -> LocalIntent.Media(strings["action"]?.ifBlank { "play_pause" } ?: "play_pause")
            "set_alarm", "alarm" -> {
                val h = (nums["hour"] ?: return null).coerceIn(0, 23)
                val min = (nums["minute"] ?: 0).coerceIn(0, 59)
                LocalIntent.SetAlarm(h, min, strings["label"]?.ifBlank { "AIRA Alarm" } ?: "AIRA Alarm")
            }
            "set_timer", "timer" -> {
                val s = (nums["seconds"] ?: return null).coerceIn(1, 86400)
                LocalIntent.SetTimer(s, strings["label"]?.ifBlank { "AIRA Timer" } ?: "AIRA Timer")
            }
            "call", "dial" -> strings["target"]?.takeIf { it.isNotBlank() }?.let { LocalIntent.CallNumber(it) }
            "whatsapp" -> {
                val t = strings["target"]?.takeIf { it.isNotBlank() } ?: return null
                val msg = strings["message"]?.takeIf { it.isNotBlank() } ?: return null
                LocalIntent.SendWhatsApp(t, msg)
            }
            "sms", "text" -> {
                val t = strings["target"]?.takeIf { it.isNotBlank() } ?: return null
                val msg = strings["message"]?.takeIf { it.isNotBlank() } ?: return null
                LocalIntent.SendSms(t, msg)
            }
            "search_web", "google" -> strings["query"]?.takeIf { it.isNotBlank() }?.let {
                LocalIntent.OpenUrl("https://www.google.com/search?q=${encode(it)}")
            }
            "search_youtube", "youtube" -> strings["query"]?.takeIf { it.isNotBlank() }?.let {
                LocalIntent.OpenUrl("https://www.youtube.com/results?search_query=${encode(it)}")
            }
            "maps", "navigate" -> strings["query"]?.takeIf { it.isNotBlank() }?.let {
                LocalIntent.OpenUrl("https://www.google.com/maps/search/?api=1&query=${encode(it)}")
            }
            "tap", "click" -> strings["text"]?.takeIf { it.isNotBlank() }?.let { LocalIntent.TapText(it) }
            "scroll" -> LocalIntent.Scroll(strings["direction"]?.ifBlank { "down" } ?: "down")
            "type" -> strings["text"]?.takeIf { it.isNotBlank() }?.let { LocalIntent.TypeText(it) }
            "nav" -> LocalIntent.GlobalNav(strings["action"]?.ifBlank { "back" } ?: "back")
            "camera" -> LocalIntent.OpenCamera(bools["selfie"] ?: false)
            "screenshot" -> LocalIntent.TakeScreenshot
            "remember", "note" -> strings["note"]?.takeIf { it.isNotBlank() }?.let { LocalIntent.RememberNote(it) }
            else -> null
        }
    }

    private fun unescape(value: String): String =
        value
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\\\", "\\")

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
