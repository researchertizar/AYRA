package com.aira.mobile.voice

import android.Manifest
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Hybrid Offline/Online Speech-to-Text + Text-to-Speech engine tuned for Android 14–16 & Realme UI:
 * - Synchronously acquires the mic through AiraRuntime.audioArbitrator so WakeWordService's
 *   AudioRecord is 100% released before STT starts (eliminating ERROR_RECOGNIZER_BUSY / Error 8).
 * - Automatically uses 100% offline Vosk STT when offline, screen-locked, OR when Google
 *   SpeechRecognizer fails with Error 8 (Busy), Error 9 (IPC blocked), or Error 1/2 (Network).
 */
class SpeechEngine(context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appContext = context.applicationContext
    private val logger = AiraRuntime.logger(appContext)
    private val offlineSpeech = AiraRuntime.offlineSpeech(appContext)
    private var hostContext: Context = context
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var listenJob: Job? = null

    /** Hooked by MainActivity / AssistHudActivity for foreground fallback when Vosk is not installed yet. */
    var systemRecognizerLauncher: ((Intent) -> Unit)? = null

    @Volatile
    var isSpeaking: Boolean = false
        private set

    @Volatile
    private var pendingOnDone: (() -> Unit)? = null

    init {
        tts = TextToSpeech(appContext) { status ->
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
                logger.i("TTS", "Android TextToSpeech ready")
            } else {
                logger.w("TTS", "TextToSpeech init failed (status=$status)")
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
        listenJob?.cancel()
        listenJob = null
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
        stopSpeaking()
        listenJob?.cancel()
        listenJob = scope.launch {
            val ctx = hostContext
            val hasMic = ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                logger.w("AUDIO", "listenOnce denied: RECORD_AUDIO not granted")
                onError("Grant Microphone permission to AIRA first.")
                return@launch
            }

            // Wait synchronously until WakeWordService has 100% closed its AudioRecord!
            val released = AiraRuntime.audioArbitrator.acquireForForegroundCommand(timeoutMs = 800L)
            logger.i("AUDIO", "Mic handoff acquired (wakeReleased=$released)")
            // Give Android AudioFlinger / Google binder a brief settle window after releasing previous client
            destroyRecognizerNow()
            delay(95L)

            val shouldPreferOffline = preferOffline || !isInternetAvailable() || isDeviceLocked()
            if (shouldPreferOffline && offlineSpeech.isReady) {
                runOfflineFallback(onResult, onError, onPartial, onRms)
                return@launch
            }

            startOnlineListening(
                onResult = onResult,
                onError = onError,
                onPartial = onPartial,
                onRms = onRms,
                useExplicitComponent = true,
                allowActivityFallback = true
            )
        }
    }

    private fun destroyRecognizerNow() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    private fun runOfflineFallback(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartial: (String) -> Unit,
        onRms: (Float) -> Unit
    ) {
        listenJob = scope.launch {
            val res = offlineSpeech.listenCommandOffline(
                maxDurationMs = 7_500L,
                silenceTimeoutMs = 1_300L,
                onPartial = { txt -> mainHandler.post { onPartial(txt) } },
                onRms = { lvl -> mainHandler.post { onRms(lvl) } }
            )
            res.onSuccess { text ->
                onResult(text)
            }.onFailure { err ->
                onError(err.message ?: "No speech detected — tap the orb to try again.")
            }
        }
    }

    private fun startOnlineListening(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartial: (String) -> Unit,
        onRms: (Float) -> Unit,
        useExplicitComponent: Boolean,
        allowActivityFallback: Boolean
    ) {
        val ctx = hostContext
        val explicitComp = if (useExplicitComponent) resolveExternalRecognizer(ctx) else null
        if (!SpeechRecognizer.isRecognitionAvailable(ctx) && explicitComp == null) {
            if (offlineSpeech.isReady) {
                logger.i("AUDIO", "No system SpeechRecognizer — switching to offline Vosk")
                runOfflineFallback(onResult, onError, onPartial, onRms)
                return
            }
            val launcher = systemRecognizerLauncher
            if (allowActivityFallback && launcher != null) {
                launcher(buildRecognizerIntent(preferOffline = false))
            } else {
                onError("No speech engine ready yet. Enable Offline Voice Pack in Control tab.")
            }
            return
        }

        try {
            destroyRecognizerNow()
            val sr = if (explicitComp != null) {
                SpeechRecognizer.createSpeechRecognizer(ctx, explicitComp)
            } else {
                SpeechRecognizer.createSpeechRecognizer(ctx)
            }
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    logger.i("AUDIO", "SpeechRecognizer ready")
                }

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
                    logger.w("AUDIO", "SpeechRecognizer error=$error (explicit=$useExplicitComponent)")
                    // Step 1: retry with default system recognizer if explicit binding hit a transient/IPC error.
                    if (useExplicitComponent && error in setOf(5, 8, 9, 10, 12, 13)) {
                        mainHandler.postDelayed({
                            startOnlineListening(
                                onResult = onResult,
                                onError = onError,
                                onPartial = onPartial,
                                onRms = onRms,
                                useExplicitComponent = false,
                                allowActivityFallback = allowActivityFallback
                            )
                        }, 120L)
                        return
                    }
                    // Step 2: Seamlessly fall back to 100% offline Vosk STT on Busy (8), IPC blocked (9), or Network (1/2/4/5)
                    if (error in setOf(1, 2, 4, 5, 8, 9, 10, 12, 13) && offlineSpeech.isReady) {
                        logger.i("AUDIO", "Switching transparently to offline Vosk after error=$error")
                        runOfflineFallback(onResult, onError, onPartial, onRms)
                        return
                    }
                    // Step 3: Last-resort foreground Activity sheet on ColorOS Error 9 if Vosk isn't downloaded yet
                    if (error == 9 && allowActivityFallback && !isDeviceLocked()) {
                        val launcher = systemRecognizerLauncher
                        if (launcher != null) {
                            try {
                                launcher(buildRecognizerIntent(preferOffline = false))
                                return
                            } catch (_: Exception) {}
                        }
                    }
                    onError(describeError(error))
                }

                override fun onResults(results: Bundle?) {
                    onRms(0f)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val top = matches?.firstOrNull()?.trim().orEmpty()
                    logger.i("AUDIO", "SpeechRecognizer heard: \"${top.take(80)}\"")
                    if (top.isNotEmpty()) onResult(top) else onError("No speech detected — tap the orb to try again.")
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) onPartial(text)
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            sr.startListening(buildRecognizerIntent(preferOffline = false))
        } catch (exc: Exception) {
            logger.e("AUDIO", "SpeechRecognizer exception", exc)
            if (offlineSpeech.isReady) {
                runOfflineFallback(onResult, onError, onPartial, onRms)
                return
            }
            if (allowActivityFallback && !isDeviceLocked()) {
                val launcher = systemRecognizerLauncher
                if (launcher != null) {
                    try {
                        launcher(buildRecognizerIntent(preferOffline = false))
                        return
                    } catch (_: Exception) {}
                }
            }
            onError("Voice error: ${exc.message ?: exc.javaClass.simpleName}")
        }
    }

    private fun isInternetAvailable(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Exception) {
        false
    }

    private fun isDeviceLocked(): Boolean = try {
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        km?.isKeyguardLocked == true
    } catch (_: Exception) {
        false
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
        scope.cancel()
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
            1, 2 -> "Offline right now — download the 39 MB Offline Voice Pack in Control tab."
            3 -> "Audio recording error — check mic access."
            4 -> "Speech server error — try again."
            5 -> "Speech client error — try again."
            6 -> "No speech heard — speak closer to the mic."
            7 -> "Didn't catch any words — try again."
            8 -> "Mic was busy — tap once more to retry."
            9 -> "Google Speech blocked mic IPC — enable Offline Voice Pack in Control tab."
            10 -> "Too many speech requests — wait a moment."
            12 -> "Offline English pack not installed — downloading in Control tab."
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
