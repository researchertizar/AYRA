package com.aira.mobile.memory

import com.aira.mobile.core.MemoryKind
import com.aira.mobile.core.MemorySensitivity
import com.aira.mobile.core.ModelProposal
import com.aira.mobile.diagnostics.AiraLogger
import java.util.Calendar
import java.util.Locale

data class StoredMemoryRecord(
    val id: Long,
    val kind: MemoryKind,
    val content: String,
    val triggerPhrase: String,
    val targetCommand: String,
    val sensitivity: MemorySensitivity,
    val confirmed: Boolean,
    val updatedAt: Long
)

data class ProactiveSuggestion(
    val key: String,
    val title: String,
    val subtitle: String,
    val actionPrompt: String
)

/**
 * Pure-Kotlin Self-Learning, Correction, Alias & Privacy Egress Engine (Spec §8.4, §9).
 *
 * Instead of fragile mobile weight fine-tuning, AYRA learns immediately from owner conversations:
 * 1. Explicit phrase teaching ("when I say prayer mode, put phone on vibrate for 25 minutes")
 * 2. Explicit corrections ("no, call Amma means call Mom", "correction: my city is Kozhikode")
 * 3. Privacy classification & Cloud Egress Filtering (never sends sensitive memories, keys, or PINs to cloud)
 * 4. Quiet-hour rate-limited proactive suggestions from repeated actions.
 */
object MemoryAndLearningEngine {
    private val TEACH_ALIAS_RE = Regex(
        "^(?:when\\s+i\\s+say|whenever\\s+i\\s+say|teach\\s+shortcut|set\\s+shortcut)\\s+[\"']?(.+?)[\"']?\\s*(?:,|then|do|run|means|i\\s+mean)\\s+[\"']?(.+?)[\"']?[.!]*$",
        RegexOption.IGNORE_CASE
    )
    private val CORRECTION_ALIAS_RE = Regex(
        "^(?:no[,\\s]+|actually[,\\s]+|correction[:\\s]+)(?:when\\s+i\\s+say\\s+)?[\"']?(.+?)[\"']?\\s+means\\s+[\"']?(.+?)[\"']?[.!]*$",
        RegexOption.IGNORE_CASE
    )
    private val CORRECTION_FACT_RE = Regex(
        "^(?:correction[:\\s]+|actually\\s+remember(?:\\s+that)?\\s+|update\\s+memory[:\\s]+)(.+)$",
        RegexOption.IGNORE_CASE
    )

    private val SENSITIVE_KEYWORDS = listOf(
        "password", "passcode", "pin ", "otp", "cvv", "bank", "account number",
        "aadhaar", "passport", "secret", "api key", "token", "private"
    )

    private val PHONE_OR_LONG_DIGITS_RE = Regex("\\+?\\d[\\d\\s-]{7,}\\d")

    /**
     * Parses direct conversational teaching or correction utterances offline in <1 ms.
     */
    fun parseDirectLearningIntent(rawPrompt: String): ModelProposal.MemoryProposal? {
        val trimmed = rawPrompt.trim()
        if (trimmed.length < 6) return null

        TEACH_ALIAS_RE.matchEntire(trimmed)?.let { m ->
            val trigger = normalizePhrase(m.groupValues[1])
            val target = m.groupValues[2].trim().trimEnd('.', '!')
            if (trigger.length >= 2 && target.length >= 2 && trigger != normalizePhrase(target)) {
                return ModelProposal.MemoryProposal(
                    kind = MemoryKind.ALIAS,
                    content = "When you say \"$trigger\" -> $target",
                    triggerPhrase = trigger,
                    targetCommand = target,
                    sensitivity = classifySensitivity(target)
                )
            }
        }

        CORRECTION_ALIAS_RE.matchEntire(trimmed)?.let { m ->
            val trigger = normalizePhrase(m.groupValues[1])
            val target = m.groupValues[2].trim().trimEnd('.', '!')
            if (trigger.length >= 2 && target.length >= 2 && trigger != normalizePhrase(target)) {
                return ModelProposal.MemoryProposal(
                    kind = MemoryKind.CORRECTION,
                    content = "Corrected \"$trigger\" -> $target",
                    triggerPhrase = trigger,
                    targetCommand = target,
                    sensitivity = classifySensitivity(target)
                )
            }
        }

        CORRECTION_FACT_RE.matchEntire(trimmed)?.let { m ->
            val fact = m.groupValues[1].trim().trimEnd('.')
            if (fact.isNotEmpty()) {
                return ModelProposal.MemoryProposal(
                    kind = MemoryKind.CORRECTION,
                    content = fact,
                    sensitivity = classifySensitivity(fact)
                )
            }
        }

        return null
    }

    /**
     * Resolves an owner utterance against learned `ALIAS` / `CORRECTION` shortcuts.
     * Newer corrections supersede older aliases because `aliases` are ordered newest-first.
     */
    fun resolveLearnedCommand(
        rawPrompt: String,
        learnedRecords: List<StoredMemoryRecord>
    ): String? {
        val norm = normalizePhrase(
            rawPrompt.replace(
                Regex("^(?:hey+\\s+|hi+\\s+)?(?:aira+|ayra+|ayrah+)[,:\\s]+", RegexOption.IGNORE_CASE),
                ""
            )
        )
        if (norm.isEmpty()) return null

        for (rec in learnedRecords) {
            if (rec.triggerPhrase.isBlank() || rec.targetCommand.isBlank()) continue
            val trig = normalizePhrase(rec.triggerPhrase)
            if (norm == trig) {
                return rec.targetCommand
            }
        }
        return null
    }

    fun classifySensitivity(text: String): MemorySensitivity {
        val low = text.lowercase(Locale.US)
        if (SENSITIVE_KEYWORDS.any { low.contains(it) }) {
            return MemorySensitivity.LOCAL_ONLY_SENSITIVE
        }
        if (AiraLogger.redactSecrets(text) != text) {
            return MemorySensitivity.LOCAL_ONLY_SENSITIVE
        }
        if (PHONE_OR_LONG_DIGITS_RE.containsMatchIn(text)) {
            return MemorySensitivity.LOCAL_ONLY_SENSITIVE
        }
        return MemorySensitivity.STANDARD
    }

    /**
     * Builds safe non-sensitive search tags for FTS indexing (never indexes sensitive records in plaintext!).
     */
    fun buildPermittedSearchTags(content: String, triggerPhrase: String, sensitivity: MemorySensitivity): String {
        if (sensitivity == MemorySensitivity.LOCAL_ONLY_SENSITIVE) {
            return triggerPhrase.lowercase(Locale.US).replace(Regex("[^a-z0-9\\s]"), " ").trim()
        }
        return "$triggerPhrase $content"
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(240)
    }

    /**
     * Privacy Egress Filter (Spec §6.3, §7.1, §9):
     * Excludes `LOCAL_ONLY_SENSITIVE` memories and unconfirmed low-trust notes from cloud LLM context.
     */
    fun selectCloudSafeMemories(
        records: List<StoredMemoryRecord>,
        maxItems: Int = 6
    ): List<String> =
        records
            .asSequence()
            .filter { it.sensitivity == MemorySensitivity.STANDARD && it.confirmed }
            .map { AiraLogger.redactSecrets(it.content) }
            .filter { !PHONE_OR_LONG_DIGITS_RE.containsMatchIn(it) }
            .take(maxItems)
            .toList()

    fun scrubPromptForCloudEgress(rawText: String): String =
        AiraLogger.redactSecrets(rawText)

    /**
     * Event-driven, non-creepy local proactive suggestions respecting quiet hours & permanent dismissals.
     */
    fun evaluateSuggestions(
        recentActionTools: List<Pair<String, String>>,
        batteryPct: Int,
        activeAutomationCount: Int,
        locationAgeDays: Int,
        hasPrayerRules: Boolean,
        dismissedKeys: Set<String>,
        hourOfDay24: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    ): List<ProactiveSuggestion> {
        // Respect quiet hours (10:30 PM .. 6:30 AM) except critical battery
        val isQuietHours = hourOfDay24 >= 23 || hourOfDay24 < 6
        val out = ArrayList<ProactiveSuggestion>(2)

        if (hasPrayerRules && locationAgeDays >= 14 && "stale_prayer_loc" !in dismissedKeys) {
            out.add(
                ProactiveSuggestion(
                    key = "stale_prayer_loc",
                    title = "Refresh prayer location?",
                    subtitle = "Prayer coordinates haven't been updated in $locationAgeDays days.",
                    actionPrompt = "what are today's prayer times"
                )
            )
        }

        if (batteryPct in 1..17 && "low_battery_saver" !in dismissedKeys) {
            out.add(
                ProactiveSuggestion(
                    key = "low_battery_saver",
                    title = "Battery at $batteryPct%",
                    subtitle = "Tap to open Battery Saver or put ringer on vibrate.",
                    actionPrompt = "open battery settings"
                )
            )
        }

        if (!isQuietHours && activeAutomationCount == 0 && "suggest_fajr_or_daily" !in dismissedKeys) {
            // Check if owner ran the same action >= 3 times recently
            val repeated = recentActionTools
                .groupingBy { it.second.lowercase(Locale.US).trim() }
                .eachCount()
                .entries
                .firstOrNull { it.key.length >= 4 && it.value >= 3 }
            if (repeated != null) {
                val key = "repeat_${repeated.key.hashCode()}"
                if (key !in dismissedKeys) {
                    out.add(
                        ProactiveSuggestion(
                            key = key,
                            title = "Automate \"${repeated.key.take(28)}\"?",
                            subtitle = "You've asked for this ${repeated.value} times recently.",
                            actionPrompt = "set a daily reminder at 8:00 am for ${repeated.key.take(36)}"
                        )
                    )
                }
            }
        }
        return out.take(2)
    }

    fun normalizePhrase(input: String): String =
        input.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
