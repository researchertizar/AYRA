package com.aira.mobile.brain

import java.util.Locale

data class ConversationContextSnapshot(
    val lastSubjectType: String = SUBJECT_NONE, // NONE | FLASHLIGHT | APP | SETTINGS | MEDIA | VOLUME | SCREEN
    val lastAppName: String = "",
    val lastSettingsPanel: String = "",
    val isTorchOn: Boolean = false,
    val creatorName: String = "Ahayas"
) {
    companion object {
        const val SUBJECT_NONE = "NONE"
        const val SUBJECT_FLASHLIGHT = "FLASHLIGHT"
        const val SUBJECT_APP = "APP"
        const val SUBJECT_SETTINGS = "SETTINGS"
        const val SUBJECT_MEDIA = "MEDIA"
        const val SUBJECT_VOLUME = "VOLUME"
        const val SUBJECT_SCREEN = "SCREEN"
    }
}

/**
 * Pure-Kotlin conversational continuity state tracker.
 * Lets natural follow-ups like "turn it off", "close it", "flashlight", or "who am I?"
 * resolve instantaneously with full awareness of the previous turn.
 */
class ConversationContextTracker {
    @Volatile
    private var snapshot = ConversationContextSnapshot()

    fun snapshot(creatorName: String = snapshot.creatorName, hardwareTorchOn: Boolean? = null): ConversationContextSnapshot =
        snapshot.copy(
            creatorName = creatorName.ifBlank { "Ahayas" },
            isTorchOn = hardwareTorchOn ?: snapshot.isTorchOn
        )

    fun recordExecuted(intent: LocalIntent) {
        snapshot = when (intent) {
            is LocalIntent.Flashlight -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_FLASHLIGHT,
                isTorchOn = intent.on
            )
            is LocalIntent.OpenApp -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_APP,
                lastAppName = intent.query
            )
            is LocalIntent.CloseApp -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_APP,
                lastAppName = if (intent.query.equals("current", true)) "" else intent.query
            )
            is LocalIntent.OpenSettings -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_SETTINGS,
                lastSettingsPanel = intent.panel
            )
            is LocalIntent.Media -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_MEDIA
            )
            is LocalIntent.Volume -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_VOLUME
            )
            is LocalIntent.InspectScreen -> snapshot.copy(
                lastSubjectType = ConversationContextSnapshot.SUBJECT_SCREEN
            )
            is LocalIntent.MultiIntent -> {
                intent.steps.forEach { recordExecuted(it) }
                snapshot
            }
            else -> snapshot
        }
    }

    fun reset() {
        snapshot = ConversationContextSnapshot(creatorName = snapshot.creatorName)
    }
}

/**
 * Pure-Kotlin N-best STT candidate ranker.
 * Picks the highest-priority actionable transcript when Android SpeechRecognizer returns
 * multiple hypotheses (e.g., #1 "close what's up", #2 "close whatsapp" -> picks "close whatsapp").
 */
object SttCandidateRanker {
    fun pickBestTranscript(
        candidates: List<String>,
        ctx: ConversationContextSnapshot = ConversationContextSnapshot()
    ): String {
        val clean = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return ""

        // Always prefer an exact known actionable alternative over a homophone-mangled top result
        val repairedFirst = repairCommonMistakes(clean.first())
        val firstHadHomophone = repairedFirst != clean.first().lowercase(Locale.US)
        if (!firstHadHomophone && clean.size == 1) return clean.first()

        // If another candidate directly matches a known app/action command without homophone repair, promote it
        if (firstHadHomophone) {
            for (alt in clean.drop(1)) {
                val altLow = alt.lowercase(Locale.US)
                if (repairCommonMistakes(alt) == altLow && LocalIntentRouter.route(alt, ctx) != null) {
                    return alt
                }
            }
            return repairedFirst
        }

        // First check if top candidate already routes deterministically
        val firstRouted = LocalIntentRouter.route(clean.first(), ctx)
        if (firstRouted != null && firstRouted !is LocalIntent.ConversationalFastReply) {
            return clean.first()
        }

        for (alt in clean.drop(1)) {
            val routed = LocalIntentRouter.route(alt, ctx)
            if (routed != null) {
                return alt
            }
            val repaired = repairCommonMistakes(alt)
            if (repaired != alt.lowercase(Locale.US) && LocalIntentRouter.route(repaired, ctx) != null) {
                return repaired
            }
        }
        return clean.first()
    }

    fun repairCommonMistakes(raw: String): String {
        val low = raw.lowercase(Locale.US)
        return low
            .replace(Regex("\\bwhat's\\s+up\\b"), "whatsapp")
            .replace(Regex("\\bwhats\\s+up\\b"), "whatsapp")
            .replace(Regex("\\bflight\\s+(on|off)\\b"), "flashlight $1")
            .replace(Regex("\\bflash\\s+light\\b"), "flashlight")
            .replace(Regex("\\bair\\s+ah?\\b"), "aira")
            .replace(Regex("\\beye\\s+rah?\\b"), "aira")
            .replace(Regex("\\bay\\s+rah?\\b"), "ayra")
            .replace(Regex("\\btele\\s+gram\\b"), "telegram")
            .replace(Regex("\\byou\\s+tube\\b"), "youtube")
            .trim()
    }
}
