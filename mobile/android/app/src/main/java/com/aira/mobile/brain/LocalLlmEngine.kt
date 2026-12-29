package com.aira.mobile.brain

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Tier 2 on-device LiteRT / MediaPipe LLM engine tuned for Realme 13 5G (8 GB RAM).
 * - Lazy-loaded only when needed (0 MB RAM in standby)
 * - Auto-unloaded after 90 seconds of inactivity
 * - Immediately released on TRIM_MEMORY pressure
 * - Thermal-throttled if device reaches THERMAL_STATUS_SEVERE
 * - Supports agentic tool-calling prompt + conversation history + memory notes + benchmarking
 */
class LocalLlmEngine(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var inference: LlmInference? = null

    @Volatile
    private var loadedModelPath: String? = null

    private var idleUnloadJob: Job? = null

    val isLoaded: Boolean
        get() = inference != null

    val activeModelName: String?
        get() = loadedModelPath?.let { File(it).name }

    fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun installedModels(): List<File> {
        val dir = modelsDir()
        val files = dir.listFiles() ?: return emptyList()
        val valid = mutableListOf<File>()
        for (f in files) {
            if (!f.isFile) continue
            val ext = f.extension.lowercase()
            if (ext == "tmp" || ext == "part") continue
            if (ext == "task" || ext == "bin") {
                if (f.length() < 64L * 1024L) {
                    // Clean up leftover 0-byte / severely truncated files from earlier interrupted imports.
                    try { f.delete() } catch (_: Exception) {}
                } else if (f.length() >= 1_048_576L) {
                    valid.add(f)
                }
            }
        }
        return valid.sortedBy { it.name }
    }

    private fun isThermallyThrottled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private fun ensureLoadedLocked(target: File) {
        if (inference == null || loadedModelPath != target.absolutePath) {
            releaseLocked()
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(target.absolutePath)
                .setMaxTokens(512)
                .build()
            inference = LlmInference.createFromOptions(context, options)
            loadedModelPath = target.absolutePath
        }
    }

    suspend fun generate(
        prompt: String,
        modelFile: File? = null,
        systemPrompt: String = AgentActionParser.SYSTEM_TOOL_PROMPT,
        contextSnippet: String = ""
    ): String = withContext(Dispatchers.IO) {
        if (isThermallyThrottled()) {
            return@withContext "Phone is running warm right now — using fast local commands until it cools down."
        }
        val target = modelFile?.takeIf { it.exists() } ?: installedModels().firstOrNull()
            ?: return@withContext "No local model installed yet. Open Models tab to download SmolLM (159 MB) or Qwen2.5 1.5B in one tap."

        mutex.withLock {
            ensureLoadedLocked(target)
            scheduleIdleUnloadLocked()
            val fullPrompt = buildString {
                append(systemPrompt.trim()).append("\n\n")
                if (contextSnippet.isNotBlank()) {
                    append(contextSnippet.trim()).append("\n\n")
                }
                append("User: ").append(prompt.trim()).append("\nAIRA:")
            }
            val raw = inference?.generateResponse(fullPrompt)?.trim().orEmpty()
            scheduleIdleUnloadLocked()
            if (raw.isEmpty()) "I didn't get a response from the local model. Try rephrasing." else raw
        }
    }

    suspend fun benchmarkModel(modelFile: File): String = withContext(Dispatchers.IO) {
        if (!modelFile.exists()) return@withContext "Model file not found."
        mutex.withLock {
            val loadStart = System.currentTimeMillis()
            ensureLoadedLocked(modelFile)
            val loadSec = (System.currentTimeMillis() - loadStart) / 1000.0

            val genStart = System.currentTimeMillis()
            val output = inference?.generateResponse(
                "Reply in exactly one short sentence confirming AIRA is ready on Android."
            )?.trim().orEmpty()
            val genMs = (System.currentTimeMillis() - genStart).coerceAtLeast(1L)
            val approxTokens = (output.split(Regex("\\s+")).size * 1.3).coerceAtLeast(1.0)
            val tokPerSec = approxTokens / (genMs / 1000.0)
            scheduleIdleUnloadLocked()
            String.format(
                Locale.getDefault(),
                "Loaded in %.1fs · %.1f tok/s · \"%s\"",
                loadSec,
                tokPerSec,
                output.take(72)
            )
        }
    }

    fun unload() {
        scope.launch {
            mutex.withLock { releaseLocked() }
        }
    }

    fun releaseOnMemoryPressure() {
        idleUnloadJob?.cancel()
        scope.launch {
            mutex.withLock { releaseLocked() }
        }
    }

    private fun scheduleIdleUnloadLocked() {
        idleUnloadJob?.cancel()
        idleUnloadJob = scope.launch {
            delay(IDLE_UNLOAD_MS)
            mutex.withLock { releaseLocked() }
        }
    }

    private fun releaseLocked() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
        try {
            inference?.close()
        } catch (_: Throwable) {
            // Best-effort native release
        } finally {
            inference = null
            loadedModelPath = null
        }
    }

    companion object {
        private const val IDLE_UNLOAD_MS = 90_000L
    }
}
