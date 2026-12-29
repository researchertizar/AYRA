package com.aira.mobile

import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import com.aira.mobile.voice.VoiceBargeInFilter
import com.aira.mobile.voice.WakePhraseMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInAndAudioGuardTest {
    @Test
    fun blocksMediaSpeakerFalseWakesAndBareEra() {
        // Standalone "era" rejected even in a quiet room
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"partial":"era"}""", "balanced", mediaPlayingOnSpeaker = false))
        assertNotNull(WakePhraseMatcher.extractWakeMatch("""{"partial":"hey era"}""", "balanced", mediaPlayingOnSpeaker = false))
        assertNotNull(WakePhraseMatcher.extractWakeMatch("""{"partial":"era flashlight"}""", "balanced", mediaPlayingOnSpeaker = false))

        // When YouTube/Reels/music plays on loudspeaker: single words never wake AIRA
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"text":"aira"}""", "balanced", mediaPlayingOnSpeaker = true))
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"text":"ira"}""", "balanced", mediaPlayingOnSpeaker = true))
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"text":"eyra"}""", "balanced", mediaPlayingOnSpeaker = true))
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"text":"era"}""", "balanced", mediaPlayingOnSpeaker = true))
        assertNull(WakePhraseMatcher.extractWakeMatch("""{"text":"aira flashlight"}""", "balanced", mediaPlayingOnSpeaker = true))

        // Explicit "hey aira" / "hey ayra" OR single wake + 2-word command STILL wakes cleanly!
        val explicitWake = WakePhraseMatcher.extractWakeMatch("""{"partial":"hey aira"}""", "balanced", mediaPlayingOnSpeaker = true)
        assertNotNull(explicitWake)
        val fastCmd = WakePhraseMatcher.extractWakeMatch("""{"text":"aira close whatsapp"}""", "balanced", mediaPlayingOnSpeaker = true)
        assertNotNull(fastCmd)
        assertEquals("close whatsapp", fastCmd?.trailingCommand)
    }

    @Test
    fun bargeInFiltersSelfEchoAndCatchesUserInterrupts() {
        val airaSpeaking = "Opening WhatsApp and turning on the flashlight for you"

        // Words AIRA is literally saying right now must NOT self-interrupt
        assertNull(VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"whatsapp"}""", airaSpeaking))
        assertNull(VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"flashlight"}""", airaSpeaking))
        assertNull(VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"opening whatsapp"}""", airaSpeaking))

        // Real user barge-in phrases DO interrupt immediately
        assertNotNull(VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"wait"}""", airaSpeaking))
        assertNotNull(VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"stop"}""", airaSpeaking))
        assertNotNull(VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"hey aira"}""", airaSpeaking))
        val inline = VoiceBargeInFilter.shouldTriggerOnHypothesis("""{"partial":"no turn it off"}""", airaSpeaking)
        assertNotNull(inline)
        assertTrue(inline!!.contains("turn it off"))

        assertTrue(VoiceBargeInFilter.isPureStopPhrase("stop"))
        assertFalse(VoiceBargeInFilter.isPureStopPhrase("turn it off"))
    }

    @Test
    fun routesNewMediaVolumeAndHorizontalSwipeCommands() {
        assertEquals(LocalIntent.Media("play_pause"), LocalIntentRouter.route("pause video"))
        assertEquals(LocalIntent.Media("play_pause"), LocalIntentRouter.route("resume video"))
        assertEquals(LocalIntent.Volume("unmute"), LocalIntentRouter.route("unmute"))
        assertEquals(LocalIntent.Scroll("down"), LocalIntentRouter.route("next reel"))
        assertEquals(LocalIntent.Scroll("left"), LocalIntentRouter.route("swipe left"))
        assertEquals(LocalIntent.Scroll("right"), LocalIntentRouter.route("swipe right"))
    }
}
