package com.aira.mobile.diagnostics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

enum class LogLevel {
    INFO,
    WARN,
    ERROR
}

data class LogRecord(
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String
) {
    fun formatLine(): String {
        val stamp = synchronized(FMT_LOCK) {
            LINE_FMT.format(Date(timestampMs))
        }
        return "$stamp [${level.name}/$tag] $message"
    }

    companion object {
        private val FMT_LOCK = Any()
        private val LINE_FMT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
}

/**
 * Pure-JVM compatible persistent ring-buffer + rotating file diagnostic logger.
 * Writes to `filesDir/logs/aira.log` (rotating to `aira.log.1` when exceeding maxBytes).
 * Zero hard dependency on `android.util.Log` so it is directly unit-testable on JVM.
 */
class AiraLogger(
    private val logsDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxRingEntries: Int = DEFAULT_RING_SIZE
) {
    private val lock = Any()
    private val ring = ArrayDeque<LogRecord>(maxRingEntries)
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    init {
        logsDir.mkdirs()
    }

    fun logFile(): File = File(logsDir, "aira.log")

    fun rotatedFile(): File = File(logsDir, "aira.log.1")

    fun i(tag: String, message: String) = write(LogLevel.INFO, tag, message, null)

    fun w(tag: String, message: String, err: Throwable? = null) = write(LogLevel.WARN, tag, message, err)

    fun e(tag: String, message: String, err: Throwable? = null) = write(LogLevel.ERROR, tag, message, err)

    fun installGlobalCrashHandler() {
        synchronized(Companion) {
            if (crashHandlerInstalled) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    e("CRASH", "Uncaught exception on thread '${thread.name}'", throwable)
                } catch (_: Throwable) {
                    // Best effort disk flush before delegating
                } finally {
                    previous?.uncaughtException(thread, throwable)
                }
            }
            crashHandlerInstalled = true
        }
    }

    private fun write(level: LogLevel, tag: String, message: String, err: Throwable?) {
        val cleanTag = tag.trim().uppercase(Locale.US).ifEmpty { "AIRA" }
        val rawFullMsg = if (err != null) {
            val detail = err.stackTraceToString().lineSequence().take(12).joinToString(" | ")
            "$message :: $detail"
        } else {
            message
        }
        val fullMsg = redactSecrets(rawFullMsg)
            .replace('\r', ' ')
            .replace('\n', ' ')
            .take(MAX_LINE_LEN)

        val record = LogRecord(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = cleanTag,
            message = fullMsg
        )

        synchronized(lock) {
            if (ring.size >= maxRingEntries) {
                ring.removeFirst()
            }
            ring.addLast(record)
            appendToFileLocked(record.formatLine())
        }
        _version.value = _version.value + 1L
    }

    private fun appendToFileLocked(line: String) {
        try {
            logsDir.mkdirs()
            val file = logFile()
            if (file.exists() && file.length() >= maxBytes) {
                val backup = rotatedFile()
                if (backup.exists()) backup.delete()
                file.renameTo(backup)
            }
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
        } catch (_: Exception) {
            // Never crash assistant execution because disk logging failed
        }
    }

    fun recent(
        limit: Int = 250,
        minLevel: LogLevel = LogLevel.INFO,
        tagFilter: String? = null
    ): List<LogRecord> = synchronized(lock) {
        val filterTag = tagFilter?.trim()?.uppercase(Locale.US).orEmpty()
        ring.asSequence()
            .filter { it.level.ordinal >= minLevel.ordinal }
            .filter { filterTag.isEmpty() || filterTag == "ALL" || it.tag.contains(filterTag) }
            .toList()
            .takeLast(limit.coerceAtLeast(1))
            .reversed()
    }

    fun exportText(maxExportBytes: Int = 256_000): String = synchronized(lock) {
        val file = logFile()
        if (!file.exists()) {
            return ring.joinToString("\n") { it.formatLine() }
        }
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.length > maxExportBytes) raw.takeLast(maxExportBytes) else raw
        } catch (_: Exception) {
            ring.joinToString("\n") { it.formatLine() }
        }
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            try {
                if (logFile().exists()) logFile().delete()
                if (rotatedFile().exists()) rotatedFile().delete()
            } catch (_: Exception) {
                // Best effort
            }
        }
        _version.value = _version.value + 1L
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 1_500_000L
        const val DEFAULT_RING_SIZE = 400
        private const val MAX_LINE_LEN = 1200

        @Volatile
        private var crashHandlerInstalled = false

        private val SK_KEY_RE = Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b")
        private val AIZA_KEY_RE = Regex("\\bAIza[0-9A-Za-z_-]{20,}\\b")
        private val BEARER_TOKEN_RE = Regex("(?i)\\bbearer\\s+[A-Za-z0-9._\\-]{16,}\\b")

        /**
         * Masks API keys and bearer tokens before storing log lines in memory or on disk.
         */
        fun redactSecrets(input: String): String {
            var masked = SK_KEY_RE.replace(input, "[REDACTED]")
            masked = AIZA_KEY_RE.replace(masked, "[REDACTED]")
            masked = BEARER_TOKEN_RE.replace(masked, "Bearer [REDACTED]")
            return masked
        }

        private val PROTO_STATUS_RE = Regex("\\[type\\.googleapis\\.com/[^\\]]*\\]?", RegexOption.IGNORE_CASE)
        private val HEX_ESCAPE_RE = Regex("(?:\\\\x[0-9a-fA-F]{2})+")
        private val PREFIX_NOISE_RE = Regex("^(?:%s)?(?:INTERNAL|INVALID_ARGUMENT|FAILED_PRECONDITION|UNKNOWN):\\s*", RegexOption.IGNORE_CASE)

        /**
         * Turns raw MediaPipe / C++ / JNI exceptions (which often embed binary hex protobuf blobs)
         * into concise, actionable messages for chat bubbles while full traces go to `aira.log`.
         */
        fun sanitizeEngineError(err: Throwable): String {
            val raw = (err.message ?: err.javaClass.simpleName).trim()
            val lower = raw.lowercase(Locale.US)
            return when {
                lower.contains("prefill_input_names") || lower.contains("preferredbackend") || lower.contains("legacy cpu") ->
                    "Model backend mismatch — switch to LiteRT GPU/CPU path and retry (details saved in Logs)."
                lower.contains("outofmemory") || lower.contains("std::bad_alloc") || lower.contains("failed to allocate") ->
                    "Not enough free RAM for this model. Tap Free RAM or switch to Qwen2.5 0.5B / SmolLM."
                lower.contains("model file") || lower.contains("no such file") || lower.contains("unable to open") ->
                    "Model file couldn't be opened. Try re-selecting or re-downloading it in Brain."
                else -> {
                    var clean = PROTO_STATUS_RE.replace(raw, " ")
                    clean = HEX_ESCAPE_RE.replace(clean, " ")
                    clean = PREFIX_NOISE_RE.replace(clean.trim(), "")
                    clean = clean.replace(Regex("\\s+"), " ").trim()
                    if (clean.isEmpty()) "Local AI encountered an error (check Logs tab)." else clean.take(220)
                }
            }
        }
    }
}
