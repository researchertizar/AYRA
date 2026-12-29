package com.aira.mobile

import com.aira.mobile.core.SpeakerAuthStatus
import com.aira.mobile.voice.SpeakerMath
import com.aira.mobile.voice.WakeAudioRingBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerSpeakerVerificationTest {

    @Test
    fun `speaker math calibrates owner centroid accepts genuine voice and rejects impostor`() {
        val owner1 = floatArrayOf(0.88f, 0.35f, 0.22f, -0.15f, 0.12f, 0.08f)
        val owner2 = floatArrayOf(0.85f, 0.39f, 0.20f, -0.12f, 0.15f, 0.06f)
        val owner3 = floatArrayOf(0.90f, 0.31f, 0.24f, -0.18f, 0.10f, 0.09f)

        val profile = SpeakerMath.calibrateOwnerProfile(listOf(owner1, owner2, owner3), "balanced")
        assertTrue(profile.threshold in 0.50f..0.72f)

        // Genuine owner utterance slightly varied by room acoustics
        val ownerLive = floatArrayOf(0.84f, 0.38f, 0.25f, -0.14f, 0.11f, 0.05f)
        val (ownerStatus, ownerScore) = SpeakerMath.evaluateCandidate(ownerLive, profile)
        assertEquals(SpeakerAuthStatus.VERIFIED_OWNER, ownerStatus)
        assertTrue(ownerScore > 0.90f)

        // Orthogonal non-owner speaker embedding -> REJECTED
        val impostor = floatArrayOf(-0.20f, 0.78f, -0.45f, 0.32f, -0.18f, 0.12f)
        val (impostorStatus, _) = SpeakerMath.evaluateCandidate(impostor, profile)
        assertEquals(SpeakerAuthStatus.REJECTED, impostorStatus)

        // Binary profile round-trip serialization
        val bytes = SpeakerMath.serializeProfile(profile)
        val restored = SpeakerMath.deserializeProfile(bytes)
        assertNotNull(restored)
        assertEquals(profile.threshold, restored!!.threshold, 0.0001f)
        assertEquals(3, restored.samples.size)
    }

    @Test
    fun `wake audio ring buffer snapshots recent speech and zeroes memory on clear`() {
        val ring = WakeAudioRingBuffer(capacitySamples = 10)
        ring.append(shortArrayOf(1, 2, 3, 4, 5, 6), 6)
        ring.append(shortArrayOf(7, 8, 9, 10, 11, 12), 6)

        val snap = ring.snapshotRecent(5)
        assertEquals(listOf<Short>(8, 9, 10, 11, 12), snap.toList())

        ring.clearAndZero()
        assertEquals(0, ring.snapshotRecent(5).size)
    }
}
