package com.aira.mobile.voice

import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin front-end audio conditioning for quiet / low-volume / distant wake calls.
 * - DC-offset high-pass filter
 * - Adaptive Software Automatic Gain Control (AGC) boosting soft speech (down to RMS ~120)
 * - Soft-knee tanh limiter preventing clipping on loud close-range speech
 * Zero android.* imports so unit tests run directly on JVM.
 */
class AudioSignalProcessor(
    private val targetRms: Float = 2600f,
    private val minSpeechRms: Float = 110f,
    private val maxGain: Float = 4.5f
) {
    private var prevX = 0f
    private var prevY = 0f
    private var currentGain = 1.0f

    fun maxGainForSensitivity(sensitivity: String): Float = when (sensitivity.lowercase()) {
        "strict" -> 3.0f
        "sensitive" -> 6.0f
        else -> 4.5f
    }

    /**
     * Processes PCM 16-bit audio in-place (or returns boosted copy) and returns the
     * post-AGC RMS energy for VAD / wake confidence checks.
     */
    fun process(samples: ShortArray, count: Int = samples.size, sensitivity: String = "balanced"): Float {
        if (count <= 0) return 0f
        val effectiveMaxGain = maxGainForSensitivity(sensitivity).coerceAtLeast(maxGain.coerceAtMost(3.0f))

        // 1) Remove DC offset with gentle 1st-order high-pass (alpha = 0.992)
        val filtered = FloatArray(count)
        var sumSq = 0.0
        for (i in 0 until count) {
            val x = samples[i].toFloat()
            val y = x - prevX + 0.992f * prevY
            prevX = x
            prevY = y
            filtered[i] = y
            sumSq += y * y
        }
        val rawRms = sqrt(sumSq / count).toFloat()

        // 2) Adaptive AGC: boost quiet speech smoothly, relax gain on silence/loud audio
        val desiredGain = when {
            rawRms < minSpeechRms -> 1.0f // Don't amplify empty room hiss
            else -> (targetRms / rawRms).coerceIn(1.0f, effectiveMaxGain)
        }
        val coeff = if (desiredGain > currentGain) 0.18f else 0.35f
        currentGain += (desiredGain - currentGain) * coeff

        // 3) Apply gain + soft-knee limiter at ~29500 to prevent harsh distortion
        var outSumSq = 0.0
        val limit = 29_500.0
        for (i in 0 until count) {
            val boosted = filtered[i] * currentGain
            val limited = if (boosted > 22_000f || boosted < -22_000f) {
                (tanh(boosted / limit) * limit).toFloat()
            } else {
                boosted
            }
            val clamped = limited.toInt().coerceIn(-32767, 32767).toShort()
            samples[i] = clamped
            outSumSq += clamped.toDouble() * clamped.toDouble()
        }
        return sqrt(outSumSq / count).toFloat()
    }

    fun reset() {
        prevX = 0f
        prevY = 0f
        currentGain = 1.0f
    }
}
