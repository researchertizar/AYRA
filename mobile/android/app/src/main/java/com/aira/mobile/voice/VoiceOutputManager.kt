package com.aira.mobile.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.aira.mobile.diagnostics.AiraLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Process-wide Dual-Engine Voice Output Synthesizer for Android 14–16 & ColorOS / Realme UI:
 *
 * 1. Primary Engine: `NeuralVoiceManager` (Sherpa-ONNX + Piper VITS INT8 offline neural voice).
 *    Works 100% offline even when the phone has ZERO Android system `TTS_SERVICE` installed
 *    (`Discovered TTS engines: none`).
 * 2. Fallback Engine: Android `TextToSpeech` cascade (`com.google.android.tts` ->
 *    `com.google.android.apps.speechservices` -> OEM engines -> system default), used immediately
 *    if available while the one-time 20 MB neural voice pack finishes downloading.
 * 3. Zero Binder Spam & Safe Read Hold: once system TTS candidates have been probed and none exist,
 *    never re-probes on every utterance; holds captions for 1.15s before `onDone` while downloading.
 */
class VoiceOutputManager(
    context: Context,
    private val logger: AiraLogger,
    val neuralVoice: NeuralVoiceManager = NeuralVoiceManager(context, logger)
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeFocusRequest: AudioFocusRequest? = null
    private var silentHoldRunnable: Runnable? = null

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isSystemTtsReady: Boolean = false

    @Volatile
    private var isInitializingSystemTts: Boolean = false

    @Volatile
    private var systemTtsExhausted: Boolean = false

    @Volatile
    private var activeSystemEngine: String? = null

    @Volatile
    var isSpeaking: Boolean = false
        private set

    @Volatile
    var currentlySpeakingText: String = ""
        private set

    private var pendingOnDone: (() -> Unit)? = null
    private var queuedText: String? = null
    private var queuedOnDone: (() -> Unit)? = null

    private val _statusLabel = MutableStateFlow("Initializing voice…")
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()

    val ready: Boolean
        get() = neuralVoice.isReady || isSystemTtsReady

    val engineName: String
        get() = when {
            neuralVoice.isReady -> neuralVoice.currentPreset.shortLabel
            isSystemTtsReady -> activeSystemEngine ?: "System TTS"
            else -> "Setting up Neural Voice…"
        }

    init {
        neuralVoice.ensureVoicePackAsync()
        observerScope.launch {
            neuralVoice.state.collect { nState ->
                refreshStatusLabel(nState)
            }
        }
        mainHandler.post { initCascade(0, buildCandidateList()) }
    }

    private fun refreshStatusLabel(nState: NeuralVoiceState = neuralVoice.state.value) {
        _statusLabel.value = when (nState) {
            is NeuralVoiceState.Ready -> "Ready · ${NeuralVoiceManager.presetById(nState.presetId).shortLabel} (Offline)"
            is NeuralVoiceState.Downloading ->
                if (isSystemTtsReady) "Ready ($activeSystemEngine) · Downloading Neural Voice (${nState.detail})"
                else "Downloading 20 MB Neural Voice (${nState.detail})…"
            is NeuralVoiceState.Error ->
                if (isSystemTtsReady) "Ready ($activeSystemEngine)"
                else nState.message
            NeuralVoiceState.NotInstalled ->
                if (isSystemTtsReady) "Ready ($activeSystemEngine)"
                else "Neural Voice not downloaded yet — tap Download below"
        }
    }

    private fun buildCandidateList(): List<String?> {
        val discovered = try {
            appContext.packageManager.queryIntentServices(
                Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
                0
            ).mapNotNull { it.serviceInfo?.packageName }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
        logger.i("TTS", "Discovered TTS engines: ${if (discovered.isEmpty()) "none" else discovered.joinToString()}")

        val ordered = LinkedHashSet<String?>()
        ordered.add("com.google.android.tts")
        ordered.add("com.google.android.apps.speechservices")
        discovered.forEach { ordered.add(it) }
        ordered.add(null)
        return ordered.toList()
    }

    private fun initCascade(index: Int, candidates: List<String?>) {
        if (index >= candidates.size) {
            isInitializingSystemTts = false
            isSystemTtsReady = false
            systemTtsExhausted = true
            activeSystemEngine = null
            logger.i("TTS", "No Android system TTS installed — using built-in Sherpa-ONNX Neural Voice")
            refreshStatusLabel()
            val pending = queuedText
            val cb = queuedOnDone
            queuedText = null
            queuedOnDone = null
            if (!pending.isNullOrBlank()) {
                speak(pending, cb)
            } else {
                cb?.let { mainHandler.postDelayed(it, SILENT_CAPTION_HOLD_MS) }
            }
            return
        }

        isInitializingSystemTts = true
        val pkg = candidates[index]
        val label = pkg ?: "system-default"
        try {
            tts?.shutdown()
        } catch (_: Exception) {}
        tts = null

        val listener = TextToSpeech.OnInitListener { status ->
            mainHandler.post {
                if (status == TextToSpeech.SUCCESS) {
                    val instance = tts
                    if (instance == null) {
                        initCascade(index + 1, candidates)
                        return@post
                    }
                    configureLanguage(instance)
                    attachProgressListener(instance)
                    isSystemTtsReady = true
                    isInitializingSystemTts = false
                    systemTtsExhausted = false
                    activeSystemEngine = label
                    refreshStatusLabel()
                    logger.i("TTS", "System TTS engine ready: $label (lang=${instance.voice?.locale ?: instance.language})")

                    val pending = queuedText
                    val pendingCb = queuedOnDone
                    queuedText = null
                    queuedOnDone = null
                    if (!pending.isNullOrBlank()) {
                        speak(pending, pendingCb)
                    }
                } else {
                    initCascade(index + 1, candidates)
                }
            }
        }

        try {
            tts = if (pkg != null) {
                TextToSpeech(appContext, listener, pkg)
            } else {
                TextToSpeech(appContext, listener)
            }
        } catch (exc: Throwable) {
            logger.w("TTS", "Exception binding TTS '$label': ${exc.message}")
            initCascade(index + 1, candidates)
        }
    }

    private fun configureLanguage(instance: TextToSpeech) {
        val locales = listOf(
            Locale.getDefault(),
            Locale("en", "IN"),
            Locale.US,
            Locale.UK
        )
        for (loc in locales) {
            val avail = try {
                instance.isLanguageAvailable(loc)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (avail >= TextToSpeech.LANG_AVAILABLE) {
                instance.language = loc
                break
            }
        }
        instance.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        instance.setSpeechRate(1.03f)
        instance.setPitch(0.98f)
    }

    private fun attachProgressListener(instance: TextToSpeech) {
        instance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                isSpeaking = true
            }

            override fun onDone(utteranceId: String?) {
                isSpeaking = false
                currentlySpeakingText = ""
                abandonDuckFocus()
                val cb = pendingOnDone
                pendingOnDone = null
                if (cb != null) mainHandler.post { cb() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                isSpeaking = false
                currentlySpeakingText = ""
                abandonDuckFocus()
                val cb = pendingOnDone
                pendingOnDone = null
                if (cb != null) mainHandler.post { cb() }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                isSpeaking = false
                currentlySpeakingText = ""
                abandonDuckFocus()
                val cb = pendingOnDone
                pendingOnDone = null
                if (cb != null) mainHandler.post { cb() }
            }
        })
    }

    /** Explicit manual re-check triggered from Control tab only. */
    fun retryInit() {
        neuralVoice.ensureVoicePackAsync()
        if (isInitializingSystemTts) return
        systemTtsExhausted = false
        mainHandler.post { initCascade(0, buildCandidateList()) }
    }

    fun speak(rawText: String, onDone: (() -> Unit)? = null) {
        val clean = SpeechEngine.sanitizeForSpeech(rawText)
        if (clean.isEmpty()) {
            onDone?.let { mainHandler.post { it() } }
            return
        }
        mainHandler.post {
            cancelSilentHold()
            when {
                neuralVoice.isReady -> speakWithNeuralEngine(clean, onDone)
                isSystemTtsReady && tts != null -> speakWithSystemTts(clean, onDone)
                isInitializingSystemTts && !systemTtsExhausted -> {
                    queuedText = clean
                    queuedOnDone = onDone
                }
                else -> {
                    // Neural voice is still downloading on first launch and device has no system TTS:
                    // play soft ack tick, keep download active, and hold 1.15s so user can read caption cleanly.
                    HudSoundEffects.playAckTick()
                    neuralVoice.ensureVoicePackAsync()
                    if (onDone != null) {
                        val r = Runnable {
                            silentHoldRunnable = null
                            onDone.invoke()
                        }
                        silentHoldRunnable = r
                        mainHandler.postDelayed(r, SILENT_CAPTION_HOLD_MS)
                    }
                }
            }
        }
    }

    private fun speakWithNeuralEngine(clean: String, onDone: (() -> Unit)?) {
        pendingOnDone = onDone
        currentlySpeakingText = clean
        isSpeaking = true
        neuralVoice.speak(
            cleanText = clean,
            requestFocus = { requestDuckFocus() },
            abandonFocus = { abandonDuckFocus() },
            onStart = { isSpeaking = true },
            onDone = {
                isSpeaking = false
                currentlySpeakingText = ""
                val cb = pendingOnDone
                pendingOnDone = null
                cb?.invoke()
            },
            onFailed = {
                isSpeaking = false
                currentlySpeakingText = ""
                val cb = pendingOnDone
                pendingOnDone = null
                if (isSystemTtsReady && tts != null) {
                    speakWithSystemTts(clean, cb)
                } else {
                    HudSoundEffects.playAckTick()
                    if (cb != null) mainHandler.postDelayed(cb, SILENT_CAPTION_HOLD_MS)
                }
            }
        )
    }

    private fun requestDuckFocus() {
        try {
            abandonDuckFocus()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { /* Cooperative ducking only */ }
                .build()
            audioManager.requestAudioFocus(req)
            activeFocusRequest = req
        } catch (_: Exception) {}
    }

    private fun abandonDuckFocus() {
        try {
            activeFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } catch (_: Exception) {}
        activeFocusRequest = null
    }

    private fun speakWithSystemTts(clean: String, onDone: (() -> Unit)?) {
        pendingOnDone = onDone
        currentlySpeakingText = clean
        isSpeaking = true
        requestDuckFocus()
        val res = try {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (res != TextToSpeech.SUCCESS) {
            isSpeaking = false
            currentlySpeakingText = ""
            abandonDuckFocus()
            pendingOnDone = null
            HudSoundEffects.playAckTick()
            onDone?.let { mainHandler.postDelayed(it, SILENT_CAPTION_HOLD_MS) }
        }
    }

    private fun cancelSilentHold() {
        silentHoldRunnable?.let { mainHandler.removeCallbacks(it) }
        silentHoldRunnable = null
    }

    fun stop() {
        cancelSilentHold()
        pendingOnDone = null
        queuedText = null
        queuedOnDone = null
        isSpeaking = false
        currentlySpeakingText = ""
        neuralVoice.stop()
        abandonDuckFocus()
        try {
            tts?.stop()
        } catch (_: Exception) {}
    }

    companion object {
        private const val UTTERANCE_ID = "aira_voice_reply"
        private const val SILENT_CAPTION_HOLD_MS = 1_150L
    }
}
