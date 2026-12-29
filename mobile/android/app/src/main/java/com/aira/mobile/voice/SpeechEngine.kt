package com.aira.mobile.voice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Bulletproof Speech-to-Text + Text-to-Speech engine tuned for Android 14–16 & Realme UI / ColorOS:
 * - Excludes AIRA's own stub AiraRecognitionService when resolving system RecognitionService
 * - Defaults to online-capable mode (`preferOffline = false`) to avoid ColorOS Error 9
 * - Retries with system default recognizer if explicit component binding fails
 * - Automatically falls back to Android's foreground RecognizerIntent Activity sheet when
 *   ColorOS blocks background RecognitionService IPC with ERROR_INSUFFICIENT_PERMISSIONS (9)
 */
class SpeechEngine(context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostContext: Context = context
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

    /** Hooked by MainActivity / AssistHudActivity for seamless foreground voice fallback on Error 9. */
    var systemRecognizerLauncher: ((Intent) -> Unit)? = null

    @Volatile
    var isSpeaking: Boolean = false
        private set

    @Volatile
    private var pendingOnDone: (() -> Unit)? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.04f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking = true
                    }

                    override fun onDone(utteranceId: String?) {
                        isSpeaking = false
                        val cb = pendingOnDone
                        pendingOnDone = null
                        if (cb != null) mainHandler.post { cb() }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isSpeaking = false
                        val cb = pendingOnDone
                        pendingOnDone = null
                        if (cb != null) mainHandler.post { cb() }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        isSpeaking = false
                        val cb = pendingOnDone
                        pendingOnDone = null
                        if (cb != null) mainHandler.post { cb() }
                    }
                })
                ttsReady = true
            }
        }
    }

    fun attachContext(ctx: Context) {
        hostContext = ctx
    }

    fun speak(rawText: String, onDone: (() -> Unit)? = null) {
        val clean = sanitizeForSpeech(rawText)
        if (!ttsReady || clean.isEmpty()) {
            onDone?.let { mainHandler.post { it() } }
            return
        }
        pendingOnDone = onDone
        isSpeaking = true
        val res = tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        if (res != TextToSpeech.SUCCESS) {
            isSpeaking = false
            pendingOnDone = null
            onDone?.let { mainHandler.post { it() } }
        }
    }

    fun stopSpeaking() {
        pendingOnDone = null
        isSpeaking = false
        tts?.stop()
    }

    fun cancelListening() {
        mainHandler.post {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
                // Ignore cleanup failure
            }
            recognizer = null
        }
    }

    fun buildRecognizerIntent(preferOffline: Boolean = false): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "AIRA is listening…")
            if (preferOffline) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

    fun listenOnce(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartial: (String) -> Unit = {},
        onRms: (Float) -> Unit = {},
        preferOffline: Boolean = false
    ) {
        mainHandler.post {
            startListeningInternal(
                onResult = onResult,
                onError = onError,
                onPartial = onPartial,
                onRms = onRms,
                preferOffline = preferOffline,
                useExplicitComponent = true,
                allowActivityFallback = true
            )
        }
    }

    private fun startListeningInternal(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartial: (String) -> Unit,
        onRms: (Float) -> Unit,
        preferOffline: Boolean,
        useExplicitComponent: Boolean,
        allowActivityFallback: Boolean
    ) {
        stopSpeaking()
        val ctx = hostContext
        val hasMic = ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            onError("Grant Microphone permission to AIRA first.")
            return
        }

        val explicitComp = if (useExplicitComponent) resolveExternalRecognizer(ctx) else null
        if (!SpeechRecognizer.isRecognitionAvailable(ctx) && explicitComp == null) {
            val launcher = systemRecognizerLauncher
            if (allowActivityFallback && launcher != null) {
                launcher(buildRecognizerIntent(preferOffline = false))
            } else {
                onError("No speech recognition engine found. Install 'Speech Recognition & Synthesis from Google'.")
            }
            return
        }

        try {
            recognizer?.destroy()
            val sr = if (explicitComp != null) {
                SpeechRecognizer.createSpeechRecognizer(ctx, explicitComp)
            } else {
                SpeechRecognizer.createSpeechRecognizer(ctx)
            }
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) {
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    onRms(normalized)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    onRms(0f)
                }

                override fun onError(error: Int) {
                    onRms(0f)
                    // Step 1: retry with default system recognizer if explicit binding hit a transient/IPC error.
                    if (useExplicitComponent && error in setOf(5, 9, 10, 12, 13)) {
                        startListeningInternal(
                            onResult = onResult,
                            onError = onError,
                            onPartial = onPartial,
                            onRms = onRms,
                            preferOffline = false,
                            useExplicitComponent = false,
                            allowActivityFallback = allowActivityFallback
                        )
                        return
                    }
                    // Step 2: ColorOS/Realme blocks background IPC with Error 9 even when AIRA has RECORD_AUDIO.
                    // Seamlessly fall back to the foreground RecognizerIntent Activity sheet when available.
                    if (error == 9 && allowActivityFallback) {
                        val launcher = systemRecognizerLauncher
                        if (launcher != null) {
                            try {
                                launcher(buildRecognizerIntent(preferOffline = false))
                                return
                            } catch (_: Exception) {
                                // Fall through to actionable error message
                            }
                        }
                    }
                    onError(describeError(error))
                }

                override fun onResults(results: Bundle?) {
                    onRms(0f)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val top = matches?.firstOrNull()?.trim().orEmpty()
                    if (top.isNotEmpty()) onResult(top) else onError("No speech detected — tap the orb to try again.")
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) onPartial(text)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            sr.startListening(buildRecognizerIntent(preferOffline = preferOffline))
        } catch (exc: Exception) {
            if (allowActivityFallback) {
                val launcher = systemRecognizerLauncher
                if (launcher != null) {
                    try {
                        launcher(buildRecognizerIntent(preferOffline = false))
                        return
                    } catch (_: Exception) {
                        // Fall through
                    }
                }
            }
            onError("Voice error: ${exc.message ?: exc.javaClass.simpleName}")
        }
    }

    private fun resolveExternalRecognizer(ctx: Context): ComponentName? {
        return try {
            val services = ctx.packageManager.queryIntentServices(
                Intent("android.speech.RecognitionService"),
                0
            )
            val external = services
                .map { it.serviceInfo }
                .filter { it.packageName != ctx.packageName }
            val preferred = external.firstOrNull { it.packageName == "com.google.android.tts" }
                ?: external.firstOrNull { it.packageName == "com.google.android.googlequicksearchbox" }
                ?: external.firstOrNull()
            preferred?.let { ComponentName(it.packageName, it.name) }
        } catch (_: Exception) {
            null
        }
    }

    fun destroy() {
        cancelListening()
        pendingOnDone = null
        isSpeaking = false
        tts?.stop()
        tts?.shutdown()
        tts = null
        systemRecognizerLauncher = null
    }

    companion object {
        private const val UTTERANCE_ID = "aira_reply"
        private val THINK_BLOCK_RE = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
        private val ACTION_BLOCK_RE = Regex("<action>[\\s\\S]*?</action>", RegexOption.IGNORE_CASE)
        private val MD_LINK_RE = Regex("\\[([^]]+)]\\([^)]+\\)")
        private val URL_RE = Regex("https?://\\S+")
        private val MARKUP_RE = Regex("[*_`#]+")

        fun describeError(code: Int): String = when (code) {
            1, 2 -> "Network issue during speech recognition."
            3 -> "Audio recording error — check mic access."
            4 -> "Speech server error — try again."
            5 -> "Speech client error — try again."
            6 -> "No speech heard — speak closer to the mic."
            7 -> "Didn't catch any words — try again."
            8 -> "Mic is busy right now — wait a moment and retry."
            9 -> "Google Speech Services blocked mic IPC — enable Microphone for 'Speech Recognition & Synthesis from Google' in Control tab."
            10 -> "Too many speech requests — wait a moment."
            12 -> "Offline English pack not installed — using online mode."
            13 -> "Speech language pack unavailable."
            else -> "Speech error ($code) — try again."
        }

        fun sanitizeForSpeech(text: String): String {
            var clean = THINK_BLOCK_RE.replace(text, " ")
            clean = ACTION_BLOCK_RE.replace(clean, " ")
            clean = MD_LINK_RE.replace(clean, "$1")
            clean = URL_RE.replace(clean, "")
            clean = MARKUP_RE.replace(clean, "")
            return clean.replace(Regex("\\s+"), " ").trim().take(600)
        }
    }
}
