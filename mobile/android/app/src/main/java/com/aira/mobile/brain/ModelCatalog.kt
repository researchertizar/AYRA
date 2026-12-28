package com.aira.mobile.brain

data class LocalModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val ramMinGb: Int,
    val approxSizeMb: Int,
    val supportsVision: Boolean,
    val description: String,
    val downloadHintUrl: String
)

object ModelCatalog {
    val GEMMA_3_1B = LocalModelSpec(
        id = "gemma-3-1b-it",
        displayName = "Gemma 3 1B-IT (INT4)",
        fileName = "gemma3-1b-it-int4.task",
        ramMinGb = 4,
        approxSizeMb = 550,
        supportsVision = false,
        description = "Ultra-light & super fast text model for 4 GB+ phones.",
        downloadHintUrl = "https://huggingface.co/litert-community/Gemma3-1B-IT"
    )

    val QWEN_2_5_1_5B = LocalModelSpec(
        id = "qwen2.5-1.5b-it",
        displayName = "Qwen2.5 1.5B-Instruct (INT4)",
        fileName = "qwen2.5-1.5b-instruct-int4.task",
        ramMinGb = 6,
        approxSizeMb = 1100,
        supportsVision = false,
        description = "Balanced offline reasoning and tool-calling for 6 GB+ phones.",
        downloadHintUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct"
    )

    val GEMMA_3N_E2B = LocalModelSpec(
        id = "gemma-3n-e2b-it",
        displayName = "Gemma 3n E2B-IT (Multimodal)",
        fileName = "gemma-3n-E2B-it-int4.task",
        ramMinGb = 8,
        approxSizeMb = 2100,
        supportsVision = true,
        description = "Recommended for Realme 13 5G (8 GB RAM): fast offline chat + local vision.",
        downloadHintUrl = "https://huggingface.co/google/gemma-3n-E2B-it-litert-preview"
    )

    val ALL: List<LocalModelSpec> = listOf(GEMMA_3_1B, QWEN_2_5_1_5B, GEMMA_3N_E2B)

    fun recommendedModelForRamGb(totalRamGb: Int): LocalModelSpec = when {
        totalRamGb >= 8 -> GEMMA_3N_E2B
        totalRamGb >= 6 -> QWEN_2_5_1_5B
        else -> GEMMA_3_1B
    }
}
