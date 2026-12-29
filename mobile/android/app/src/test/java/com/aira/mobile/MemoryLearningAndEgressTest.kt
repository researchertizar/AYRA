package com.aira.mobile

import com.aira.mobile.core.MemoryKind
import com.aira.mobile.core.MemorySensitivity
import com.aira.mobile.memory.MemoryAndLearningEngine
import com.aira.mobile.memory.StoredMemoryRecord
import com.aira.mobile.security.EncryptedEnvelope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryLearningAndEgressTest {

    @Test
    fun `aes 256 gcm envelope encrypts decrypts and rejects cross table aad tampering`() {
        val envelope = EncryptedEnvelope.newJvmTestInstance()
        val ct = envelope.encryptText("My private note", "memory_records:content")
        assertTrue(ct.startsWith("v1:"))
        assertEquals("My private note", envelope.decryptText(ct, "memory_records:content"))

        // Swapping ciphertext into a different record/table AAD scope MUST fail GCM authentication
        assertNull(envelope.decryptText(ct, "reminders:title"))
    }

    @Test
    fun `direct correction and alias learning supersedes older aliases offline`() {
        val taught = MemoryAndLearningEngine.parseDirectLearningIntent(
            "When I say prayer mode, put phone on vibrate for 25 minutes"
        )
        assertNotNull(taught)
        assertEquals(MemoryKind.ALIAS, taught!!.kind)
        assertEquals("prayer mode", taught.triggerPhrase)
        assertEquals("put phone on vibrate for 25 minutes", taught.targetCommand)

        val correction = MemoryAndLearningEngine.parseDirectLearningIntent(
            "No, prayer mode means put phone on silent for 30 minutes"
        )
        assertNotNull(correction)
        assertEquals(MemoryKind.CORRECTION, correction!!.kind)

        // Newer correction comes first in learnedRecords list and overrides the older alias
        val records = listOf(
            StoredMemoryRecord(
                id = 2L,
                kind = MemoryKind.CORRECTION,
                content = correction.content,
                triggerPhrase = correction.triggerPhrase,
                targetCommand = correction.targetCommand,
                sensitivity = MemorySensitivity.STANDARD,
                confirmed = true,
                updatedAt = 2_000L
            ),
            StoredMemoryRecord(
                id = 1L,
                kind = MemoryKind.ALIAS,
                content = taught.content,
                triggerPhrase = taught.triggerPhrase,
                targetCommand = taught.targetCommand,
                sensitivity = MemorySensitivity.STANDARD,
                confirmed = true,
                updatedAt = 1_000L
            )
        )

        val resolved = MemoryAndLearningEngine.resolveLearnedCommand("Hey AYRA, prayer mode!", records)
        assertEquals("put phone on silent for 30 minutes", resolved)
    }

    @Test
    fun `cloud privacy egress filter blocks sensitive memories phone numbers and api tokens`() {
        val records = listOf(
            StoredMemoryRecord(
                id = 1L,
                kind = MemoryKind.PREFERENCE,
                content = "Prefers concise spoken answers",
                triggerPhrase = "",
                targetCommand = "",
                sensitivity = MemorySensitivity.STANDARD,
                confirmed = true,
                updatedAt = 100L
            ),
            StoredMemoryRecord(
                id = 2L,
                kind = MemoryKind.FACT,
                content = "Bank OTP PIN is 4829",
                triggerPhrase = "",
                targetCommand = "",
                sensitivity = MemoryAndLearningEngine.classifySensitivity("Bank OTP PIN is 4829"),
                confirmed = true,
                updatedAt = 200L
            ),
            StoredMemoryRecord(
                id = 3L,
                kind = MemoryKind.FACT,
                content = "Home phone +91 98765 43210",
                triggerPhrase = "",
                targetCommand = "",
                sensitivity = MemoryAndLearningEngine.classifySensitivity("Home phone +91 98765 43210"),
                confirmed = true,
                updatedAt = 300L
            )
        )

        val safeForCloud = MemoryAndLearningEngine.selectCloudSafeMemories(records)
        assertEquals(listOf("Prefers concise spoken answers"), safeForCloud)
    }
}
