package com.aira.mobile.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Speech-to-text (Android SpeechRecognizer with offline-first + automatic online retry)
 * and local TextToSpeech.
 */
class SpeechEngine(private val context: Context) {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(1.04f)
                ttsReady = true
            }
        }
    }

    fun speak(rawText: String) {
        if (!ttsReady) return
        val clean = sanitizeForSpeech(rawText)
        if (clean.isNotEmpty()) {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "aira_reply")
        }
    }

    fun stopSpeaking() {
        tts?.stop()
    }

    fun listenOnce(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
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
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onError(error: Int) {
                    // Retry once online when offline speech pack isn't installed or unavailable.
                    if (preferOffline && error in setOf(2, 12, 13)) {
                        listenOnce(onResult, onError, preferOffline = false)
                        return
                    }
                    onError(describeError(error))
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val top = matches?.firstOrNull()?.trim().orEmpty()
                    if (top.isNotEmpty()) onResult(top) else onError("No speech detected — tap Speak to try again.")
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            sr.startListening(intent)
        } catch (exc: Exception) {
            onError("Voice error: ${exc.message ?: exc.javaClass.simpleName}")
        }
    }

    fun destroy() {
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
            // Ignore cleanup failure
        }
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    companion object {
        private val MD_LINK_RE = Regex("\\[([^]]+)]\\([^)]+\\)")
        private val URL_RE = Regex("https?://\\S+")
        private val MARKUP_RE = Regex("[*_`#]+")

        fun describeError(code: Int): String = when (code) {
            1, 2 -> "Network issue during speech recognition."
            3 -> "Audio recording error — check mic access."
            4 -> "Speech server error — try again."
            5 -> "Speech client error — try again."
            6 -> "No speech heard — try speaking closer to the mic."
            7 -> "Didn't catch any words — try again."
            8 -> "Mic is busy right now — wait a moment and retry."
            9 -> "Microphone permission denied."
            10 -> "Too many speech requests — wait a moment."
            12 -> "Offline English pack not installed — install it in Google Voice settings."
            13 -> "Speech language pack unavailable."
            else -> "Speech error ($code) — try again."
        }

        fun sanitizeForSpeech(text: String): String {
            var clean = text
            clean = MD_LINK_RE.replace(clean, "$1")
            clean = URL_RE.replace(clean, "")
            clean = MARKUP_RE.replace(clean, "")
            return clean.replace(Regex("\\s+"), " ").trim().take(600)
        }
    }
}
