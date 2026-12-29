package com.aira.mobile

import com.aira.mobile.actions.AccessibilitySecurityPolicy
import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.voice.NeuralVoiceManager
import com.aira.mobile.voice.VadFrameDecision
import com.aira.mobile.voice.WakeMatchResult
import com.aira.mobile.voice.WakeVadGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeVadAndSecurityTest {

    @Test
    fun `digital silence rms 2 to 8 never feeds Vosk or triggers phantom wakes`() {
        val gate = WakeVadGate(hangoverFrames = 6)
        val phantomIra = WakeMatchResult(matchedPhrase = "ira", trailingCommand = "", isPartial = true)
        val phantomHeyEra = WakeMatchResult(matchedPhrase = "hey era", trailingCommand = "", isPartial = true)

        // Simulate 100 consecutive frames (10 seconds) of rms=2..8 from Ahayas's device log
        val silenceLevels = listOf(2f, 3f, 6f, 4f, 8f, 5f, 2f, 3f, 7f, 6f)
        repeat(100) { idx ->
            val rms = silenceLevels[idx % silenceLevels.size]
            val decision = gate.onFrame(rawRms = rms, postAgcRms = rms, sensitivity = "balanced")
            assertEquals(VadFrameDecision.SKIP_SILENCE, decision)
            assertFalse(gate.acceptsMatch(phantomIra, "balanced"))
            assertFalse(gate.acceptsMatch(phantomHeyEra, "balanced"))
        }
        assertFalse(gate.isInSpeech)
        assertEquals(0, gate.speechFrames)
    }

    @Test
    fun `spoken wake feeds speech frames accepts match and resets after hangover`() {
        val gate = WakeVadGate(hangoverFrames = 4)

        // 400ms of natural spoken "Hey AIRA" (rawRms ~ 260..473, postAgcRms ~ 950..1600)
        assertEquals(VadFrameDecision.FEED_SPEECH, gate.onFrame(220f, 880f, "balanced"))
        assertEquals(VadFrameDecision.FEED_SPEECH, gate.onFrame(473f, 1520f, "balanced"))
        assertEquals(VadFrameDecision.FEED_SPEECH, gate.onFrame(340f, 1180f, "balanced"))

        val realWake = WakeMatchResult(matchedPhrase = "hey aira", trailingCommand = "", isPartial = true)
        assertTrue(gate.acceptsMatch(realWake, "balanced"))

        val strongIra = WakeMatchResult(matchedPhrase = "ira", trailingCommand = "", isPartial = true)
        assertTrue(gate.acceptsMatch(strongIra, "balanced"))

        // Trailing silence hangover (3 frames FEED_SPEECH, 4th frame RESET_AFTER_SILENCE)
        assertEquals(VadFrameDecision.FEED_SPEECH, gate.onFrame(12f, 12f, "balanced"))
        assertEquals(VadFrameDecision.FEED_SPEECH, gate.onFrame(8f, 8f, "balanced"))
        assertEquals(VadFrameDecision.FEED_SPEECH, gate.onFrame(5f, 5f, "balanced"))
        assertEquals(VadFrameDecision.RESET_AFTER_SILENCE, gate.onFrame(4f, 4f, "balanced"))

        // Peak trackers must be completely cleared so subsequent silence cannot ride old energy
        assertFalse(gate.isInSpeech)
        assertEquals(0f, gate.peakRawRms, 0.001f)
        assertEquals(0f, gate.peakAgcRms, 0.001f)
        assertEquals(VadFrameDecision.SKIP_SILENCE, gate.onFrame(3f, 3f, "balanced"))
    }

    @Test
    fun `quiet whisper triggers multi syllable hey aira while rejecting weak bare ira`() {
        val gate = WakeVadGate(hangoverFrames = 6)
        gate.onFrame(185f, 540f, "balanced")
        gate.onFrame(195f, 590f, "balanced")

        val quietHeyAira = WakeMatchResult(matchedPhrase = "hey aira", trailingCommand = "", isPartial = true)
        val quietBareIra = WakeMatchResult(matchedPhrase = "ira", trailingCommand = "", isPartial = true)
        val quietIraWithCmd = WakeMatchResult(matchedPhrase = "ira", trailingCommand = "flashlight on", isPartial = false)

        assertTrue(gate.acceptsMatch(quietHeyAira, "balanced"))
        assertFalse(gate.acceptsMatch(quietBareIra, "balanced"))
        assertTrue(gate.acceptsMatch(quietIraWithCmd, "balanced"))
    }

    @Test
    fun `accessibility security policy blocks password pin otp nodes and unsafe url schemes`() {
        // Password / PIN / OTP nodes must always be excluded
        assertTrue(
            AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = true,
                isPassword = true,
                className = "android.widget.EditText",
                viewIdResourceName = "com.app:id/user_field"
            )
        )
        assertTrue(
            AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = true,
                isPassword = false,
                className = "android.widget.EditText",
                viewIdResourceName = "com.bank.mobile:id/pin_entry_box"
            )
        )
        assertTrue(
            AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = true,
                isPassword = false,
                className = "android.widget.EditText",
                viewIdResourceName = "com.pay:id/otp_input"
            )
        )
        // Normal visible UI nodes remain accessible
        assertFalse(
            AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = true,
                isPassword = false,
                className = "android.widget.EditText",
                viewIdResourceName = "com.whatsapp:id/entry"
            )
        )

        // URL scheme guard
        assertTrue(AccessibilitySecurityPolicy.isSafeWebUrl("https://www.google.com/search?q=weather"))
        assertFalse(AccessibilitySecurityPolicy.isSafeWebUrl("javascript:alert(1)"))
        assertFalse(AccessibilitySecurityPolicy.isSafeWebUrl("file:///data/data/com.aira.mobile/files/aira.log"))
        assertFalse(AccessibilitySecurityPolicy.isSafeWebUrl("content://contacts/people"))
        assertFalse(AccessibilitySecurityPolicy.isSafeWebUrl("intent://scan/#Intent;end"))
    }

    @Test
    fun `logger secret redaction masks api keys and bearer tokens`() {
        val raw = "Cloud key sk-proj-AbCdEfGhIjKlMnOpQrStUv1234 and AIzaSyD9876543210abcdefGHIJKL with Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"
        val clean = AiraLogger.redactSecrets(raw)
        assertFalse(clean.contains("sk-proj-"))
        assertFalse(clean.contains("AIzaSy"))
        assertFalse(clean.contains("eyJhbGci"))
        assertTrue(clean.contains("[REDACTED]"))
    }

    @Test
    fun `neural voice clause splitter breaks sentences cleanly for low latency streaming`() {
        val clauses = NeuralVoiceManager.splitIntoClauses("Opening WhatsApp. Let me know if you need anything else!")
        assertEquals(listOf("Opening WhatsApp.", "Let me know if you need anything else!"), clauses)
    }
}
