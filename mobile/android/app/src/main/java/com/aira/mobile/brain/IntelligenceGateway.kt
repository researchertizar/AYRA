package com.aira.mobile.brain

import com.aira.mobile.memory.MemoryAndLearningEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Provider-Independent Free-Only Cloud Intelligence Gateway (Spec §7.1).
 *
 * Supports:
 * - GroqCloud (`groq`: ultra-fast free structured tool calling, e.g. `llama-3.3-70b-versatile`)
 * - OpenRouter (`openrouter`: strictly locked to `:free` model variants when `freeOnly = true`)
 * - Google Gemini (`gemini`: e.g. `gemini-2.5-flash`)
 *
 * Enforces:
 * - Free-only route verification (never falls back to paid OpenRouter routes when `freeOnly = true`)
 * - Privacy egress scrubbing (`MemoryAndLearningEngine.scrubPromptForCloudEgress`)
 * - Single transient retry on HTTP 429 / 503 respecting `Retry-After`.
 */
object IntelligenceGateway {

    val DEFAULT_FREE_MODELS = mapOf(
        "groq" to "llama-3.3-70b-versatile",
        "openrouter" to "meta-llama/llama-3.3-70b-instruct:free",
        "gemini" to "gemini-2.5-flash"
    )

    private val APPROVED_GROQ_FREE_MODELS = setOf(
        "llama-3.3-70b-versatile",
        "llama-3.1-8b-instant",
        "gemma2-9b-it",
        "qwen/qwen3-32b",
        "deepseek-r1-distill-llama-70b"
    )

    fun resolveSafeModelId(provider: String, requestedModel: String, freeOnly: Boolean): String {
        val cleanProvider = provider.trim().lowercase(Locale.US)
        val trimmed = requestedModel.trim()
        return when (cleanProvider) {
            "groq" -> {
                val candidate = if (trimmed.isEmpty() || trimmed.contains("gpt-") || trimmed.startsWith("gemini")) {
                    DEFAULT_FREE_MODELS.getValue("groq")
                } else trimmed
                if (freeOnly && candidate !in APPROVED_GROQ_FREE_MODELS) {
                    DEFAULT_FREE_MODELS.getValue("groq")
                } else candidate
            }
            "gemini" -> {
                if (trimmed.isEmpty() || trimmed.contains("/")) {
                    DEFAULT_FREE_MODELS.getValue("gemini")
                } else trimmed
            }
            else -> {
                // OpenRouter: enforce `:free` suffix whenever freeOnly == true!
                if (!freeOnly) {
                    trimmed.ifEmpty { DEFAULT_FREE_MODELS.getValue("openrouter") }
                } else {
                    when {
                        trimmed.endsWith(":free", ignoreCase = true) -> trimmed
                        trimmed.isEmpty() || trimmed == "openai/gpt-4o-mini" || !trimmed.contains("/") ->
                            DEFAULT_FREE_MODELS.getValue("openrouter")
                        else -> "$trimmed:free"
                    }
                }
            }
        }
    }

    fun isRouteFreeEligible(provider: String, modelId: String, freeOnly: Boolean): Boolean {
        if (!freeOnly) return true
        return when (provider.trim().lowercase(Locale.US)) {
            "openrouter" -> modelId.trim().endsWith(":free", ignoreCase = true)
            "groq" -> modelId.trim() in APPROVED_GROQ_FREE_MODELS
            "gemini" -> modelId.trim().contains("flash", ignoreCase = true) || modelId.trim().contains("pro", ignoreCase = true)
            else -> false
        }
    }

    suspend fun propose(
        provider: String,
        apiKey: String,
        requestedModel: String,
        freeOnly: Boolean,
        prompt: String,
        system: String,
        imageBase64: String? = null
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Cloud API key is empty." }
        val cleanProvider = provider.trim().lowercase(Locale.US)
        val safeModel = resolveSafeModelId(cleanProvider, requestedModel, freeOnly)
        if (!isRouteFreeEligible(cleanProvider, safeModel, freeOnly)) {
            throw SecurityException("Blocked non-free cloud route '$safeModel' under Free-Only policy.")
        }

        val scrubbedPrompt = MemoryAndLearningEngine.scrubPromptForCloudEgress(prompt)

        var lastError: Throwable? = null
        for (attempt in 0..1) {
            try {
                return@withContext when (cleanProvider) {
                    "groq" -> callOpenAiCompatibleHttps(
                        endpoint = "https://api.groq.com/openai/v1/chat/completions",
                        providerLabel = "Groq",
                        apiKey = apiKey.trim(),
                        model = safeModel,
                        prompt = scrubbedPrompt,
                        system = system,
                        imageBase64 = null
                    )
                    "gemini" -> CloudFallbackClient.complete(
                        provider = "gemini",
                        apiKey = apiKey.trim(),
                        model = safeModel,
                        prompt = scrubbedPrompt,
                        system = system,
                        imageBase64 = imageBase64
                    )
                    else -> callOpenAiCompatibleHttps(
                        endpoint = "https://openrouter.ai/api/v1/chat/completions",
                        providerLabel = "OpenRouter",
                        apiKey = apiKey.trim(),
                        model = safeModel,
                        prompt = scrubbedPrompt,
                        system = system,
                        imageBase64 = imageBase64
                    )
                }
            } catch (exc: TransientHttpException) {
                lastError = exc
                if (attempt == 0) {
                    delay(exc.retryAfterMs.coerceIn(400L, 2_500L))
                }
            } catch (exc: Throwable) {
                throw exc
            }
        }
        throw (lastError ?: IllegalStateException("Cloud request failed"))
    }

    private class TransientHttpException(message: String, val retryAfterMs: Long) : RuntimeException(message)

    private fun callOpenAiCompatibleHttps(
        endpoint: String,
        providerLabel: String,
        apiKey: String,
        model: String,
        prompt: String,
        system: String,
        imageBase64: String?
    ): String {
        val url = URL(endpoint)
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw SecurityException("Insecure cloud endpoint blocked.")
        }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 28_000
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "AYRA-Mobile/5.0")
            if (providerLabel == "OpenRouter") {
                setRequestProperty("X-Title", "AYRA Personal Assistant")
            }
        }

        val userContent: Any = if (!imageBase64.isNullOrBlank()) {
            JSONArray()
                .put(JSONObject().put("type", "text").put("text", prompt))
                .put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$imageBase64"))
                )
        } else {
            prompt
        }

        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("max_tokens", 500)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
            .toString()

        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val retryHeader = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
        val raw = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (status in setOf(429, 502, 503, 504)) {
            throw TransientHttpException("$providerLabel HTTP $status (rate limit / busy)", (retryHeader ?: 1L) * 1000L)
        }
        if (status !in 200..299) {
            throw RuntimeException("$providerLabel HTTP $status")
        }
        val root = JSONObject(raw)
        return root.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
            .trim()
    }
}
