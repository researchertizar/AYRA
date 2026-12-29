package com.aira.mobile

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.aira.mobile.actions.ActionOutcome
import com.aira.mobile.actions.AiraAccessibilityService
import com.aira.mobile.actions.AiraPermission
import com.aira.mobile.actions.AndroidActionExecutor
import com.aira.mobile.actions.PermissionStore
import com.aira.mobile.brain.AgentActionParser
import com.aira.mobile.brain.CloudFallbackClient
import com.aira.mobile.brain.ConversationContextSnapshot
import com.aira.mobile.brain.ConversationContextTracker
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import com.aira.mobile.brain.LocalLlmEngine
import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.memory.AiraDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Coordinates AIRA's 3-tier local-first agentic engine:
 * - Tier 1: LocalIntentRouter + AndroidActionExecutor (<20 ms, 0 MB LLM RAM)
 * - Tier 2: Lazy-loaded on-device MediaPipe LiteRT LLM (GPU -> CPU fallback, ChatML)
 * - Optional Tier 3: Opt-in CloudFallbackClient (OFF by default)
 * All executions and engine errors are logged to AiraLogger and action_history.
 */
class AiraOrchestrator(
    private val context: Context,
    val logger: AiraLogger = AiraLogger(File(context.filesDir, "logs"))
) {
    val permissions = PermissionStore(context)
    val database = AiraDatabase(context)
    val llm = LocalLlmEngine(context, logger).apply {
        preferredBackend = permissions.preferredLlmBackend
    }
    val executor = AndroidActionExecutor(context, permissions, database)
    val contextTracker = ConversationContextTracker()
    private val _messageVersion = MutableStateFlow(0L)
    val messageVersion: StateFlow<Long> = _messageVersion.asStateFlow()

    fun currentContextSnapshot(): ConversationContextSnapshot =
        contextTracker.snapshot(
            creatorName = permissions.userName,
            hardwareTorchOn = executor.isTorchOn
        )

    fun clearChatHistory() {
        database.clearMessages()
        contextTracker.reset()
        _messageVersion.value = _messageVersion.value + 1L
        logger.i("CHAT", "Cleared chat history")
    }

    suspend fun handlePrompt(rawPrompt: String): String = handlePromptDetailed(rawPrompt).reply

    suspend fun handlePromptDetailed(rawPrompt: String): ActionOutcome {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return ActionOutcome("Say or type a command.")
        val startedAt = System.currentTimeMillis()
        logger.i("CHAT", "User: \"${prompt.take(120)}\"")
        database.addMessage("user", prompt)

        val ctxSnap = currentContextSnapshot()
        val intent = LocalIntentRouter.route(prompt, ctxSnap)
        val outcome = when {
            intent is LocalIntent.InspectScreen -> {
                val res = handleVisionInspect(intent.question)
                contextTracker.recordExecuted(intent)
                database.recordAction("inspect_screen", prompt, res.reply, res.badge ?: "SCREEN")
                res
            }
            intent != null -> {
                val res = executor.executeDetailed(intent)
                contextTracker.recordExecuted(intent)
                val toolName = intent.javaClass.simpleName
                database.recordAction(toolName, prompt, res.reply, res.badge ?: "DONE")
                logger.i("ACTION", "$toolName -> [${res.badge ?: "DONE"}] ${res.reply.take(100)}")
                res
            }
            resolvePreferredModel() != null -> runAgenticLocalLlm(prompt)
            permissions.isGranted(AiraPermission.CLOUD_FALLBACK) && permissions.cloudApiKey.isNotBlank() ->
                runAgenticCloud(prompt)
            else -> smartNoLlmConversation(prompt)
        }

        val elapsed = System.currentTimeMillis() - startedAt
        logger.i("CHAT", "Reply (${elapsed}ms, ${outcome.badge ?: "OK"}): ${outcome.reply.take(120)}")
        database.addMessage("assistant", outcome.reply, outcome.badge)
        _messageVersion.value = _messageVersion.value + 1L
        return outcome
    }

    private fun smartNoLlmConversation(prompt: String): ActionOutcome {
        val low = prompt.lowercase(Locale.US).trimEnd('.', '!', '?').trim()
        return when {
            low.matches(Regex("^(?:hi+|hello+|hey+|yo+|good\\s+(?:morning|afternoon|evening)|hey\\s+(?:aira|ayra)|aira+|ayra+)$")) ->
                ActionOutcome("Hey! I'm listening. Need me to turn something on, check your screen, or open an app?", "READY")
            low.contains("how are you") || low.contains("how's it going") || low.contains("you there") ->
                ActionOutcome("Always here and ready. Everything on your device is running smoothly.", "ONLINE")
            low.contains("who are you") || low.contains("your name") ->
                ActionOutcome("I'm AIRA, your personal on-device assistant on Android.", "AIRA")
            low.contains("what did i") && (low.contains("ask") || low.contains("say")) -> {
                val prev = database.recentMessages(6).dropLast(1).lastOrNull { it.role == "user" }
                if (prev != null) ActionOutcome("Earlier you said: \"${prev.text}\".", "MEMORY")
                else ActionOutcome("That's the first thing you've asked me in this chat.", "MEMORY")
            }
            low.contains("thank") ->
                ActionOutcome("Anytime. Just call me when you need me.", "READY")
            else -> ActionOutcome(
                reply = "Quick actions, screen reading, alarms, calls, and WhatsApp work instantly right now. For full open-ended chat offline, download SmolLM (159 MB) or Qwen2.5 1.5B in the Brain tab.",
                badge = "NO LLM"
            )
        }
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
            applyAgentParsedResponse(prompt, raw, defaultBadge = llm.activeBackend)
        } catch (exc: Throwable) {
            logger.e("LLM", "Local inference failed for ${target.name}", exc)
            ActionOutcome(AiraLogger.sanitizeEngineError(exc), "ERROR")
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
            applyAgentParsedResponse(prompt, raw, defaultBadge = "CLOUD AI")
        } catch (exc: Throwable) {
            logger.e("CLOUD", "Cloud fallback failed", exc)
            ActionOutcome("Cloud fallback failed: ${AiraLogger.sanitizeEngineError(exc)}", "ERROR")
        }
    }

    private fun applyAgentParsedResponse(triggerPrompt: String, raw: String, defaultBadge: String): ActionOutcome {
        val parsed = AgentActionParser.parse(raw)
        val action = parsed.action
        if (action != null && action !is LocalIntent.InspectScreen) {
            val exec = executor.executeDetailed(action)
            contextTracker.recordExecuted(action)
            val toolName = action.javaClass.simpleName
            database.recordAction("ai:$toolName", triggerPrompt, exec.reply, exec.badge ?: defaultBadge)
            logger.i("ACTION", "AI invoked $toolName -> ${exec.reply.take(100)}")
            val reply = when {
                parsed.spokenReply.isNotBlank() -> "${exec.reply} ${parsed.spokenReply}".trim()
                else -> exec.reply
            }
            return ActionOutcome(
                reply = reply,
                badge = exec.badge ?: defaultBadge,
                launchesExternalUi = exec.launchesExternalUi
            )
        }
        val cleanReply = parsed.spokenReply.ifBlank { "Done." }
        return ActionOutcome(cleanReply, defaultBadge)
    }

    private fun buildContextSnippet(): String {
        val nowStr = SimpleDateFormat("EEE, MMM d, h:mm a", Locale.getDefault()).format(Date())
        val batteryIntent = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) { null }
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val online = isOnline()

        val notes = database.listMemoryNotes(6)
        val history = database.recentMessages(8)
            .dropLast(1)
            .takeLast(6)
        return buildString {
            append("Context: $nowStr")
            if (batteryPct >= 0) append(" | Battery: $batteryPct%")
            append(" | Network: ${if (online) "Online" else "Offline"}\n")
            if (notes.isNotEmpty()) {
                append("User notes:\n")
                notes.forEach { append("- ").append(it).append('\n') }
            }
            if (history.isNotEmpty()) {
                append("Recent conversation:\n")
                history.forEach { entry ->
                    val role = if (entry.role == "user") "User" else "AIRA"
                    append(role).append(": ").append(entry.text.take(160)).append('\n')
                }
            }
        }.trim()
    }

    fun isOnline(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun handleVisionInspect(question: String): ActionOutcome {
        if (!permissions.isGranted(AiraPermission.VISION)) {
            return ActionOutcome("Enable 'On-Demand Screen Reading' in the Control tab first.", "LOCKED")
        }
        val svc = AiraAccessibilityService.instance
            ?: return ActionOutcome("Turn on AIRA Screen Control in Android Accessibility settings (Control tab).", "SETUP")

        val snapshot = svc.captureUiSnapshot()
        val uiText = snapshot?.toCompactPromptText().orEmpty()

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
                } catch (exc: Throwable) {
                    logger.w("VISION", "Cloud vision failed, using offline UI tree", exc)
                    null
                }
                if (cloudOutcome != null) return cloudOutcome
            }
        }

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
            } catch (exc: Throwable) {
                logger.w("VISION", "Local LLM screen summary failed, falling back to direct UI summary", exc)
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

    fun unloadLlm() {
        llm.unload()
        logger.i("LLM", "Manual RAM unload requested")
    }

    fun releaseOnMemoryPressure() {
        llm.releaseOnMemoryPressure()
        logger.w("LLM", "Released model due to TRIM_MEMORY pressure")
    }

    fun destroy() {
        executor.release()
        llm.unload()
    }
}
