package com.aira.mobile.core

import java.util.UUID

enum class RiskTier {
    R0, // Public info, time, date, prayer calculation, harmless conversation
    R1, // Safe local read, flashlight, normal media volume, own reminder, app open
    R2, // Connectivity panels, ringer/silence/DND, display settings, memory save/read, dynamic automation
    R3, // Outgoing communication drafts (call/SMS/WhatsApp), destructive deletes, disabling all networks
    R4  // Credential/security changes, payments, bypassing OS protections (NEVER executable)
}

enum class ExecutionDisposition {
    DIRECT,
    USER_ACTION,
    UI_ASSISTED,
    UNAVAILABLE,
    UNKNOWN
}

enum class ExecutionStatus {
    SUCCESS,
    ALREADY_SATISFIED,
    NEEDS_PERMISSION,
    NEEDS_CONFIRMATION,
    NEEDS_USER_ACTION,
    UNSUPPORTED,
    DENIED,
    CANCELLED,
    FAILED,
    TIMEOUT,
    UNVERIFIED,
    PARTIAL
}

enum class SpeakerAuthStatus {
    NOT_ENROLLED,
    VERIFIED_OWNER,
    UNCERTAIN,
    REJECTED
}

enum class AgentTurnState {
    IDLE,
    LISTENING,
    VERIFYING_OWNER,
    UNDERSTANDING,
    AWAITING_CONFIRMATION,
    ACTING,
    SPEAKING,
    OFFLINE_LOCAL_ONLY,
    PAUSED
}

data class OwnerSessionState(
    val principalId: String = "owner",
    val speakerStatus: SpeakerAuthStatus = SpeakerAuthStatus.NOT_ENROLLED,
    val speakerScore: Float = 0f,
    val requireOwnerVoiceForHandsFree: Boolean = false,
    val isVoiceInitiated: Boolean = false,
    val isDeviceUnlocked: Boolean = true,
    val strongAuthVerifiedAtMs: Long = 0L,
    val nowMs: Long = System.currentTimeMillis()
)

data class ToolDescriptor(
    val id: String,
    val version: Int = 1,
    val description: String,
    val risk: RiskTier,
    val requiredFields: Set<String> = emptySet(),
    val allowedFields: Set<String> = emptySet(),
    val executionModes: Set<ExecutionDisposition> = setOf(ExecutionDisposition.DIRECT),
    val automationEligible: Boolean = false,
    val idempotent: Boolean = true,
    val requiresConfirmationWhenUnlocked: Boolean = false
)

enum class MemoryKind {
    FACT,
    PREFERENCE,
    CORRECTION,
    ALIAS
}

enum class MemorySensitivity {
    STANDARD,
    LOCAL_ONLY_SENSITIVE
}

/**
 * General-purpose dynamic trigger definition:
 * - `once`: fires at a specific epoch/time (`hour`, `minute` or `delay_seconds`).
 * - `daily`: recurs every day (or selected `days_of_week`) at `hour`:`minute`.
 * - `dynamic_prayer`: recomputes daily astronomical/AlAdhan time for `prayer` (`fajr|sunrise|dhuhr|asr|maghrib|isha`) + `offset_minutes`.
 * - `dynamic_solar`: recomputes daily `sunrise` or `sunset` + `offset_minutes`.
 * - `dynamic_http_json`: polls an approved HTTPS JSON endpoint (`api_url`, `json_key`, `operator`, `target_value`) via deferrable background check and triggers when matched.
 * - `temp_restore`: one-shot state restoration trigger (e.g. restore ringer mode after N minutes if untouched).
 */
data class AutomationRuleDraft(
    val name: String,
    val triggerKind: String, // once | daily | dynamic_prayer | dynamic_solar | dynamic_http_json | battery_low | temp_restore
    val hour24: Int = -1,
    val minute: Int = 0,
    val delaySeconds: Int = 0,
    val prayerName: String = "",
    val offsetMinutes: Int = 0,
    val recurrence: String = "daily", // once | daily | weekdays
    val apiUrl: String = "",
    val jsonField: String = "",
    val targetValue: String = "",
    val actionToolId: String = "reminder.notify",
    val actionArgs: Map<String, String> = emptyMap()
)

sealed interface ModelProposal {
    data class Conversation(val text: String) : ModelProposal
    data class Clarification(val question: String, val options: List<String> = emptyList()) : ModelProposal
    data class ToolCall(val toolId: String, val args: Map<String, Any?>) : ModelProposal
    data class Plan(val steps: List<ToolCall>, val explanation: String) : ModelProposal
    data class AutomationProposal(val rule: AutomationRuleDraft, val summary: String = "") : ModelProposal
    data class MemoryProposal(
        val kind: MemoryKind,
        val content: String,
        val triggerPhrase: String = "",
        val targetCommand: String = "",
        val sensitivity: MemorySensitivity = MemorySensitivity.STANDARD
    ) : ModelProposal
    data class Unsupported(val reason: String) : ModelProposal
}

data class ValidatedToolCall(
    val descriptor: ToolDescriptor,
    val args: Map<String, Any?>,
    val canonicalHash: String
)

/**
 * Opaque runtime-issued execution capability token. Never constructible or deserializable from LLM text.
 */
class AuthorizedExecution internal constructor(
    val invocationId: String,
    val toolId: String,
    val canonicalArgsHash: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long
) {
    fun isValidFor(call: ValidatedToolCall, nowMs: Long): Boolean =
        toolId == call.descriptor.id &&
            canonicalArgsHash == call.canonicalHash &&
            nowMs <= expiresAtMs
}

data class PendingApproval(
    val approvalId: String = UUID.randomUUID().toString(),
    val summary: String,
    val risk: RiskTier,
    val expiresAtMs: Long,
    val validatedCall: ValidatedToolCall? = null,
    val automationDraft: AutomationRuleDraft? = null
)

data class RuntimeToolResult(
    val toolId: String,
    val status: ExecutionStatus,
    val verified: Boolean,
    val userMessage: String,
    val badge: String,
    val observedState: Map<String, String> = emptyMap(),
    val launchesExternalUi: Boolean = false
)

/**
 * Canonical registered V1 tool catalog (Spec §4.3 & §5.1).
 * Risk tier and allowed arguments are defined strictly here — never trusted from model output.
 */
object ToolRegistry {
    const val MAX_PLAN_STEPS = 5
    const val MAX_PROPOSAL_BYTES = 6_144

    private val descriptors: Map<String, ToolDescriptor> = listOf(
        // Context & Read-only (R0 / R1)
        ToolDescriptor("time.get", 1, "Read current local time", RiskTier.R0, automationEligible = true),
        ToolDescriptor("date.get", 1, "Read current local date", RiskTier.R0, automationEligible = true),
        ToolDescriptor("device.status.get", 1, "Read battery and RAM telemetry", RiskTier.R1, automationEligible = true),
        ToolDescriptor(
            "prayer.compute", 1, "Compute daily prayer & solar schedule", RiskTier.R0,
            allowedFields = setOf("prayer", "date"),
            automationEligible = true
        ),

        // Flashlight & Media & Volume & Ringer & DND
        ToolDescriptor(
            "device.flashlight.set", 1, "Set camera torch on or off", RiskTier.R1,
            requiredFields = setOf("on"),
            allowedFields = setOf("on"),
            automationEligible = true
        ),
        ToolDescriptor(
            "audio.volume.set", 1, "Adjust or set audio stream volume", RiskTier.R1,
            requiredFields = setOf("action"),
            allowedFields = setOf("action", "stream", "percent"),
            automationEligible = true
        ),
        ToolDescriptor(
            "audio.ringer.set", 1, "Set ringer mode (ring, vibrate, silent) with optional duration_minutes", RiskTier.R2,
            requiredFields = setOf("mode"),
            allowedFields = setOf("mode", "duration_minutes"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION),
            automationEligible = true
        ),
        ToolDescriptor(
            "audio.dnd.set", 1, "Enable or disable AYRA-owned Do Not Disturb rule", RiskTier.R2,
            requiredFields = setOf("enabled"),
            allowedFields = setOf("enabled", "duration_minutes"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION),
            automationEligible = true
        ),
        ToolDescriptor(
            "media.playback.control", 1, "Control active media session", RiskTier.R1,
            requiredFields = setOf("action"),
            allowedFields = setOf("action"),
            automationEligible = true
        ),

        // Connectivity & Display Settings
        ToolDescriptor(
            "connectivity.wifi.set", 1, "Check Wi-Fi state and open Wi-Fi control if change needed", RiskTier.R2,
            requiredFields = setOf("enabled"),
            allowedFields = setOf("enabled"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION, ExecutionDisposition.UI_ASSISTED)
        ),
        ToolDescriptor(
            "connectivity.bluetooth.set", 1, "Check Bluetooth state and request enable/settings", RiskTier.R2,
            requiredFields = setOf("enabled"),
            allowedFields = setOf("enabled"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION)
        ),
        ToolDescriptor(
            "connectivity.mobile_data.open", 1, "Query cellular data state and open SIM data panel", RiskTier.R2,
            executionModes = setOf(ExecutionDisposition.USER_ACTION)
        ),
        ToolDescriptor(
            "connectivity.hotspot.open", 1, "Open tethering hotspot settings", RiskTier.R2,
            allowedFields = setOf("mode"),
            executionModes = setOf(ExecutionDisposition.USER_ACTION)
        ),
        ToolDescriptor(
            "connectivity.airplane.set", 1, "Open Airplane Mode settings after owner confirmation", RiskTier.R2,
            requiredFields = setOf("enabled"),
            allowedFields = setOf("enabled"),
            executionModes = setOf(ExecutionDisposition.USER_ACTION),
            requiresConfirmationWhenUnlocked = true
        ),
        ToolDescriptor(
            "display.brightness.set", 1, "Set screen brightness percentage (0-100)", RiskTier.R2,
            requiredFields = setOf("percent"),
            allowedFields = setOf("percent"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION),
            automationEligible = true
        ),
        ToolDescriptor(
            "display.rotation.set", 1, "Set auto-rotate screen on or off", RiskTier.R2,
            requiredFields = setOf("auto_rotate"),
            allowedFields = setOf("auto_rotate"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION)
        ),
        ToolDescriptor(
            "display.timeout.set", 1, "Set screen sleep timeout in seconds", RiskTier.R2,
            requiredFields = setOf("seconds"),
            allowedFields = setOf("seconds"),
            executionModes = setOf(ExecutionDisposition.DIRECT, ExecutionDisposition.USER_ACTION)
        ),
        ToolDescriptor(
            "settings.open", 1, "Open Android Settings panel", RiskTier.R1,
            requiredFields = setOf("panel"),
            allowedFields = setOf("panel"),
            executionModes = setOf(ExecutionDisposition.USER_ACTION)
        ),

        // Apps, Camera & Web
        ToolDescriptor(
            "app.open", 1, "Launch installed application by name", RiskTier.R1,
            requiredFields = setOf("name"),
            allowedFields = setOf("name")
        ),
        ToolDescriptor(
            "app.close", 1, "Return home and stop background app", RiskTier.R1,
            requiredFields = setOf("name"),
            allowedFields = setOf("name")
        ),
        ToolDescriptor(
            "app.open_link", 1, "Open safe HTTPS URL / search / maps", RiskTier.R1,
            requiredFields = setOf("url"),
            allowedFields = setOf("url")
        ),
        ToolDescriptor(
            "camera.open", 1, "Open device camera", RiskTier.R1,
            allowedFields = setOf("selfie")
        ),

        // Reminders, Alarms, Timers & Persistent Automations
        ToolDescriptor(
            "reminder.create", 1, "Create persistent local reminder with exact notification & voice alert", RiskTier.R1,
            requiredFields = setOf("title"),
            allowedFields = setOf("title", "hour", "minute", "delay_seconds"),
            automationEligible = true
        ),
        ToolDescriptor("reminder.list", 1, "List active reminders and automations", RiskTier.R1),
        ToolDescriptor(
            "reminder.delete", 1, "Cancel reminder or automation rule", RiskTier.R2,
            requiredFields = setOf("query"),
            allowedFields = setOf("query")
        ),
        ToolDescriptor(
            "alarm.create", 1, "Schedule alarm clock", RiskTier.R1,
            requiredFields = setOf("hour"),
            allowedFields = setOf("hour", "minute", "label"),
            automationEligible = true
        ),
        ToolDescriptor(
            "timer.start", 1, "Start countdown timer", RiskTier.R1,
            requiredFields = setOf("seconds"),
            allowedFields = setOf("seconds", "label"),
            automationEligible = true
        ),

        // Memory & Learning
        ToolDescriptor(
            "memory.remember", 1, "Save personal fact, preference, or correction", RiskTier.R2,
            requiredFields = setOf("note"),
            allowedFields = setOf("note", "kind", "sensitive")
        ),
        ToolDescriptor("memory.list", 1, "Read saved memory facts and preferences", RiskTier.R2),
        ToolDescriptor(
            "memory.forget", 1, "Delete matching or all memory facts", RiskTier.R3,
            allowedFields = setOf("query"),
            requiresConfirmationWhenUnlocked = true
        ),

        // Outgoing Communication Drafts (R3 — always user-visible & confirmed)
        ToolDescriptor(
            "call.prepare", 1, "Open phone dialer with number/contact ready", RiskTier.R3,
            requiredFields = setOf("target"),
            allowedFields = setOf("target"),
            executionModes = setOf(ExecutionDisposition.USER_ACTION),
            requiresConfirmationWhenUnlocked = false // Dialer itself requires user tap to place call
        ),
        ToolDescriptor(
            "whatsapp.prepare", 1, "Prepare WhatsApp draft message", RiskTier.R3,
            requiredFields = setOf("target", "message"),
            allowedFields = setOf("target", "message"),
            executionModes = setOf(ExecutionDisposition.USER_ACTION),
            requiresConfirmationWhenUnlocked = true
        ),
        ToolDescriptor(
            "sms.prepare", 1, "Prepare SMS draft message", RiskTier.R3,
            requiredFields = setOf("target", "message"),
            allowedFields = setOf("target", "message"),
            executionModes = setOf(ExecutionDisposition.USER_ACTION),
            requiresConfirmationWhenUnlocked = true
        ),

        // Optional User-Enabled Foreground UI Control
        ToolDescriptor("screen.inspect", 1, "Summarize visible non-password screen content", RiskTier.R2),
        ToolDescriptor("screen.screenshot", 1, "Capture system screenshot", RiskTier.R1),
        ToolDescriptor(
            "ui.tap", 1, "Tap non-password visible label on active screen", RiskTier.R2,
            requiredFields = setOf("text"),
            allowedFields = setOf("text"),
            executionModes = setOf(ExecutionDisposition.UI_ASSISTED)
        ),
        ToolDescriptor(
            "ui.scroll", 1, "Scroll active screen", RiskTier.R1,
            requiredFields = setOf("direction"),
            allowedFields = setOf("direction"),
            executionModes = setOf(ExecutionDisposition.UI_ASSISTED)
        ),
        ToolDescriptor(
            "ui.type", 1, "Type text into focused non-password input", RiskTier.R2,
            requiredFields = setOf("text"),
            allowedFields = setOf("text"),
            executionModes = setOf(ExecutionDisposition.UI_ASSISTED)
        ),
        ToolDescriptor(
            "ui.nav", 1, "Perform global navigation (back, home, recents, notifications)", RiskTier.R1,
            requiredFields = setOf("action"),
            allowedFields = setOf("action"),
            executionModes = setOf(ExecutionDisposition.UI_ASSISTED)
        ),
        ToolDescriptor("clipboard.read", 1, "Read clipboard text", RiskTier.R2),
        ToolDescriptor(
            "clipboard.copy", 1, "Copy text to clipboard", RiskTier.R1,
            requiredFields = setOf("text"),
            allowedFields = setOf("text")
        )
    ).associateBy { it.id }

    fun find(toolId: String): ToolDescriptor? = descriptors[toolId.trim().lowercase()]

    fun all(): Collection<ToolDescriptor> = descriptors.values
}
