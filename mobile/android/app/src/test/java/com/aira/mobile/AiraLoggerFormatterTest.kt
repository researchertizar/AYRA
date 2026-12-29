package com.aira.mobile

import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.diagnostics.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class AiraLoggerFormatterTest {
    @Test
    fun sanitizesMediaPipeBackendProtobufDump() {
        val raw = """
            Failed to initialize session: %sINTERNAL: CalculatorGraph::Run() failed:
            RET_CHECK failure (third_party/odml/infra/genai/inference/utils/tflite_utils/tflite_llm_utils.cc:153)
            prefill_input_names.size() % 2 == 0 (1 vs. 0) Please set PreferredBackend to CPU in LlmInferenceOptions.
            [type.googleapis.com/mediapipe.StatusList='\n\xe6\x03\x08\r\x12\xe1\x03']
        """.trimIndent()
        val clean = AiraLogger.sanitizeEngineError(RuntimeException(raw))
        assertFalse(clean.contains("StatusList"))
        assertFalse(clean.contains("\\xe6"))
        assertTrue(clean.lowercase().contains("litert"))
    }

    @Test
    fun stripsRawHexAndTruncatesGenericErrors() {
        val raw = "%sINTERNAL: boom \\x0a\\xfe\\x01 happened " + "x".repeat(400)
        val clean = AiraLogger.sanitizeEngineError(RuntimeException(raw))
        assertFalse(clean.contains("\\x0a"))
        assertTrue(clean.startsWith("boom"))
        assertTrue(clean.length <= 220)
    }

    @Test
    fun rotatesLogFileAndFiltersByLevelAndTag() {
        val dir = Files.createTempDirectory("aira_log_test").toFile()
        try {
            val logger = AiraLogger(logsDir = dir, maxBytes = 250L, maxRingEntries = 50)
            repeat(8) { idx ->
                logger.i("WAKE", "Wake sample event number $idx with padding text to force rotation")
            }
            logger.w("AUDIO", "Transient recognizer retry")
            logger.e("LLM", "Model load failed", IllegalStateException("boom"))

            assertTrue(logger.logFile().exists())
            assertTrue(logger.rotatedFile().exists())

            val errs = logger.recent(minLevel = LogLevel.ERROR)
            assertEquals(1, errs.size)
            assertEquals("LLM", errs.first().tag)

            val audioOnly = logger.recent(tagFilter = "AUDIO")
            assertEquals(1, audioOnly.size)
            assertEquals(LogLevel.WARN, audioOnly.first().level)

            logger.clear()
            assertEquals(0, logger.recent().size)
            assertFalse(logger.logFile().exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
