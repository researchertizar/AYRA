package com.aira.mobile

import android.content.Context
import com.aira.mobile.actions.AiraAccessibilityService
import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.actions.AndroidActionExecutor
import com.aira.mobile.actions.PermissionStore
import com.aira.mobile.brain.CloudFallbackClient
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import com.aira.mobile.brain.LocalLlmEngine
import com.aira.mobile.memory.AiraDatabase
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * Coordinates AIRA's 3-tier local-first engine:
 * - Tier 1: LocalIntentRouter + AndroidActionExecutor (<20 ms, 0 MB LLM RAM)
 * - Tier 2: Lazy-loaded on-device MediaPipe LiteRT LLM (90s idle auto-unload)
 * - Optional Tier 3: Opt-in CloudFallbackClient (OFF by default)
 */
class AiraOrchestrator(private val context: Context) {
    val permissions = PermissionStore(context)
    val database = AiraDatabase(context)
    val llm = LocalLlmEngine(context)
    private val executor = AndroidActionExecutor(context, permissions)

    suspend fun handlePrompt(rawPrompt: String): String {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return "Say or type a command."
        database.addMessage("user", prompt)

        val intent = LocalIntentRouter.route(prompt)
        val reply = when {
            intent is LocalIntent.InspectScreen -> handleVisionInspect(intent.question)
            intent != null -> executor.execute(intent)
            llm.installedModels().isNotEmpty() -> {
                try {
                    llm.generate(prompt)
                } catch (exc: Throwable) {
                    "Local model error: ${exc.message ?: exc.javaClass.simpleName}"
                }
            }
            permissions.isGranted(AiraPermission.CLOUD_FALLBACK) && permissions.cloudApiKey.isNotBlank() -> {
                try {
                    CloudFallbackClient.complete(
                        provider = permissions.cloudProvider,
                        apiKey = permissions.cloudApiKey,
                        model = permissions.cloudModel,
                        prompt = prompt
                    )
                } catch (exc: Throwable) {
                    "Cloud fallback failed: ${exc.message ?: exc.javaClass.simpleName}"
                }
            }
            else -> "No local model installed yet. Open the Models tab to import a LiteRT .task model (recommended: Gemma 3n E2B for your 8 GB Realme 13 5G). Everyday commands like flashlight, alarms, apps, and scrolling already work offline!"
        }
        database.addMessage("assistant", reply)
        return reply
    }

    private suspend fun handleVisionInspect(question: String): String {
        if (!permissions.isGranted(AiraPermission.VISION)) {
            return "Enable 'On-Demand Screen Vision' in Permissions first."
        }
        val svc = AiraAccessibilityService.instance
            ?: return "Turn on AIRA Screen Control in Android Accessibility settings (see Realme Setup tab)."
        val captured = suspendCancellableCoroutine<Triple<String?, Int, Int>> { cont ->
            svc.captureScreenJpegBase64 { b64, w, h ->
                if (cont.isActive) cont.resume(Triple(b64, w, h))
            }
        }
        val b64 = captured.first
            ?: return "Couldn't capture the screen right now. Check Accessibility settings and Android version."

        if (permissions.isGranted(AiraPermission.CLOUD_FALLBACK) && permissions.cloudApiKey.isNotBlank()) {
            return try {
                CloudFallbackClient.complete(
                    provider = permissions.cloudProvider,
                    apiKey = permissions.cloudApiKey,
                    model = permissions.cloudModel,
                    prompt = question.ifBlank { "Briefly describe what is on my screen." },
                    system = "You are AIRA. Describe clearly what is visible in this Android screenshot in 1-3 short spoken-friendly sentences.",
                    imageBase64 = b64
                )
            } catch (exc: Throwable) {
                "Screen vision failed: ${exc.message ?: exc.javaClass.simpleName}"
            }
        }
        return "Captured screen in memory (${captured.second}x${captured.third}). Enable optional Cloud Fallback with a vision model (e.g. gpt-4o-mini or gemini-2.5-flash) in Permissions to describe complex images, or use 'tap <label>' offline via Accessibility!"
    }

    fun installedModels(): List<File> = llm.installedModels()

    fun unloadLlm() = llm.unload()

    fun releaseOnMemoryPressure() = llm.releaseOnMemoryPressure()
}
