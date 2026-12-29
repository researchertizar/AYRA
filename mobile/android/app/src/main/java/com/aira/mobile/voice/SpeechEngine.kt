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
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraRuntime
import com.aira.mobile.brain.SttCandidateRanker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Hybrid Offline/Online Speech-to-Text delegating all speech output to the process-wide
 * singleton AiraRuntime.voiceOut(appContext) so TTS never re-initializes or fails on ColorOS.
 * - N-best STT candidate ranking (`EXTRA_MAX_RESULTS = 5` + `SttCandidateRanker`)
 * - Tuned silence windows for snappy natural conversation
 * - Supports `silentTimeout = true` for automatic follow-up listen turns
 */
class SpeechEngine(context: Context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appContext = context.applicationContext
    private val logger = AiraRuntime.logger(appContext)
    private val offlineSpeech = AiraRuntime.offlineSpeech(appContext)
    private val voiceOut = AiraRuntime.voiceOut(appContext)
    private val bargeInMonitor = VoiceBargeInMonitor(appContext, voiceOut, offlineSpeech, logger)
    private var hostContext: Context = context
    private var recognizer: SpeechRecognizer? = null
    private var listenJob: Job? = null

    var systemRecognizerLauncher: ((Intent) -> Unit)? = null

    val isSpeaking: Boolean
        get() = voiceOut.isSpeaking

    fun attachContext(ctx: Context) {
        hostContext = ctx
    }

    fun speak(rawText: String, onDone: (() -> Unit)? = null) {
        bargeInMonitor.stop()
        voiceOut.speak(rawText, onDone)
    }

    /**
     * Speaks a reply with real-time hands-free Voice Barge-In enabled:
     * if the user starts talking mid-sentence, AIRA stops speaking immediately,
     * listens to them, and executes the new request!
     */
    fun speakWithBargeIn(
        rawText: String,
        onStopOnly: () -> Unit = {},
        onInterruptedListen: () -> Unit,
        onInlineCommand: (String) -> Unit,
        onDone: () -> Unit
    ) {
        bargeInMonitor.stop()
        var interrupted = false
        voiceOut.speak(rawText) {
            bargeInMonitor.stop()
            if (!interrupted) onDone()
        }
        bargeInMonitor.start(
            onStopOnly = {
                interrupted = true
                onStopOnly()
            },
            onInterruptToListen = {
                interrupted = true
                onInterruptedListen()
            },
            onInlineCommand = { cmd ->
                interrupted = true
                onInlineCommand(cmd)
            }
        )
    }

    fun stopSpeaking() {
        bargeInMonitor.stop()
        voiceOut.stop()
    }

    fun cancelListening() {
        listenJob?.cancel()
        listenJob = null
        mainHandler.post {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {}
            recognizer = null
        }
    }

    fun buildRecognizerIntent(preferOffline: Boolean = false): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1350L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1250L)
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
        preferOffline: Boolean = false,
        onSilentTimeout: (() -> Unit)? = null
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

            val released = AiraRuntime.audioArbitrator.acquireForForegroundCommand(timeoutMs = 800L)
            logger.i("AUDIO", "Mic handoff acquired (wakeReleased=$released)")
            destroyRecognizerNow()
            delay(85L)

            val mediaPlaying = DeviceAudioGuard.isDeviceMediaPlaying(appContext)
            val shouldPreferOffline = preferOffline || !isInternetAvailable() || isDeviceLocked() || mediaPlaying
            if (shouldPreferOffline && offlineSpeech.isReady) {
                if (mediaPlaying) {
                    logger.i("AUDIO", "Device media playing — using zero-focus offline Vosk so audio won't pause")
                }
                runOfflineFallback(onResult, onError, onPartial, onRms, onSilentTimeout)
                return@launch
            }

            startOnlineListening(
                onResult = onResult,
                onError = onError,
                onPartial = onPartial,
                onRms = onRms,
                useExplicitComponent = true,
                allowActivityFallback = true,
                onSilentTimeout = onSilentTimeout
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
        onRms: (Float) -> Unit,
        onSilentTimeout: (() -> Unit)?
    ) {
        listenJob = scope.launch {
            val maxDur = if (onSilentTimeout != null) 4_800L else 7_500L
            val res = offlineSpeech.listenCommandOffline(
                maxDurationMs = maxDur,
                silenceTimeoutMs = 1_300L,
                onPartial = { txt -> mainHandler.post { onPartial(txt) } },
                onRms = { lvl -> mainHandler.post { onRms(lvl) } }
            )
            res.onSuccess { text ->
                val repaired = SttCandidateRanker.repairCommonMistakes(text)
                onResult(if (repaired.isNotBlank()) repaired else text)
            }.onFailure { err ->
                if (onSilentTimeout != null && (err.message?.contains("No speech") == true)) {
                    onSilentTimeout()
                } else {
                    onError(err.message ?: "No speech detected — tap the orb to try again.")
                }
            }
        }
    }

    private fun startOnlineListening(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        onPartial: (String) -> Unit,
        onRms: (Float) -> Unit,
        useExplicitComponent: Boolean,
        allowActivityFallback: Boolean,
        onSilentTimeout: (() -> Unit)?
    ) {
        val ctx = hostContext
        val explicitComp = if (useExplicitComponent) resolveExternalRecognizer(ctx) else null
        if (!SpeechRecognizer.isRecognitionAvailable(ctx) && explicitComp == null) {
            if (offlineSpeech.isReady) {
                logger.i("AUDIO", "No system SpeechRecognizer — switching to offline Vosk")
                runOfflineFallback(onResult, onError, onPartial, onRms, onSilentTimeout)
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
            val listenStartedMs = System.currentTimeMillis()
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
                    // Gentle follow-up listen timed out quietly — dissolve silently instead of alarming user
                    if (onSilentTimeout != null && (error == 6 || error == 7)) {
                        logger.i("AUDIO", "Follow-up window silent (error=$error) — dissolving quietly")
                        onSilentTimeout()
                        return
                    }
                    logger.w("AUDIO", "SpeechRecognizer error=$error (explicit=$useExplicitComponent)")
                    if (useExplicitComponent && error in setOf(5, 8, 9, 10, 12, 13)) {
                        mainHandler.postDelayed({
                            startOnlineListening(
                                onResult = onResult,
                                onError = onError,
                                onPartial = onPartial,
                                onRms = onRms,
                                useExplicitComponent = false,
                                allowActivityFallback = allowActivityFallback,
                                onSilentTimeout = onSilentTimeout
                            )
                        }, 110L)
                        return
                    }
                    // If Google SpeechRecognizer aborted prematurely (<1.7s) with ERROR_NO_MATCH (7),
                    // switch transparently to offline Vosk so the user's command isn't lost!
                    val prematureNoMatch = error == 7 &&
                        onSilentTimeout == null &&
                        (System.currentTimeMillis() - listenStartedMs) < 1_700L
                    if ((error in setOf(1, 2, 4, 5, 8, 9, 10, 12, 13) || prematureNoMatch) && offlineSpeech.isReady) {
                        logger.i("AUDIO", "Switching transparently to offline Vosk after error=$error")
                        runOfflineFallback(onResult, onError, onPartial, onRms, onSilentTimeout)
                        return
                    }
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
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val ctxSnap = try {
                        AiraRuntime.orchestrator(appContext).currentContextSnapshot()
                    } catch (_: Exception) {
                        com.aira.mobile.brain.ConversationContextSnapshot()
                    }
                    val best = SttCandidateRanker.pickBestTranscript(matches, ctxSnap)
                    logger.i("AUDIO", "Heard best=\"${best.take(80)}\" from=${matches.take(3)}")
                    if (best.isNotEmpty()) {
                        onResult(best)
                    } else if (onSilentTimeout != null) {
                        onSilentTimeout()
                    } else {
                        onError("No speech detected — tap the orb to try again.")
                    }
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
                runOfflineFallback(onResult, onError, onPartial, onRms, onSilentTimeout)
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
        bargeInMonitor.stop()
        cancelListening()
        scope.cancel()
        systemRecognizerLauncher = null
        // NOTE: Do NOT shut down singleton voiceOut here so TTS remains warm across HUD opens!
    }

    companion object {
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
