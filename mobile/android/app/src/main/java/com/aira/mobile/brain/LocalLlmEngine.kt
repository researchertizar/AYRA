package com.aira.mobile.brain

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.aira.mobile.diagnostics.AiraLogger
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
 * - Explicit PreferredBackend: tries LiteRT GPU (Mali-G57 OpenCL) first, automatically
 *   falling back to LiteRT CPU (new XNNPACK path, fixing RET_CHECK prefill_input_names error).
 * - Proper ChatML prompt wrapping for Qwen2.5, SmolLM, and DeepSeek models.
 * - Lazy-loaded only when needed (0 MB RAM in standby), auto-unloaded after 90s idle,
 *   immediately released on TRIM_MEMORY pressure.
 */
class LocalLlmEngine(
    private val context: Context,
    private val logger: AiraLogger? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var inference: LlmInference? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    var activeBackend: String = "Standby"
        private set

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
            val ext = f.extension.lowercase(Locale.US)
            if (ext == "tmp" || ext == "part") continue
            if (ext == "task" || ext == "bin") {
                if (f.length() < 64L * 1024L) {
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

    private fun createWithBackend(target: File, backend: LlmInference.Backend): LlmInference {
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(target.absolutePath)
            .setMaxTokens(512)
            .setPreferredBackend(backend)
            .build()
        return LlmInference.createFromOptions(context, options)
    }

    private fun ensureLoadedLocked(target: File) {
        if (inference != null && loadedModelPath == target.absolutePath) return
        releaseLocked()

        val startMs = System.currentTimeMillis()
        // Try Mali-G57 OpenCL GPU path first for 2-3x faster token throughput; fall back to new LiteRT CPU path.
        val engine: LlmInference = try {
            logger?.i("LLM", "Loading ${target.name} with LiteRT GPU backend…")
            createWithBackend(target, LlmInference.Backend.GPU).also {
                activeBackend = "LiteRT GPU"
            }
        } catch (gpuErr: Throwable) {
            logger?.w(
                "LLM",
                "GPU backend unavailable for ${target.name} (${gpuErr.message?.take(140)}), falling back to LiteRT CPU"
            )
            try {
                createWithBackend(target, LlmInference.Backend.CPU).also {
                    activeBackend = "LiteRT CPU"
                }
            } catch (cpuErr: Throwable) {
                activeBackend = "Error"
                logger?.e("LLM", "Failed to load ${target.name} on LiteRT CPU", cpuErr)
                throw cpuErr
            }
        }

        inference = engine
        loadedModelPath = target.absolutePath
        val elapsedMs = System.currentTimeMillis() - startMs
        logger?.i("LLM", "Ready: ${target.name} on $activeBackend in ${elapsedMs}ms")
    }

    suspend fun generate(
        prompt: String,
        modelFile: File? = null,
        systemPrompt: String = AgentActionParser.SYSTEM_TOOL_PROMPT,
        contextSnippet: String = ""
    ): String = withContext(Dispatchers.IO) {
        if (isThermallyThrottled()) {
            logger?.w("LLM", "Skipped LLM generation due to THERMAL_STATUS_SEVERE")
            return@withContext "Phone is running warm right now — using fast local commands until it cools down."
        }
        val target = modelFile?.takeIf { it.exists() } ?: installedModels().firstOrNull()
            ?: return@withContext "No local model installed yet. Open Brain tab to download SmolLM (159 MB) or Qwen2.5 1.5B in one tap."

        mutex.withLock {
            ensureLoadedLocked(target)
            scheduleIdleUnloadLocked()
            val formatted = ChatPromptFormatter.format(
                modelFileName = target.name,
                systemPrompt = systemPrompt,
                contextSnippet = contextSnippet,
                userPrompt = prompt
            )
            val genStart = System.currentTimeMillis()
            val raw = inference?.generateResponse(formatted).orEmpty()
            val clean = ChatPromptFormatter.stripSpecialTokens(raw)
            val genMs = System.currentTimeMillis() - genStart
            logger?.i("LLM", "Generated ${clean.length} chars on $activeBackend in ${genMs}ms")
            scheduleIdleUnloadLocked()
            if (clean.isEmpty()) "I didn't get a response from the local model. Try rephrasing." else clean
        }
    }

    suspend fun benchmarkModel(modelFile: File): String = withContext(Dispatchers.IO) {
        if (!modelFile.exists()) return@withContext "Model file not found."
        mutex.withLock {
            val loadStart = System.currentTimeMillis()
            ensureLoadedLocked(modelFile)
            val loadSec = (System.currentTimeMillis() - loadStart) / 1000.0

            val formatted = ChatPromptFormatter.format(
                modelFileName = modelFile.name,
                systemPrompt = "You are AIRA, a concise personal assistant on Android.",
                contextSnippet = "",
                userPrompt = "Reply in one short sentence confirming you are ready."
            )
            val genStart = System.currentTimeMillis()
            val raw = inference?.generateResponse(formatted).orEmpty()
            val output = ChatPromptFormatter.stripSpecialTokens(raw)
            val genMs = (System.currentTimeMillis() - genStart).coerceAtLeast(1L)
            val approxTokens = (output.split(Regex("\\s+")).size * 1.3).coerceAtLeast(1.0)
            val tokPerSec = approxTokens / (genMs / 1000.0)
            scheduleIdleUnloadLocked()
            val summary = String.format(
                Locale.getDefault(),
                "%s · Loaded in %.1fs · %.1f tok/s · \"%s\"",
                activeBackend,
                loadSec,
                tokPerSec,
                output.take(64)
            )
            logger?.i("LLM", "Benchmark ${modelFile.name}: $summary")
            summary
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
            activeBackend = "Standby"
        }
    }

    companion object {
        private const val IDLE_UNLOAD_MS = 90_000L
    }
}
