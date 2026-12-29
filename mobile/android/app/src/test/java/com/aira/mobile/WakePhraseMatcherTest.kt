package com.aira.mobile

import com.aira.mobile.voice.AudioArbitrator
import com.aira.mobile.voice.WakePhraseMatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakePhraseMatcherTest {
    @Test
    fun matchesAiraAyraElongationsAndPhoneticVariants() {
        val m1 = WakePhraseMatcher.extractWakeMatch("""{"partial":"hey aira"}""", "balanced")
        assertNotNull(m1)
        assertEquals("hey aira", m1?.matchedPhrase)
        assertTrue(m1?.isPartial == true)

        val m2 = WakePhraseMatcher.extractWakeMatch("""{"text":"heyy ayraaa"}""", "strict")
        assertNotNull(m2)
        assertEquals("hey ayra", m2?.matchedPhrase)
        assertFalse(m2?.isPartial ?: true)

        val m3 = WakePhraseMatcher.extractWakeMatch("""{"partial":"aira aira"}""", "balanced")
        assertNotNull(m3)
        assertEquals("", m3?.trailingCommand)

        val m4 = WakePhraseMatcher.extractWakeMatch("""{"text":"eyra"}""", "balanced")
        assertNotNull(m4)

        val m5 = WakePhraseMatcher.extractWakeMatch("""{"text":"eyra"}""", "strict")
        assertNull(m5)

        val m6 = WakePhraseMatcher.extractWakeMatch("""{"text":"hey aira turn off flashlight"}""", "balanced")
        assertNotNull(m6)
        assertEquals("turn off flashlight", m6?.trailingCommand)

        val m7 = WakePhraseMatcher.extractWakeMatch("""{"partial":"ayrah flashlight"}""", "balanced")
        assertNotNull(m7)
        assertEquals("ayrah", m7?.matchedPhrase)
        assertEquals("flashlight", m7?.trailingCommand)

        assertTrue(WakePhraseMatcher.isWeakSingleToken("era"))
        assertFalse(WakePhraseMatcher.isWeakSingleToken("hey era"))

        val grammar = WakePhraseMatcher.buildWakeGrammarJson(listOf("Spotify", "WhatsApp", "Some Very Long App Name Here"))
        assertTrue(grammar.contains("\"flashlight\""))
        assertTrue(grammar.contains("\"close\""))
        assertTrue(grammar.contains("\"spotify\""))
        assertTrue(grammar.contains("\"[unk]\""))

        assertNull(WakePhraseMatcher.extractWakeMatch("""{"partial":"[unk]"}""", "balanced"))
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"text":"hello world"}""", "sensitive"))
    }

    @Test
    fun audioArbitratorWaitsForWakeReleaseBeforeForegroundAcquires() = runBlocking {
        val arb = AudioArbitrator()
        var pauseCalled = false
        var resumeCalled = false

        arb.registerWakeCallbacks(
            onPause = { pauseCalled = true },
            onResume = { resumeCalled = true }
        )
        arb.notifyWakeAudioAcquired()

        val waiter = async {
            arb.acquireForForegroundCommand(timeoutMs = 800L)
        }
        delay(60L)
        assertTrue(pauseCalled)
        assertFalse(waiter.isCompleted)

        arb.notifyWakeAudioReleased()
        val acquired = waiter.await()
        assertTrue(acquired)
        assertFalse(arb.wakeHoldingMic)

        arb.releaseForegroundCommand(shouldResumeWake = true)
        assertTrue(resumeCalled)
        assertFalse(arb.wakePausedForForeground)
    }
}
