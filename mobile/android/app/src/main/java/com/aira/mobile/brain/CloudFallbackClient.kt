package com.aira.mobile.brain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional opt-in cloud fallback (OFF by default).
 * Uses stdlib HttpURLConnection over HTTPS with zero extra Gradle dependencies.
 */
object CloudFallbackClient {
    suspend fun complete(
        provider: String,
        apiKey: String,
        model: String,
        prompt: String,
        system: String = "You are AIRA, a sharp, concise JARVIS-inspired Android personal assistant.",
        imageBase64: String? = null
    ): String = withContext(Dispatchers.IO) {
        require(apiKey.isNotBlank()) { "Cloud API key is empty." }
        val cleanProvider = provider.trim().lowercase()
        if (cleanProvider == "gemini") {
            callGemini(apiKey.trim(), model.ifBlank { "gemini-2.5-flash" }, prompt, system, imageBase64)
        } else {
            callOpenRouter(apiKey.trim(), model.ifBlank { "openai/gpt-4o-mini" }, prompt, system, imageBase64)
        }
    }

    private fun callOpenRouter(
        apiKey: String,
        model: String,
        prompt: String,
        system: String,
        imageBase64: String?
    ): String {
        val url = URL("https://openrouter.ai/api/v1/chat/completions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-Title", "AIRA Mobile")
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
            .put("temperature", 0.3)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", userContent))
            )
            .toString()
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val raw = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        if (status !in 200..299) throw RuntimeException("OpenRouter HTTP $status")
        val root = JSONObject(raw)
        return root.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
            .trim()
    }

    private fun callGemini(
        apiKey: String,
        model: String,
        prompt: String,
        system: String,
        imageBase64: String?
    ): String {
        val cleanModel = model.removePrefix("models/")
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json")
        }
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (!imageBase64.isNullOrBlank()) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().put("mimeType", "image/jpeg").put("data", imageBase64)
                )
            )
        }
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .toString()
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val raw = (if (status in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        if (status !in 200..299) throw RuntimeException("Gemini HTTP $status")
        val root = JSONObject(raw)
        val candParts = root.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
        return candParts.getJSONObject(0).getString("text").trim()
    }
}
