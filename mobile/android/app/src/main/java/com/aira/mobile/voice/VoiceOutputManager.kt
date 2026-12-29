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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Process-wide singleton TTS manager built specifically for Android 14–16 & ColorOS/Realme UI.
 *
 * Root cause fixed: the 2-arg `TextToSpeech(ctx, listener)` constructor binds ColorOS's broken
 * default stub (returning status=-1 in 15ms) even when Google Speech Services (`com.google.android.tts`)
 * is installed and healthy. This class discovers every `TTS_SERVICE` package on the device and
 * cascades initialization across `com.google.android.tts` -> `com.google.android.apps.speechservices`
 * -> discovered OEM engines -> system default.
 */
class VoiceOutputManager(
    context: Context,
    private val logger: AiraLogger
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isReady: Boolean = false

    @Volatile
    private var isInitializing: Boolean = false

    @Volatile
    private var activeEngine: String? = null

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
        get() = isReady

    val engineName: String
        get() = activeEngine ?: "Unavailable"

    init {
        mainHandler.post { initCascade(0, buildCandidateList()) }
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
        // Always try Google Speech Services first on Realme/ColorOS
        ordered.add("com.google.android.tts")
        ordered.add("com.google.android.apps.speechservices")
        discovered.forEach { ordered.add(it) }
        // System default as final fallback
        ordered.add(null)
        return ordered.toList()
    }

    private fun initCascade(index: Int, candidates: List<String?>) {
        if (index >= candidates.size) {
            isInitializing = false
            isReady = false
            activeEngine = null
            _statusLabel.value = "No voice engine ready — tap Fix Voice Output in Control"
            logger.w("TTS", "All TTS engine candidates failed (tried ${candidates.size})")
            val cb = queuedOnDone
            queuedText = null
            queuedOnDone = null
            cb?.let { mainHandler.post { it() } }
            return
        }

        isInitializing = true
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
                    isReady = true
                    isInitializing = false
                    activeEngine = label
                    _statusLabel.value = "Ready ($label)"
                    logger.i("TTS", "Voice engine ready: $label (lang=${instance.voice?.locale ?: instance.language})")

                    val pending = queuedText
                    val pendingCb = queuedOnDone
                    queuedText = null
                    queuedOnDone = null
                    if (!pending.isNullOrBlank()) {
                        speakInternal(pending, pendingCb)
                    }
                } else {
                    logger.w("TTS", "TTS init failed for '$label' (status=$status) — trying next")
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

    fun retryInit() {
        if (isInitializing) return
        mainHandler.post { initCascade(0, buildCandidateList()) }
    }

    fun speak(rawText: String, onDone: (() -> Unit)? = null) {
        val clean = SpeechEngine.sanitizeForSpeech(rawText)
        if (clean.isEmpty()) {
            onDone?.let { mainHandler.post { it() } }
            return
        }
        mainHandler.post {
            if (isReady && tts != null) {
                speakInternal(clean, onDone)
            } else if (isInitializing) {
                queuedText = clean
                queuedOnDone = onDone
            } else {
                // Soft crystalline ack tick when TTS engine is missing on device + trigger background re-probe
                HudSoundEffects.playAckTick()
                retryInit()
                onDone?.invoke()
            }
        }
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
                .setOnAudioFocusChangeListener { /* Never crash or steal */ }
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

    private fun speakInternal(clean: String, onDone: (() -> Unit)?) {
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
            onDone?.let { mainHandler.post { it() } }
        }
    }

    fun stop() {
        pendingOnDone = null
        queuedText = null
        queuedOnDone = null
        isSpeaking = false
        currentlySpeakingText = ""
        abandonDuckFocus()
        try {
            tts?.stop()
        } catch (_: Exception) {}
    }

    companion object {
        private const val UTTERANCE_ID = "aira_voice_reply"
    }
}
