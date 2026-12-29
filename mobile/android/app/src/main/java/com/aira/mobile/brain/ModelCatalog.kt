package com.aira.mobile.brain

data class LocalModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val tierBadge: String,
    val ramMinGb: Int,
    val approxSizeMb: Int,
    val supportsVision: Boolean,
    val description: String,
    val downloadHintUrl: String,
    val directDownloadUrl: String
)

/**
 * Verified HTTP-200 open-access LiteRT .task models (no Hugging Face login required).
 */
object ModelCatalog {
    val SMOLLM_135M = LocalModelSpec(
        id = "smollm-135m-it",
        displayName = "SmolLM 135M Instruct",
        fileName = "SmolLM-135M-Instruct_multi-prefill-seq_q8_ekv1280.task",
        tierBadge = "INSTANT STARTER",
        ramMinGb = 2,
        approxSizeMb = 159,
        supportsVision = false,
        description = "Tiny 159 MB model that downloads in seconds — ultra-fast basic replies offline.",
        downloadHintUrl = "https://huggingface.co/litert-community/SmolLM-135M-Instruct",
        directDownloadUrl = "https://huggingface.co/litert-community/SmolLM-135M-Instruct/resolve/main/SmolLM-135M-Instruct_multi-prefill-seq_q8_ekv1280.task"
    )

    val QWEN_2_5_0_5B = LocalModelSpec(
        id = "qwen2.5-0.5b-it",
        displayName = "Qwen2.5 0.5B Instruct",
        fileName = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        tierBadge = "FAST DAILY",
        ramMinGb = 4,
        approxSizeMb = 521,
        supportsVision = false,
        description = "Sweet spot for speed and lightness (~521 MB). Great everyday assistant on any phone.",
        downloadHintUrl = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct",
        directDownloadUrl = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task"
    )

    val QWEN_2_5_1_5B = LocalModelSpec(
        id = "qwen2.5-1.5b-it",
        displayName = "Qwen2.5 1.5B Instruct (4K)",
        fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
        tierBadge = "RECOMMENDED · 8GB",
        ramMinGb = 6,
        approxSizeMb = 1525,
        supportsVision = false,
        description = "Best all-round brain for Realme 13 5G (8 GB RAM): sharp tool calling, summaries & 4K context.",
        downloadHintUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct",
        directDownloadUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task"
    )

    val DEEPSEEK_R1_1_5B = LocalModelSpec(
        id = "deepseek-r1-1.5b",
        displayName = "DeepSeek-R1 Distill 1.5B",
        fileName = "DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.task",
        tierBadge = "REASONING",
        ramMinGb = 8,
        approxSizeMb = 1749,
        supportsVision = false,
        description = "Step-by-step reasoning distill for tougher questions (hidden <think> tags auto-stripped).",
        downloadHintUrl = "https://huggingface.co/litert-community/DeepSeek-R1-Distill-Qwen-1.5B",
        directDownloadUrl = "https://huggingface.co/litert-community/DeepSeek-R1-Distill-Qwen-1.5B/resolve/main/DeepSeek-R1-Distill-Qwen-1.5B_multi-prefill-seq_q8_ekv4096.task"
    )

    val ALL: List<LocalModelSpec> = listOf(SMOLLM_135M, QWEN_2_5_0_5B, QWEN_2_5_1_5B, DEEPSEEK_R1_1_5B)

    fun recommendedModelForRamGb(totalRamGb: Int): LocalModelSpec = when {
        totalRamGb >= 6 -> QWEN_2_5_1_5B
        totalRamGb >= 4 -> QWEN_2_5_0_5B
        else -> SMOLLM_135M
    }
}
