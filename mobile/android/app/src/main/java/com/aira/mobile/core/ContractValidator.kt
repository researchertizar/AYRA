package com.aira.mobile.core

import com.aira.mobile.actions.AccessibilitySecurityPolicy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

sealed interface ValidationOutcome {
    data class ValidCall(val call: ValidatedToolCall) : ValidationOutcome
    data class ValidPlan(val calls: List<ValidatedToolCall>, val explanation: String) : ValidationOutcome
    data class ValidAutomation(val draft: AutomationRuleDraft, val summary: String) : ValidationOutcome
    data class ValidMemory(val proposal: ModelProposal.MemoryProposal) : ValidationOutcome
    data class Conversational(val text: String) : ValidationOutcome
    data class Clarify(val question: String, val options: List<String>) : ValidationOutcome
    data class Rejected(val reason: String) : ValidationOutcome
}

/**
 * Pure-Kotlin strict contract parser & validator (zero Android / org.json dependency so it
 * executes deterministically on JVM unit tests).
 *
 * Accepts BOTH:
 * 1. Canonical AYRA Rev 1.0 JSON proposals (`{"type":"tool_call","tool_id":"...","args":{...}}`,
 *    `{"type":"plan","steps":[...]}`, `{"type":"automation_proposal","rule":{...}}`,
 *    `{"type":"memory_proposal",...}`, `{"type":"clarification",...}`, `{"type":"conversation",...}`)
 * 2. Compact `<action>{"tool":"..."}</action>` blocks from tiny 0.5B/1.5B offline local LLMs,
 *    normalizing them through the exact same `ToolRegistry` schema and `additionalProperties=false` gate!
 */
object ContractValidator {
    private val THINK_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val ACTION_TAG_RE = Regex("<action>\\s*(\\{[\\s\\S]*?\\})\\s*</action>", RegexOption.IGNORE_CASE)
    private val FENCED_JSON_RE = Regex("```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```", RegexOption.IGNORE_CASE)

    private val LEGACY_TOOL_MAP = mapOf(
        "flashlight" to "device.flashlight.set",
        "torch" to "device.flashlight.set",
        "open_app" to "app.open",
        "app" to "app.open",
        "close_app" to "app.close",
        "kill_app" to "app.close",
        "exit_app" to "app.close",
        "open_settings" to "settings.open",
        "settings" to "settings.open",
        "volume" to "audio.volume.set",
        "ringer" to "audio.ringer.set",
        "dnd" to "audio.dnd.set",
        "wifi" to "connectivity.wifi.set",
        "bluetooth" to "connectivity.bluetooth.set",
        "airplane" to "connectivity.airplane.set",
        "brightness" to "display.brightness.set",
        "rotation" to "display.rotation.set",
        "timeout" to "display.timeout.set",
        "media" to "media.playback.control",
        "set_alarm" to "alarm.create",
        "alarm" to "alarm.create",
        "set_timer" to "timer.start",
        "timer" to "timer.start",
        "set_reminder" to "reminder.create",
        "reminder" to "reminder.create",
        "call" to "call.prepare",
        "dial" to "call.prepare",
        "whatsapp" to "whatsapp.prepare",
        "sms" to "sms.prepare",
        "text" to "sms.prepare",
        "tap" to "ui.tap",
        "click" to "ui.tap",
        "scroll" to "ui.scroll",
        "type" to "ui.type",
        "nav" to "ui.nav",
        "camera" to "camera.open",
        "screenshot" to "screen.screenshot",
        "remember" to "memory.remember",
        "note" to "memory.remember"
    )

    private val FORBIDDEN_META_KEYS = setOf(
        "principal", "principal_id", "authorized", "approval_token", "grant_id", "bypass_policy", "risk"
    )

    const val AGENT_SYSTEM_PROMPT = """
You are AYRA, a fast, calm, single-owner personal AI assistant.
Your ONLY job is to understand the owner's natural English and return EITHER a concise spoken reply OR ONE strict JSON block inside <action>...</action>.
You NEVER claim an action succeeded before the runtime executes it.

Supported <action> JSON formats:
1) Single tool call:
<action>{"type":"tool_call","tool_id":"TOOL_ID","args":{...}}</action>
Core tool_ids:
- device.flashlight.set: {"on":true|false}
- audio.ringer.set: {"mode":"ring|vibrate|silent","duration_minutes":60}
- audio.dnd.set: {"enabled":true|false,"duration_minutes":60}
- audio.volume.set: {"action":"up|down|mute|unmute|max|set","stream":"media|ring|alarm","percent":70}
- connectivity.wifi.set: {"enabled":true|false}
- connectivity.bluetooth.set: {"enabled":true|false}
- connectivity.mobile_data.open: {}
- connectivity.hotspot.open: {}
- connectivity.airplane.set: {"enabled":true|false}
- display.brightness.set: {"percent":80}
- display.rotation.set: {"auto_rotate":true|false}
- display.timeout.set: {"seconds":60}
- settings.open: {"panel":"wifi|bluetooth|display|sound|dnd|hotspot|battery|location|main"}
- app.open: {"name":"WhatsApp"}
- app.close: {"name":"WhatsApp"}
- app.open_link: {"url":"https://..."}
- reminder.create: {"title":"Call doctor","hour":17,"minute":30} or {"title":"Check tea","delay_seconds":300}
- reminder.list: {}
- reminder.delete: {"query":"doctor"}
- alarm.create: {"hour":6,"minute":0,"label":"Wake up"}
- timer.start: {"seconds":300,"label":"Timer"}
- prayer.compute: {"prayer":"all|fajr|dhuhr|asr|maghrib|isha"}
- memory.remember: {"note":"Owner prefers dark roast coffee","kind":"preference"}
- call.prepare: {"target":"Mom"}
- whatsapp.prepare: {"target":"Rahul","message":"On my way"}
- sms.prepare: {"target":"Mom","message":"Reached safely"}
- ui.tap: {"text":"Send"} | ui.scroll: {"direction":"down|up|left|right"} | ui.type: {"text":"hello"} | ui.nav: {"action":"back|home|recents|notifications"}

2) Dynamic or recurring automation rule (e.g. daily tasks, shifting Azaan/prayer times, solar, or HTTPS JSON API monitor):
<action>{"type":"automation_proposal","name":"Fajr Wake-Up","trigger_kind":"dynamic_prayer","prayer":"fajr","offset_minutes":-20,"recurrence":"daily","action_tool":"alarm.create","label":"Fajr prayer"}</action>
(trigger_kind: "daily" | "dynamic_prayer" | "dynamic_solar" | "dynamic_http_json")

3) Multi-step bounded plan (max 5 steps):
<action>{"type":"plan","explanation":"Turn on torch and open camera","steps":[{"tool_id":"device.flashlight.set","args":{"on":true}},{"tool_id":"camera.open","args":{"selfie":false}}]}</action>

4) Clarification when critical info is missing:
<action>{"type":"clarification","question":"Do you want internet tethering hotspot or local-only Wi-Fi hotspot?"}</action>

For normal conversation, reply naturally in 1-3 short spoken sentences with no <action> tag.
"""

    fun parseAndValidateModelOutput(rawOutput: String): Pair<String, ValidationOutcome> {
        if (rawOutput.toByteArray(Charsets.UTF_8).size > ToolRegistry.MAX_PROPOSAL_BYTES * 2) {
            return "" to ValidationOutcome.Rejected("Model response exceeded safe byte limit.")
        }
        val withoutThink = THINK_RE.replace(rawOutput, " ").trim()
        val tagged = ACTION_TAG_RE.find(withoutThink) ?: FENCED_JSON_RE.find(withoutThink)
        if (tagged != null) {
            val jsonPart = tagged.groupValues[1].trim()
            val spoken = withoutThink.removeRange(tagged.range).replace(Regex("\\s+"), " ").trim()
            return spoken to validateJsonEnvelope(jsonPart)
        }
        // Check if entire output is a bare JSON object
        if (withoutThink.startsWith("{") && withoutThink.endsWith("}")) {
            return "" to validateJsonEnvelope(withoutThink)
        }
        return withoutThink to ValidationOutcome.Conversational(withoutThink.ifBlank { "Done." })
    }

    fun validateJsonEnvelope(rawJson: String): ValidationOutcome {
        if (rawJson.toByteArray(Charsets.UTF_8).size > ToolRegistry.MAX_PROPOSAL_BYTES) {
            return ValidationOutcome.Rejected("Proposal payload exceeded ${ToolRegistry.MAX_PROPOSAL_BYTES} bytes.")
        }
        val parsed = MiniJsonParser.parseObject(rawJson)
            ?: return ValidationOutcome.Rejected("Malformed JSON proposal rejected.")

        // Security rule (Spec §5.1 & §14.2): reject any forged authorization/principal/grant fields
        val forgedKey = parsed.keys.firstOrNull { it.lowercase(Locale.US) in FORBIDDEN_META_KEYS }
        if (forgedKey != null) {
            return ValidationOutcome.Rejected("Untrusted authorization field '$forgedKey' rejected.")
        }

        val type = (parsed["type"] as? String)?.lowercase(Locale.US)?.trim()
        return when {
            type == "conversation" -> {
                val txt = (parsed["text"] as? String)?.trim().orEmpty()
                if (txt.isEmpty()) ValidationOutcome.Rejected("Empty conversation proposal.")
                else ValidationOutcome.Conversational(txt)
            }
            type == "clarification" -> {
                val q = (parsed["question"] as? String)?.trim().orEmpty()
                if (q.isEmpty()) ValidationOutcome.Rejected("Clarification missing question.")
                else {
                    val opts = (parsed["allowed_options"] as? List<*>)?.mapNotNull { it?.toString()?.trim() }.orEmpty()
                    ValidationOutcome.Clarify(q, opts)
                }
            }
            type == "plan" -> validatePlanObject(parsed)
            type == "automation_proposal" -> validateAutomationObject(parsed)
            type == "memory_proposal" -> validateMemoryObject(parsed)
            type == "tool_call" || parsed.containsKey("tool_id") -> {
                val allowedTop = setOf("type", "tool_id", "args", "version")
                val unknownTop = parsed.keys.firstOrNull { it !in allowedTop }
                if (unknownTop != null) {
                    return ValidationOutcome.Rejected("Unexpected envelope field '$unknownTop'.")
                }
                val toolId = (parsed["tool_id"] as? String)?.trim().orEmpty()
                val argsObj = parsed["args"]
                if (argsObj != null && argsObj !is Map<*, *>) {
                    return ValidationOutcome.Rejected("'args' must be a JSON object.")
                }
                @Suppress("UNCHECKED_CAST")
                val argsMap = (argsObj as? Map<String, Any?>).orEmpty()
                if (argsMap.keys.any { it.lowercase(Locale.US) in FORBIDDEN_META_KEYS }) {
                    return ValidationOutcome.Rejected("Forged security metadata inside tool args rejected.")
                }
                validateToolCall(toolId, argsMap)
            }
            parsed.containsKey("tool") -> validateLegacyCompactAction(parsed)
            else -> ValidationOutcome.Rejected("Unrecognized proposal schema.")
        }
    }

    private fun validatePlanObject(parsed: Map<String, Any?>): ValidationOutcome {
        val allowedTop = setOf("type", "steps", "explanation")
        val extra = parsed.keys.firstOrNull { it !in allowedTop }
        if (extra != null) return ValidationOutcome.Rejected("Unexpected plan field '$extra'.")

        val rawSteps = parsed["steps"] as? List<*>
            ?: return ValidationOutcome.Rejected("Plan 'steps' must be an array.")
        if (rawSteps.isEmpty()) return ValidationOutcome.Rejected("Plan cannot have 0 steps.")
        if (rawSteps.size > ToolRegistry.MAX_PLAN_STEPS) {
            return ValidationOutcome.Rejected("Plan exceeds maximum ${ToolRegistry.MAX_PLAN_STEPS} steps (${rawSteps.size}).")
        }
        val validated = ArrayList<ValidatedToolCall>(rawSteps.size)
        for ((idx, item) in rawSteps.withIndex()) {
            val stepMap = item as? Map<*, *>
                ?: return ValidationOutcome.Rejected("Plan step ${idx + 1} is not an object.")
            val stepKeys = stepMap.keys.map { it.toString() }
            if (stepKeys.any { it !in setOf("tool_id", "args") }) {
                return ValidationOutcome.Rejected("Unexpected field in plan step ${idx + 1}.")
            }
            val tId = (stepMap["tool_id"] as? String).orEmpty()
            @Suppress("UNCHECKED_CAST")
            val sArgs = (stepMap["args"] as? Map<String, Any?>).orEmpty()
            when (val res = validateToolCall(tId, sArgs)) {
                is ValidationOutcome.ValidCall -> validated.add(res.call)
                is ValidationOutcome.Rejected -> return ValidationOutcome.Rejected("Step ${idx + 1}: ${res.reason}")
                else -> return ValidationOutcome.Rejected("Invalid step ${idx + 1}.")
            }
        }
        val explanation = (parsed["explanation"] as? String)?.trim().orEmpty()
        return ValidationOutcome.ValidPlan(validated, explanation)
    }

    private fun validateAutomationObject(parsed: Map<String, Any?>): ValidationOutcome {
        @Suppress("UNCHECKED_CAST")
        val ruleSrc = (parsed["rule"] as? Map<String, Any?>) ?: parsed
        if (ruleSrc.keys.any { it.lowercase(Locale.US) in FORBIDDEN_META_KEYS }) {
            return ValidationOutcome.Rejected("Automation proposal cannot supply runtime grant_id or auth fields.")
        }
        val name = (ruleSrc["name"] as? String)?.trim().orEmpty().ifEmpty { "AYRA Automation" }
        @Suppress("UNCHECKED_CAST")
        val triggerMap = ruleSrc["trigger"] as? Map<String, Any?>
        val rawKind = ((triggerMap?.get("kind") ?: ruleSrc["trigger_kind"]) as? String)
            ?.lowercase(Locale.US)?.trim().orEmpty()
        val normalizedKind = when (rawKind) {
            "dynamic_prayer_time", "dynamic_prayer", "prayer", "azaan" -> "dynamic_prayer"
            "dynamic_solar", "solar", "sunrise", "sunset" -> "dynamic_solar"
            "dynamic_http_json", "http_json", "api" -> "dynamic_http_json"
            "daily", "recurring", "time" -> "daily"
            "once", "one_shot" -> "once"
            "battery_low", "battery" -> "battery_low"
            else -> return ValidationOutcome.Rejected("Unsupported automation trigger '$rawKind'.")
        }

        val prayer = ((triggerMap?.get("prayer") ?: ruleSrc["prayer"]) as? String)?.lowercase(Locale.US)?.trim().orEmpty()
        if (normalizedKind == "dynamic_prayer" && prayer !in setOf("fajr", "sunrise", "dhuhr", "asr", "maghrib", "isha")) {
            return ValidationOutcome.Rejected("Invalid prayer name '$prayer'.")
        }
        val offset = toIntSafe(triggerMap?.get("offset_minutes") ?: ruleSrc["offset_minutes"]) ?: 0
        if (offset !in -180..180) {
            return ValidationOutcome.Rejected("Prayer/solar offset_minutes out of bounds (-180..180).")
        }
        val hour = toIntSafe(triggerMap?.get("hour") ?: ruleSrc["hour"]) ?: -1
        val minute = toIntSafe(triggerMap?.get("minute") ?: ruleSrc["minute"]) ?: 0
        if (normalizedKind == "daily" && (hour !in 0..23 || minute !in 0..59)) {
            return ValidationOutcome.Rejected("Daily automation requires valid hour (0-23) and minute (0-59).")
        }
        val apiUrl = ((triggerMap?.get("api_url") ?: ruleSrc["api_url"]) as? String)?.trim().orEmpty()
        if (normalizedKind == "dynamic_http_json" && !apiUrl.lowercase(Locale.US).startsWith("https://")) {
            return ValidationOutcome.Rejected("Dynamic API automation requires an https:// endpoint.")
        }
        val jsonField = ((triggerMap?.get("json_field") ?: ruleSrc["json_field"]) as? String)?.trim().orEmpty()
        val targetVal = ((triggerMap?.get("target_value") ?: ruleSrc["target_value"])?.toString())?.trim().orEmpty()

        val recurrence = ((triggerMap?.get("recurrence") ?: ruleSrc["recurrence"]) as? String)
            ?.lowercase(Locale.US)?.trim().orEmpty().ifEmpty { "daily" }

        val actionTool = ((ruleSrc["action_tool"] ?: "reminder.notify") as? String)?.trim().orEmpty()
        val label = ((ruleSrc["label"] ?: name) as? String)?.trim().orEmpty()
        val draft = AutomationRuleDraft(
            name = name.take(80),
            triggerKind = normalizedKind,
            hour24 = hour,
            minute = minute,
            prayerName = prayer,
            offsetMinutes = offset,
            recurrence = recurrence,
            apiUrl = apiUrl,
            jsonField = jsonField,
            targetValue = targetVal,
            actionToolId = actionTool,
            actionArgs = mapOf("label" to label.take(120))
        )
        return ValidationOutcome.ValidAutomation(draft, name)
    }

    private fun validateMemoryObject(parsed: Map<String, Any?>): ValidationOutcome {
        val kindStr = (parsed["kind"] as? String)?.lowercase(Locale.US)?.trim().orEmpty()
        val kind = when (kindStr) {
            "correction" -> MemoryKind.CORRECTION
            "alias" -> MemoryKind.ALIAS
            "preference" -> MemoryKind.PREFERENCE
            else -> MemoryKind.FACT
        }
        val content = (parsed["content"] as? String)?.trim().orEmpty()
        val triggerPhrase = (parsed["trigger_phrase"] as? String)?.trim().orEmpty()
        val targetCommand = (parsed["target_command"] as? String)?.trim().orEmpty()
        if (content.isEmpty() && targetCommand.isEmpty()) {
            return ValidationOutcome.Rejected("Empty memory proposal.")
        }
        val sensitive = (parsed["sensitive"] as? Boolean) == true
        return ValidationOutcome.ValidMemory(
            ModelProposal.MemoryProposal(
                kind = kind,
                content = content.ifEmpty { "$triggerPhrase -> $targetCommand" },
                triggerPhrase = triggerPhrase,
                targetCommand = targetCommand,
                sensitivity = if (sensitive) MemorySensitivity.LOCAL_ONLY_SENSITIVE else MemorySensitivity.STANDARD
            )
        )
    }

    private fun validateLegacyCompactAction(parsed: Map<String, Any?>): ValidationOutcome {
        val rawTool = (parsed["tool"] as? String)?.lowercase(Locale.US)?.trim().orEmpty()
        val args = HashMap<String, Any?>(parsed)
        args.remove("tool")
        args.remove("type")

        return when (rawTool) {
            "search_web", "google" -> {
                val q = (args["query"] as? String)?.trim().orEmpty()
                if (q.isEmpty()) ValidationOutcome.Rejected("Missing search query.")
                else validateToolCall("app.open_link", mapOf("url" to "https://www.google.com/search?q=${encode(q)}"))
            }
            "search_youtube", "youtube" -> {
                val q = (args["query"] as? String)?.trim().orEmpty()
                if (q.isEmpty()) ValidationOutcome.Rejected("Missing YouTube query.")
                else validateToolCall("app.open_link", mapOf("url" to "https://www.youtube.com/results?search_query=${encode(q)}"))
            }
            "maps", "navigate" -> {
                val q = (args["query"] as? String)?.trim().orEmpty()
                if (q.isEmpty()) ValidationOutcome.Rejected("Missing Maps query.")
                else validateToolCall("app.open_link", mapOf("url" to "https://www.google.com/maps/search/?api=1&query=${encode(q)}"))
            }
            else -> {
                val mappedId = LEGACY_TOOL_MAP[rawTool] ?: rawTool
                validateToolCall(mappedId, args)
            }
        }
    }

    fun validateToolCall(rawToolId: String, args: Map<String, Any?>): ValidationOutcome {
        val descriptor = ToolRegistry.find(rawToolId)
            ?: return ValidationOutcome.Rejected("Unknown or unregistered tool '$rawToolId'.")

        if (descriptor.risk == RiskTier.R4) {
            return ValidationOutcome.Rejected("Tool '${descriptor.id}' is excluded (Risk R4).")
        }

        // Strict additionalProperties = false enforcement
        val unexpectedField = args.keys.firstOrNull { it !in descriptor.allowedFields }
        if (unexpectedField != null) {
            return ValidationOutcome.Rejected("Unexpected argument '$unexpectedField' for '${descriptor.id}'.")
        }

        // Required fields check
        val missingField = descriptor.requiredFields.firstOrNull { key ->
            val v = args[key]
            v == null || (v is String && v.isBlank())
        }
        if (missingField != null) {
            return ValidationOutcome.Rejected("Missing required argument '$missingField' for '${descriptor.id}'.")
        }

        // Domain value bounds validation
        val normalized = HashMap<String, Any?>(args.size)
        for ((k, v) in args) {
            if (v is Double && (!v.isFinite())) {
                return ValidationOutcome.Rejected("Non-finite numeric value for '$k'.")
            }
            if (v is String && v.length > 1_200) {
                return ValidationOutcome.Rejected("Argument '$k' exceeds maximum length.")
            }
            normalized[k] = v
        }

        when (descriptor.id) {
            "audio.ringer.set" -> {
                val mode = (normalized["mode"] as? String)?.lowercase(Locale.US)?.trim()
                if (mode !in setOf("ring", "normal", "vibrate", "silent")) {
                    return ValidationOutcome.Rejected("Invalid ringer mode '$mode'.")
                }
                normalized["mode"] = if (mode == "normal") "ring" else mode
                if (normalized.containsKey("duration_minutes")) {
                    val dur = toIntSafe(normalized["duration_minutes"])
                        ?: return ValidationOutcome.Rejected("duration_minutes must be an integer.")
                    if (dur !in 1..1440) return ValidationOutcome.Rejected("duration_minutes out of range (1..1440).")
                    normalized["duration_minutes"] = dur
                }
            }
            "audio.volume.set" -> {
                if (normalized.containsKey("percent")) {
                    val pct = toIntSafe(normalized["percent"])
                        ?: return ValidationOutcome.Rejected("Volume percent must be an integer.")
                    if (pct !in 0..100) return ValidationOutcome.Rejected("Volume percent out of range (0..100).")
                    normalized["percent"] = pct
                }
            }
            "display.brightness.set" -> {
                val pct = toIntSafe(normalized["percent"])
                    ?: return ValidationOutcome.Rejected("Brightness percent must be an integer.")
                if (pct !in 0..100) return ValidationOutcome.Rejected("Brightness percent out of range (0..100).")
                normalized["percent"] = pct
            }
            "display.timeout.set" -> {
                val sec = toIntSafe(normalized["seconds"])
                    ?: return ValidationOutcome.Rejected("Timeout seconds must be an integer.")
                if (sec !in 15..1800) return ValidationOutcome.Rejected("Timeout seconds out of range (15..1800).")
                normalized["seconds"] = sec
            }
            "alarm.create" -> {
                val h = toIntSafe(normalized["hour"])
                    ?: return ValidationOutcome.Rejected("Alarm hour must be an integer.")
                val m = toIntSafe(normalized["minute"] ?: 0)
                    ?: return ValidationOutcome.Rejected("Alarm minute must be an integer.")
                if (h !in 0..23 || m !in 0..59) {
                    return ValidationOutcome.Rejected("Alarm time out of range ($h:$m).")
                }
                normalized["hour"] = h
                normalized["minute"] = m
            }
            "timer.start" -> {
                val s = toIntSafe(normalized["seconds"])
                    ?: return ValidationOutcome.Rejected("Timer seconds must be an integer.")
                if (s !in 1..86_400) return ValidationOutcome.Rejected("Timer seconds out of range (1..86400).")
                normalized["seconds"] = s
            }
            "app.open_link" -> {
                val u = (normalized["url"] as? String).orEmpty()
                if (!AccessibilitySecurityPolicy.isSafeWebUrl(u)) {
                    return ValidationOutcome.Rejected("Unsafe or non-web URL rejected.")
                }
            }
        }

        val canonical = canonicalArgsHash(descriptor.id, normalized)
        return ValidationOutcome.ValidCall(
            ValidatedToolCall(
                descriptor = descriptor,
                args = normalized,
                canonicalHash = canonical
            )
        )
    }

    fun canonicalArgsHash(toolId: String, args: Map<String, Any?>): String {
        val sorted = args.entries.sortedBy { it.key }.joinToString("|") { "${it.key}=${it.value}" }
        val digest = MessageDigest.getInstance("SHA-256").digest("$toolId::$sorted".toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun toIntSafe(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> if (v in Int.MIN_VALUE..Int.MAX_VALUE) v.toInt() else null
        is Double -> if (v.isFinite() && v % 1.0 == 0.0) v.toInt() else null
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun encode(v: String): String = URLEncoder.encode(v, StandardCharsets.UTF_8.name())
}

/**
 * Dependency-free recursive JSON object/array/primitive parser for strict contract validation
 * in both Android runtime and pure-JVM JUnit tests.
 */
internal object MiniJsonParser {
    fun parseObject(src: String): Map<String, Any?>? {
        val p = Cursor(src.trim())
        val v = p.readValue() ?: return null
        p.skipWs()
        if (!p.eof() || v !is Map<*, *>) return null
        @Suppress("UNCHECKED_CAST")
        return v as Map<String, Any?>
    }

    private class Cursor(private val s: String) {
        private var i = 0

        fun eof(): Boolean = i >= s.length

        fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun readValue(): Any? {
            skipWs()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> readObj()
                '[' -> readArr()
                '"' -> readStr()
                't', 'f' -> readBool()
                'n' -> readNull()
                '-', in '0'..'9' -> readNum()
                else -> null
            }
        }

        private fun readObj(): Map<String, Any?>? {
            if (s[i] != '{') return null
            i++
            skipWs()
            val out = LinkedHashMap<String, Any?>()
            if (i < s.length && s[i] == '}') {
                i++
                return out
            }
            while (i < s.length) {
                skipWs()
                if (i >= s.length || s[i] != '"') return null
                val key = readStr() ?: return null
                skipWs()
                if (i >= s.length || s[i] != ':') return null
                i++
                val valueExistsBefore = i
                skipWs()
                if (i >= s.length) return null
                val isNullLit = s.startsWith("null", i)
                val v = readValue()
                if (v == null && !isNullLit && i == valueExistsBefore) return null
                out[key] = v
                skipWs()
                if (i >= s.length) return null
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return out
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readArr(): List<Any?>? {
            if (s[i] != '[') return null
            i++
            skipWs()
            val out = ArrayList<Any?>()
            if (i < s.length && s[i] == ']') {
                i++
                return out
            }
            while (i < s.length) {
                skipWs()
                val isNullLit = s.startsWith("null", i)
                val v = readValue()
                if (v == null && !isNullLit) return null
                out.add(v)
                skipWs()
                if (i >= s.length) return null
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return out
                    }
                    else -> return null
                }
            }
            return null
        }

        private fun readStr(): String? {
            if (s[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= s.length) return null
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) return null
                            val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        private fun readBool(): Boolean? = when {
            s.startsWith("true", i) -> { i += 4; true }
            s.startsWith("false", i) -> { i += 5; false }
            else -> null
        }

        private fun readNull(): Any? {
            if (s.startsWith("null", i)) {
                i += 4
                return null
            }
            return null
        }

        private fun readNum(): Number? {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val sub = s.substring(start, i)
            return if (sub.contains('.') || sub.contains('e', true)) {
                sub.toDoubleOrNull()?.takeIf { it.isFinite() }
            } else {
                sub.toLongOrNull()?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it }
            }
        }
    }
}
