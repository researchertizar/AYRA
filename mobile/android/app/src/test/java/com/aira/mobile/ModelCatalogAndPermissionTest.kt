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
    fun recommendsCorrectOpenAccessTierByDeviceRam() {
        assertEquals(ModelCatalog.SMOLLM_135M, ModelCatalog.recommendedModelForRamGb(2))
        assertEquals(ModelCatalog.QWEN_2_5_0_5B, ModelCatalog.recommendedModelForRamGb(4))
        assertEquals(ModelCatalog.QWEN_2_5_1_5B, ModelCatalog.recommendedModelForRamGb(6))
        assertEquals(ModelCatalog.QWEN_2_5_1_5B, ModelCatalog.recommendedModelForRamGb(8))
    }

    @Test
    fun allCatalogModelsHaveDirectOpenAccessUrls() {
        assertEquals(4, ModelCatalog.ALL.size)
        ModelCatalog.ALL.forEach { spec ->
            assertTrue(
                "Model ${spec.id} must have direct litert-community HTTPS URL",
                spec.directDownloadUrl.startsWith("https://huggingface.co/litert-community/") &&
                    spec.directDownloadUrl.endsWith(".task")
            )
            assertTrue("Model ${spec.id} size must be positive", spec.approxSizeMb > 0)
        }
    }

    @Test
    fun permissionPolicyGrantsAndRevokesCleanly() {
        val policy = PermissionPolicy()
        assertTrue(policy.isGranted(AiraPermission.SYSTEM_APPS))
        assertTrue(policy.isGranted(AiraPermission.CALLS_SMS))
        assertFalse(policy.isGranted(AiraPermission.CLOUD_FALLBACK))
        assertFalse(policy.isGranted(AiraPermission.VISION))

        policy.setGranted(AiraPermission.ACCESSIBILITY, true)
        assertTrue(policy.isGranted(AiraPermission.ACCESSIBILITY))

        policy.revokeAll()
        assertFalse(policy.isGranted(AiraPermission.SYSTEM_APPS))
        assertFalse(policy.isGranted(AiraPermission.CALLS_SMS))
        assertFalse(policy.isGranted(AiraPermission.ACCESSIBILITY))
    }
}
