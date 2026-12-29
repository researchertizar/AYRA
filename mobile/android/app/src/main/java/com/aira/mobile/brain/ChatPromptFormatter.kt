package com.aira.mobile.brain

/**
 * Pure-Kotlin prompt formatter for LiteRT / MediaPipe instruction-tuned `.task` models.
 * Qwen2.5, SmolLM, and DeepSeek-R1-Distill-Qwen all use ChatML `<|im_start|>role...<|im_end|>`.
 */
object ChatPromptFormatter {
    private val SPECIAL_TOKEN_RE = Regex(
        "<\\|im_end\\|>|<\\|im_start\\|>\\s*(?:assistant|user|system)?|<\\|endoftext\\|>|<end_of_turn>|<start_of_turn>\\s*(?:model|user)?|</s>",
        RegexOption.IGNORE_CASE
    )
    private val THINK_BLOCK_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)

    fun usesChatMl(modelFileName: String): Boolean {
        val low = modelFileName.lowercase()
        return low.contains("qwen") || low.contains("smollm") || low.contains("deepseek")
    }

    fun format(
        modelFileName: String,
        systemPrompt: String,
        contextSnippet: String,
        userPrompt: String
    ): String {
        val systemFull = buildString {
            append(systemPrompt.trim())
            if (contextSnippet.isNotBlank()) {
                append("\n\n").append(contextSnippet.trim())
            }
        }
        return if (usesChatMl(modelFileName)) {
            buildString {
                append("<|im_start|>system\n")
                append(systemFull)
                append("<|im_end|>\n<|im_start|>user\n")
                append(userPrompt.trim())
                append("<|im_end|>\n<|im_start|>assistant\n")
            }
        } else {
            buildString {
                append(systemFull).append("\n\nUser: ")
                append(userPrompt.trim())
                append("\nAIRA:")
            }
        }
    }

    fun stripSpecialTokens(raw: String): String {
        var clean = THINK_BLOCK_RE.replace(raw, " ")
        clean = SPECIAL_TOKEN_RE.replace(clean, " ")
        return clean.replace(Regex("[ \\t]+"), " ").replace(Regex("\\n{3,}"), "\n\n").trim()
    }
}
