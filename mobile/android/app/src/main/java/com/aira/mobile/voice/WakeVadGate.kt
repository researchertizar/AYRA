package com.aira.mobile.voice

import java.util.Locale

enum class VadFrameDecision {
    SKIP_SILENCE,
    FEED_SPEECH,
    RESET_AFTER_SILENCE
}

/**
 * Pure-Kotlin Speech-Energy Voice Activity Detection (VAD) gate sitting directly in front of
 * Vosk's grammar-constrained wake spotter.
 *
 * Root cause prevented: feeding continuous digital silence (`rawRms = 2..12`) into a small
 * Kaldi/Vosk grammar causes online CMVN drift onto short vowel paths ("ira", "hey era"),
 * triggering phantom wakes on empty air. This gate:
 * 1. Skips feeding dead air (`rawRms < speechFloorRawRms`) into Vosk.
 * 2. Feeds active speech plus `hangoverFrames` (600 ms) of trailing tail.
 * 3. Calls `RESET_AFTER_SILENCE` when hangover expires so Vosk CMVN never accumulates drift.
 * 4. Verifies `speechFrames >= 2` and peak raw/post-AGC RMS before accepting any wake match.
 */
class WakeVadGate(
    private val hangoverFrames: Int = 6
) {
    var isInSpeech: Boolean = false
        private set

    var hangoverLeft: Int = 0
        private set

    var peakRawRms: Float = 0f
        private set

    var peakAgcRms: Float = 0f
        private set

    var speechFrames: Int = 0
        private set

    fun speechFloorRawRms(sensitivity: String): Float = when (sensitivity.lowercase(Locale.US)) {
        "sensitive" -> 90f
        "strict" -> 185f
        else -> 130f
    }

    fun minTriggerRawRms(sensitivity: String): Float = when (sensitivity.lowercase(Locale.US)) {
        "sensitive" -> 125f
        "strict" -> 245f
        else -> 170f
    }

    fun minTriggerAgcRms(sensitivity: String): Float = when (sensitivity.lowercase(Locale.US)) {
        "sensitive" -> 360f
        "strict" -> 640f
        else -> 460f
    }

    fun onFrame(rawRms: Float, postAgcRms: Float, sensitivity: String = "balanced"): VadFrameDecision {
        val floor = speechFloorRawRms(sensitivity)
        return if (rawRms >= floor) {
            isInSpeech = true
            hangoverLeft = hangoverFrames
            speechFrames++
            if (rawRms > peakRawRms) peakRawRms = rawRms
            if (postAgcRms > peakAgcRms) peakAgcRms = postAgcRms
            VadFrameDecision.FEED_SPEECH
        } else if (isInSpeech) {
            hangoverLeft--
            if (hangoverLeft > 0) {
                if (rawRms > peakRawRms) peakRawRms = rawRms
                if (postAgcRms > peakAgcRms) peakAgcRms = postAgcRms
                VadFrameDecision.FEED_SPEECH
            } else {
                reset()
                VadFrameDecision.RESET_AFTER_SILENCE
            }
        } else {
            VadFrameDecision.SKIP_SILENCE
        }
    }

    fun acceptsMatch(match: WakeMatchResult, sensitivity: String = "balanced"): Boolean {
        if (speechFrames < 2) return false
        if (peakRawRms < minTriggerRawRms(sensitivity)) return false
        if (peakAgcRms < minTriggerAgcRms(sensitivity)) return false

        // Extra guard against bare 1-word short vowel homophones ("ira", "eyra", "era")
        if (WakePhraseMatcher.isWeakSingleToken(match.matchedPhrase) && match.trailingCommand.isEmpty()) {
            if (peakRawRms < 250f || peakAgcRms < 740f) return false
        }
        return true
    }

    fun reset() {
        isInSpeech = false
        hangoverLeft = 0
        peakRawRms = 0f
        peakAgcRms = 0f
        speechFrames = 0
    }
}
