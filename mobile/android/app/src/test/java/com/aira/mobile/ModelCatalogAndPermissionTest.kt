package com.aira.mobile

import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.actions.PermissionPolicy
import com.aira.mobile.brain.ModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogAndPermissionTest {
    @Test
    fun recommendsCorrectTierByDeviceRam() {
        assertEquals(ModelCatalog.GEMMA_3_1B, ModelCatalog.recommendedModelForRamGb(4))
        assertEquals(ModelCatalog.QWEN_2_5_1_5B, ModelCatalog.recommendedModelForRamGb(6))
        assertEquals(ModelCatalog.GEMMA_3N_E2B, ModelCatalog.recommendedModelForRamGb(8))
        assertEquals(ModelCatalog.GEMMA_3N_E2B, ModelCatalog.recommendedModelForRamGb(12))
    }

    @Test
    fun permissionPolicyGrantsAndRevokesCleanly() {
        val policy = PermissionPolicy()
        assertTrue(policy.isGranted(AiraPermission.SYSTEM_APPS))
        assertFalse(policy.isGranted(AiraPermission.CLOUD_FALLBACK))
        assertFalse(policy.isGranted(AiraPermission.VISION))

        policy.setGranted(AiraPermission.ACCESSIBILITY, true)
        assertTrue(policy.isGranted(AiraPermission.ACCESSIBILITY))

        policy.revokeAll()
        assertFalse(policy.isGranted(AiraPermission.SYSTEM_APPS))
        assertFalse(policy.isGranted(AiraPermission.ACCESSIBILITY))
    }
}
