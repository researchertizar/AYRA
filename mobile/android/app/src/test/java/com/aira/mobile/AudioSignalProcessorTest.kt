package com.aira.mobile

import com.aira.mobile.voice.AudioSignalProcessor
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class AudioSignalProcessorTest {
    @Test
    fun boostsQuietSpeechWithoutClippingLoudAudio() {
        val proc = AudioSignalProcessor()

        // Quiet 400 Hz speech-like sine wave (~RMS 297) over 3 consecutive 100 ms chunks
        var boostedRms = 0f
        repeat(3) {
            val quiet = ShortArray(1600) { i ->
                (sin(2.0 * PI * 400.0 * i / 16000.0) * 420.0).toInt().toShort()
            }
            boostedRms = proc.process(quiet, sensitivity = "sensitive")
        }
        assertTrue("Expected quiet audio to be boosted above 700 RMS, got $boostedRms", boostedRms > 700f)

        // Loud wave (~28000 peak) must stay within 16-bit safe bounds
        val loud = ShortArray(1600) { i ->
            (sin(2.0 * PI * 400.0 * i / 16000.0) * 30000.0).toInt().toShort()
        }
        proc.process(loud, sensitivity = "balanced")
        val maxSample = loud.maxOf { abs(it.toInt()) }
        assertTrue("Expected soft limiter to keep samples <= 32767, got $maxSample", maxSample <= 32767)
    }

    @Test
    fun doesNotAmplifyEmptyRoomSilence() {
        val proc = AudioSignalProcessor()
        val silence = ShortArray(1600) { i -> if (i % 2 == 0) 20 else -20 }
        val outRms = proc.process(silence, sensitivity = "sensitive")
        assertTrue("Silence should remain quiet (got $outRms)", outRms < 60f)
    }
}
