package com.aira.mobile

import com.aira.mobile.brain.ChatPromptFormatter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptFormatterTest {
    @Test
    fun wrapsQwenAndSmolLmInChatMlTemplate() {
        val formatted = ChatPromptFormatter.format(
            modelFileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
            systemPrompt = "You are AIRA.",
            contextSnippet = "Context: Mon 9:00 AM",
            userPrompt = "Say hi"
        )
        assertTrue(formatted.startsWith("<|im_start|>system\n"))
        assertTrue(formatted.contains("You are AIRA."))
        assertTrue(formatted.contains("Context: Mon 9:00 AM"))
        assertTrue(formatted.contains("<|im_start|>user\nSay hi<|im_end|>"))
        assertTrue(formatted.endsWith("<|im_start|>assistant\n"))
    }

    @Test
    fun stripsThinkAndSpecialTokensCleanly() {
        val raw = "<think>checking</think><|im_start|>assistant Hello there!<|im_end|><|endoftext|>"
        val clean = ChatPromptFormatter.stripSpecialTokens(raw)
        assertFalse(clean.contains("<think>"))
        assertFalse(clean.contains("<|im_end|>"))
        assertFalse(clean.contains("<|endoftext|>"))
        assertTrue(clean == "Hello there!")
    }
}
