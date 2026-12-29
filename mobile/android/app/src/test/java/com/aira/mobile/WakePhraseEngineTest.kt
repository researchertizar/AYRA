package com.aira.mobile

import com.aira.mobile.voice.UtteranceVadSegmenter
import com.aira.mobile.voice.WakePhraseEngine
import com.aira.mobile.voice.WakeTemplateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class WakePhraseEngineTest {
    private fun synthTwoSyllable(amplitude: Double, freq1: Double = 520.0, freq2: Double = 820.0): ShortArray {
        val sr = WakePhraseEngine.SAMPLE_RATE
        val total = (sr * 0.85).toInt()
        return ShortArray(total) { i ->
            val t = i.toDouble() / sr
            val env = when {
                t in 0.08..0.34 -> 1.0
                t in 0.44..0.72 -> 0.9
                else -> 0.02
            }
            val wave = sin(2.0 * PI * (if (t < 0.4) freq1 else freq2) * t)
            (wave * env * amplitude * 16000.0).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun synthSingleTone(freq: Double = 1400.0): ShortArray {
        val sr = WakePhraseEngine.SAMPLE_RATE
        val total = (sr * 0.85).toInt()
        return ShortArray(total) { i ->
            val t = i.toDouble() / sr
            (sin(2.0 * PI * freq * t) * 14000.0).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    @Test
    fun cmvnMakesMfccVolumeInvariantAndDtwSeparatesPhrases() {
        val loud = WakePhraseEngine.extractMfcc(synthTwoSyllable(amplitude = 1.0))
        val quiet = WakePhraseEngine.extractMfcc(synthTwoSyllable(amplitude = 0.25))
        val other = WakePhraseEngine.extractMfcc(synthSingleTone(freq = 1450.0))

        assertTrue(loud.isNotEmpty())
        val sameDist = WakePhraseEngine.dtwDistance(loud, quiet)
        val diffDist = WakePhraseEngine.dtwDistance(loud, other)
        assertTrue("Expected volume-invariant match ($sameDist < $diffDist)", sameDist < diffDist)
        assertTrue(WakePhraseEngine.matchesTemplates(quiet, listOf(loud), sensitivity = "balanced"))
    }

    @Test
    fun defaultCadenceDetectsTwoSyllablesAndRejectsContinuousTone() {
        assertTrue(WakePhraseEngine.matchesDefaultCadence(synthTwoSyllable(1.0)))
        assertFalse(WakePhraseEngine.matchesDefaultCadence(synthSingleTone()))
    }

    @Test
    fun templateStoreRoundTripsBinaryFile() {
        val tmp = File.createTempFile("aira_wake_tpl", ".bin")
        try {
            val tpl = WakePhraseEngine.extractMfcc(synthTwoSyllable(0.9))
            WakeTemplateStore.saveTemplates(tmp, listOf(tpl))
            val loaded = WakeTemplateStore.loadTemplates(tmp)
            assertEquals(1, loaded.size)
            assertEquals(tpl.size, loaded[0].size)
            assertEquals(tpl[0][0].toDouble(), loaded[0][0][0].toDouble(), 0.0001)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun vadSegmenterEmitsBoundedSpeechUtterance() {
        val seg = UtteranceVadSegmenter()
        val silence = ShortArray(1600) { 0 }
        val speechChunk = ShortArray(1600) { i -> (sin(2.0 * PI * 440.0 * i / 16000.0) * 5000.0).toInt().toShort() }

        assertNull(seg.feed(silence, 0L))
        var emitted: ShortArray? = null
        repeat(6) { idx ->
            emitted = seg.feed(speechChunk, (idx + 1) * 100L) ?: emitted
        }
        repeat(4) { idx ->
            emitted = seg.feed(silence, 700L + idx * 100L) ?: emitted
        }
        assertNotNull(emitted)
        assertTrue(emitted!!.size >= 1600 * 5)
    }
}
