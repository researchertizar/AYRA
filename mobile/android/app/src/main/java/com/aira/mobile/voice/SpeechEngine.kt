package com.aira.mobile.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Reactive Speech-to-Text (with live partial transcripts + normalized RMS levels)
 * and Text-to-Speech (with main-thread completion callback for hands-free Live Talk).
 */
class SpeechEngine(private val context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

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
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
            // Ignore cleanup failure
        }
        recognizer = null
    }

    fun listenOnce(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartial: (String) -> Unit = {},
        onRms: (Float) -> Unit = {},
        preferOffline: Boolean = true
    ) {
        stopSpeaking()
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onError("Speech recognition service not found. Check Google/Speech Services in Settings.")
            return
        }
        try {
            recognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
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
                    // Retry once online when offline speech pack isn't installed or unavailable.
                    if (preferOffline && error in setOf(2, 12, 13)) {
                        listenOnce(onResult, onError, onPartial, onRms, preferOffline = false)
                        return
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
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            sr.startListening(intent)
        } catch (exc: Exception) {
            onError("Voice error: ${exc.message ?: exc.javaClass.simpleName}")
        }
    }

    fun destroy() {
        cancelListening()
        pendingOnDone = null
        isSpeaking = false
        tts?.stop()
        tts?.shutdown()
        tts = null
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
            9 -> "Microphone permission denied."
            10 -> "Too many speech requests — wait a moment."
            12 -> "Offline English pack not installed — install it in Google Voice settings."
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
