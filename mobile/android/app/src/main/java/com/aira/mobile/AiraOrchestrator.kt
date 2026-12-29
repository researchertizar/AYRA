package com.aira.mobile

import android.content.Context
import com.aira.mobile.actions.ActionOutcome
import com.aira.mobile.actions.AiraAccessibilityService
import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.actions.AndroidActionExecutor
import com.aira.mobile.actions.PermissionStore
import com.aira.mobile.brain.AgentActionParser
import com.aira.mobile.brain.CloudFallbackClient
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import com.aira.mobile.brain.LocalLlmEngine
import com.aira.mobile.memory.AiraDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * Coordinates AIRA's 3-tier local-first agentic engine:
 * - Tier 1: LocalIntentRouter + AndroidActionExecutor (<20 ms, 0 MB LLM RAM)
 * - Tier 2: Lazy-loaded on-device MediaPipe LiteRT LLM with tool-calling & context memory
 * - Optional Tier 3: Opt-in CloudFallbackClient (OFF by default)
 */
class AiraOrchestrator(private val context: Context) {
    val permissions = PermissionStore(context)
    val database = AiraDatabase(context)
    val llm = LocalLlmEngine(context)
    val executor = AndroidActionExecutor(context, permissions, database)
    private val _messageVersion = MutableStateFlow(0L)
    val messageVersion: StateFlow<Long> = _messageVersion.asStateFlow()

    fun clearChatHistory() {
        database.clearMessages()
        _messageVersion.value = _messageVersion.value + 1L
    }

    suspend fun handlePrompt(rawPrompt: String): String = handlePromptDetailed(rawPrompt).reply

    suspend fun handlePromptDetailed(rawPrompt: String): ActionOutcome {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return ActionOutcome("Say or type a command.")
        database.addMessage("user", prompt)

        val intent = LocalIntentRouter.route(prompt)
        val outcome = when {
            intent is LocalIntent.InspectScreen -> handleVisionInspect(intent.question)
            intent != null -> executor.executeDetailed(intent)
            resolvePreferredModel() != null -> runAgenticLocalLlm(prompt)
            permissions.isGranted(AiraPermission.CLOUD_FALLBACK) && permissions.cloudApiKey.isNotBlank() ->
                runAgenticCloud(prompt)
            else -> ActionOutcome(
                reply = "Quick actions like flashlight, calls, WhatsApp, timers, Wi-Fi, camera, and reading your screen work right now. For open chat, grab SmolLM (159 MB) or Qwen2.5 1.5B in the Models tab!",
                badge = "NO LLM"
            )
        }
        database.addMessage("assistant", outcome.reply, outcome.badge)
        _messageVersion.value = _messageVersion.value + 1L
        return outcome
    }

    private suspend fun runAgenticLocalLlm(prompt: String): ActionOutcome {
        val target = resolvePreferredModel()
            ?: return ActionOutcome("No local model installed.", "NO LLM")
        return try {
            val raw = llm.generate(
                prompt = prompt,
                modelFile = target,
                systemPrompt = AgentActionParser.SYSTEM_TOOL_PROMPT,
                contextSnippet = buildContextSnippet()
            )
            applyAgentParsedResponse(raw, defaultBadge = "LOCAL AI")
        } catch (exc: Throwable) {
            ActionOutcome("Local model error: ${exc.message ?: exc.javaClass.simpleName}", "ERROR")
        }
    }

    private suspend fun runAgenticCloud(prompt: String): ActionOutcome {
        return try {
            val ctx = buildContextSnippet()
            val fullPrompt = if (ctx.isNotBlank()) "$ctx\n\nUser: $prompt" else prompt
            val raw = CloudFallbackClient.complete(
                provider = permissions.cloudProvider,
                apiKey = permissions.cloudApiKey,
                model = permissions.cloudModel,
                prompt = fullPrompt,
                system = AgentActionParser.SYSTEM_TOOL_PROMPT
            )
            applyAgentParsedResponse(raw, defaultBadge = "CLOUD AI")
        } catch (exc: Throwable) {
            ActionOutcome("Cloud fallback failed: ${exc.message ?: exc.javaClass.simpleName}", "ERROR")
        }
    }

    private fun applyAgentParsedResponse(raw: String, defaultBadge: String): ActionOutcome {
        val parsed = AgentActionParser.parse(raw)
        val action = parsed.action
        if (action != null && action !is LocalIntent.InspectScreen) {
            val exec = executor.executeDetailed(action)
            val reply = when {
                parsed.spokenReply.isNotBlank() -> "${exec.reply} ${parsed.spokenReply}".trim()
                else -> exec.reply
            }
            return ActionOutcome(reply, exec.badge ?: defaultBadge)
        }
        val cleanReply = parsed.spokenReply.ifBlank { "Done." }
        return ActionOutcome(cleanReply, defaultBadge)
    }

    private fun buildContextSnippet(): String {
        val notes = database.listMemoryNotes(6)
        val history = database.recentMessages(6)
            .dropLast(1) // exclude the user prompt we just inserted
            .takeLast(5)
        return buildString {
            if (notes.isNotEmpty()) {
                append("User notes:\n")
                notes.forEach { append("- ").append(it).append('\n') }
            }
            if (history.isNotEmpty()) {
                append("Recent chat:\n")
                history.forEach { entry ->
                    val role = if (entry.role == "user") "User" else "AIRA"
                    append(role).append(": ").append(entry.text.take(140)).append('\n')
                }
            }
        }.trim()
    }

    private suspend fun handleVisionInspect(question: String): ActionOutcome {
        if (!permissions.isGranted(AiraPermission.VISION)) {
            return ActionOutcome("Enable 'On-Demand Screen Reading' in the System tab first.", "LOCKED")
        }
        val svc = AiraAccessibilityService.instance
            ?: return ActionOutcome("Turn on AIRA Screen Control in Android Accessibility settings (System tab).", "SETUP")

        val snapshot = svc.captureUiSnapshot()
        val uiText = snapshot?.toCompactPromptText().orEmpty()

        // Optional Cloud Multimodal path when explicitly enabled
        if (permissions.isGranted(AiraPermission.CLOUD_FALLBACK) && permissions.cloudApiKey.isNotBlank()) {
            val captured = suspendCancellableCoroutine<Triple<String?, Int, Int>> { cont ->
                svc.captureScreenJpegBase64 { b64, w, h ->
                    if (cont.isActive) cont.resume(Triple(b64, w, h))
                }
            }
            val b64 = captured.first
            if (b64 != null) {
                val cloudOutcome: ActionOutcome? = try {
                    val promptText = buildString {
                        append(question.ifBlank { "Briefly describe what is on my screen." })
                        if (uiText.isNotBlank()) {
                            append("\n\nDetected UI text:\n").append(uiText)
                        }
                    }
                    val answer = CloudFallbackClient.complete(
                        provider = permissions.cloudProvider,
                        apiKey = permissions.cloudApiKey,
                        model = permissions.cloudModel,
                        prompt = promptText,
                        system = "You are AIRA. Describe clearly what is visible on this Android screen in 1-3 short spoken-friendly sentences.",
                        imageBase64 = b64
                    )
                    ActionOutcome(answer, "VISION AI")
                } catch (_: Throwable) {
                    null
                }
                if (cloudOutcome != null) return cloudOutcome
            }
        }

        // 100% Offline Screen Intelligence via Accessibility UI Tree
        if (snapshot == null) {
            return ActionOutcome("Couldn't read the active screen right now. Try switching to another app.", "SCREEN")
        }

        val preferred = resolvePreferredModel()
        if (preferred != null && uiText.isNotBlank()) {
            return try {
                val raw = llm.generate(
                    prompt = "${question.ifBlank { "Summarize what is on my screen." }}\n\n$uiText",
                    modelFile = preferred,
                    systemPrompt = "You are AIRA. Summarize what is currently on the user's Android screen in 1-3 concise, natural spoken sentences based only on the UI text provided."
                )
                val clean = AgentActionParser.parse(raw).spokenReply.ifBlank { snapshot.toSpokenSummary() }
                ActionOutcome(clean, "SCREEN · ${snapshot.appLabel.take(10).uppercase()}")
            } catch (_: Throwable) {
                ActionOutcome(snapshot.toSpokenSummary(), "SCREEN READ")
            }
        }

        return ActionOutcome(
            reply = snapshot.toSpokenSummary(),
            badge = "SCREEN · ${snapshot.appLabel.take(10).uppercase()}"
        )
    }

    fun resolvePreferredModel(): File? {
        val models = installedModels()
        if (models.isEmpty()) return null
        val selected = permissions.selectedModelFile
        if (selected.isNotBlank()) {
            models.firstOrNull { it.name == selected }?.let { return it }
        }
        return models.first()
    }

    fun installedModels(): List<File> = llm.installedModels()

    fun activeBrainLabel(): String {
        val model = resolvePreferredModel()
        return when {
            model != null -> model.nameWithoutExtension.substringBefore("_multi-prefill").take(18)
            permissions.isGranted(AiraPermission.CLOUD_FALLBACK) && permissions.cloudApiKey.isNotBlank() -> "Cloud AI"
            else -> "Instant Engine"
        }
    }

    fun unloadLlm() = llm.unload()

    fun releaseOnMemoryPressure() = llm.releaseOnMemoryPressure()

    fun destroy() {
        executor.release()
        llm.unload()
    }
}
