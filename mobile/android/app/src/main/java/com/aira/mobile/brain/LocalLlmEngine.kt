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

/**
 * Tier 2 on-device LiteRT / MediaPipe LLM engine tuned for Realme 13 5G (8 GB RAM).
 * - Lazy-loaded only when needed (0 MB RAM in standby)
 * - Auto-unloaded after 90 seconds of inactivity
 * - Immediately released on TRIM_MEMORY pressure
 * - Thermal-throttled if device reaches THERMAL_STATUS_SEVERE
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

    fun installedModels(): List<File> =
        modelsDir().listFiles { f -> f.isFile && (f.extension == "task" || f.extension == "bin") }
            ?.sortedBy { it.name } ?: emptyList()

    private fun isThermallyThrottled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    suspend fun generate(prompt: String, modelFile: File? = null): String = withContext(Dispatchers.IO) {
        if (isThermallyThrottled()) {
            return@withContext "Phone is running warm right now — using fast local commands until it cools down."
        }
        val target = modelFile ?: installedModels().firstOrNull()
            ?: return@withContext "No local model installed yet. Open Models tab and import a LiteRT .task model (recommended: Gemma 3n E2B for Realme 13 5G)."

        mutex.withLock {
            if (inference == null || loadedModelPath != target.absolutePath) {
                releaseLocked()
                val options = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(target.absolutePath)
                    .setMaxTokens(512)
                    .build()
                inference = LlmInference.createFromOptions(context, options)
                loadedModelPath = target.absolutePath
            }
            scheduleIdleUnloadLocked()
            val systemPrompt =
                "You are AIRA, a sharp, calm, JARVIS-inspired Android personal assistant running offline on the user's Realme 13 5G. " +
                    "Reply in concise, spoken-friendly English (1-3 sentences)."
            val fullPrompt = "$systemPrompt\n\nUser: $prompt\nAIRA:"
            val raw = inference?.generateResponse(fullPrompt)?.trim().orEmpty()
            scheduleIdleUnloadLocked()
            if (raw.isEmpty()) "I didn't get a response from the local model. Try rephrasing." else raw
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
