package com.aira.mobile.brain

import android.app.ActivityManager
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
 * Tier 2 on-device LiteRT / MediaPipe LLM engine tuned for Realme 13 5G (Dimensity 6300, 8 GB RAM).
 * - Defaults `_q8_` / INT8 quantized models directly to `LlmInference.Backend.CPU` (new LiteRT XNNPACK
 *   path), avoiding Mali-G57 OpenCL shader hangs / OOM process kills observed in live logs.
 * - Executes load & inference inside the engine's own SupervisorJob scope so UI/HUD cancellation
 *   never throws `Job was cancelled` mid-load.
 * - Warm cache kept for 5 minutes (freed immediately on TRIM_MEMORY_RUNNING_LOW).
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

    @Volatile
    var preferredBackend: String = "cpu" // "cpu" | "gpu"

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

    private fun shouldUseCpuFirst(target: File): Boolean {
        val low = target.name.lowercase(Locale.US)
        // INT8 / q8 models hang or OOM on Dimensity 6300 Mali-G57 OpenCL GPU; CPU XNNPACK is fast & rock-solid.
        return preferredBackend != "gpu" || low.contains("_q8_") || low.contains("int8")
    }

    private fun ensureLoadedLocked(target: File) {
        if (inference != null && loadedModelPath == target.absolutePath) return
        releaseLocked()

        val startMs = System.currentTimeMillis()
        val cpuFirst = shouldUseCpuFirst(target)
        val primary = if (cpuFirst) LlmInference.Backend.CPU else LlmInference.Backend.GPU
        val secondary = if (cpuFirst) LlmInference.Backend.GPU else LlmInference.Backend.CPU
        val primaryName = if (cpuFirst) "LiteRT CPU" else "LiteRT GPU"
        val secondaryName = if (cpuFirst) "LiteRT GPU" else "LiteRT CPU"

        val engine: LlmInference = try {
            logger?.i("LLM", "Loading ${target.name} with $primaryName backend…")
            createWithBackend(target, primary).also {
                activeBackend = primaryName
            }
        } catch (firstErr: Throwable) {
            logger?.w(
                "LLM",
                "$primaryName unavailable for ${target.name} (${firstErr.message?.take(140)}), falling back to $secondaryName"
            )
            try {
                createWithBackend(target, secondary).also {
                    activeBackend = secondaryName
                }
            } catch (secondErr: Throwable) {
                activeBackend = "Error"
                logger?.e("LLM", "Failed to load ${target.name} on both backends", secondErr)
                throw secondErr
            }
        }

        inference = engine
        loadedModelPath = target.absolutePath
        val elapsedMs = System.currentTimeMillis() - startMs
        logger?.i("LLM", "Ready: ${target.name} on $activeBackend in ${elapsedMs}ms")
    }

    fun prewarmModelAsync(modelFile: File?) {
        val target = modelFile?.takeIf { it.exists() } ?: return
        if (isLoaded && loadedModelPath == target.absolutePath) return
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mem)
        val availGb = mem.availMem / (1024.0 * 1024.0 * 1024.0)
        if (availGb < 2.2) {
            logger?.i("LLM", "Skipped background prewarm (only ${String.format(Locale.US, "%.1f", availGb)} GB free RAM)")
            return
        }
        scope.launch {
            mutex.withLock {
                try {
                    ensureLoadedLocked(target)
                    scheduleIdleUnloadLocked()
                } catch (_: Throwable) {
                    // Already logged inside ensureLoadedLocked
                }
            }
        }
    }

    suspend fun generate(
        prompt: String,
        modelFile: File? = null,
        systemPrompt: String = AgentActionParser.SYSTEM_TOOL_PROMPT,
        contextSnippet: String = ""
    ): String {
        if (isThermallyThrottled()) {
            logger?.w("LLM", "Skipped LLM generation due to THERMAL_STATUS_SEVERE")
            return "Phone is running warm right now — using fast local commands until it cools down."
        }
        val target = modelFile?.takeIf { it.exists() } ?: installedModels().firstOrNull()
            ?: return "No local model installed yet. Open Brain tab to download SmolLM (159 MB) or Qwen2.5 1.5B."

        // Run inside the engine's own SupervisorJob scope so HUD close/re-trigger never cancels native load/gen!
        return withContext(scope.coroutineContext) {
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
    }

    suspend fun benchmarkModel(modelFile: File): String {
        if (!modelFile.exists()) return "Model file not found."
        return withContext(scope.coroutineContext) {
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
        private const val IDLE_UNLOAD_MS = 300_000L // 5 min warm in RAM
    }
}
