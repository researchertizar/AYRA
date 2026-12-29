package com.aira.mobile.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.aira.mobile.diagnostics.AiraLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.vosk.Recognizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure-Kotlin filter distinguishing genuine user barge-in speech from AIRA's own TTS echo.
 */
object VoiceBargeInFilter {
    val STOP_WORDS = setOf("stop", "quiet", "cancel", "silence", "shut up", "be quiet", "never mind")
    val INTERRUPT_PHRASES = listOf(
        "hey aira", "hey ayra", "hey ayrah", "aira", "ayra", "ayrah",
        "hold on", "wait", "stop", "quiet", "cancel", "listen", "excuse me",
        "no", "shut up", "turn it off", "turn off", "close it", "pause"
    )

    val BARGE_IN_GRAMMAR_JSON: String by lazy {
        val tokens = LinkedHashSet<String>()
        INTERRUPT_PHRASES.forEach { tokens.add(it) }
        listOf(
            "flashlight", "torch", "lights", "light", "on", "off", "turn", "it", "open", "close",
            "whatsapp", "telegram", "youtube", "instagram", "camera", "settings",
            "volume", "up", "down", "mute", "unmute", "play", "next", "back", "home",
            "battery", "time", "read", "screen", "[unk]"
        ).forEach { tokens.add(it) }
        tokens.joinToString(prefix = "[", postfix = "]", separator = ",") { "\"$it\"" }
    }

    /**
     * Returns cleaned inline command/interrupt phrase if the Vosk hypothesis represents
     * genuine user barge-in rather than words currently being spoken by AIRA's own TTS.
     */
    fun shouldTriggerOnHypothesis(
        voskJson: String,
        currentlySpeakingText: String
    ): String? {
        val (raw, _) = WakePhraseMatcher.extractHypothesis(voskJson)
        val cleaned = raw
            .lowercase(Locale.US)
            .replace("[unk]", " ")
            .replace(Regex("[^a-z\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return null

        val spokenWords = currentlySpeakingText
            .lowercase(Locale.US)
            .replace(Regex("[^a-z\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .toSet()

        // Explicit wake phrases always break through even if TTS mentions "AIRA"
        val wakeMatch = WakePhraseMatcher.extractWakeMatch(voskJson, "strict", mediaPlayingOnSpeaker = false)
        if (wakeMatch != null) {
            return wakeMatch.trailingCommand
        }

        val words = cleaned.split(' ').filter { it.isNotEmpty() }
        // Ignore single words that AIRA is literally saying right now (acoustic echo bleed)
        if (words.all { it in spokenWords }) {
            return null
        }

        // Check known interrupt phrases (ignoring echoed ones)
        for (phrase in INTERRUPT_PHRASES) {
            if (cleaned == phrase || cleaned.startsWith("$phrase ") || cleaned.contains(" $phrase")) {
                val pWords = phrase.split(' ')
                if (!pWords.all { it in spokenWords } || phrase in STOP_WORDS) {
                    return cleaned
                }
            }
        }

        // Multi-word command that is mostly fresh user speech
        if (words.size >= 2 && words.any { it !in spokenWords }) {
            return cleaned
        }
        return null
    }

    fun isPureStopPhrase(text: String): Boolean {
        val low = text.trim().lowercase(Locale.US)
        return low in STOP_WORDS
    }
}

/**
 * Full-duplex hands-free Voice Barge-In monitor.
 * Runs while AIRA's TTS is speaking so Ahayas can naturally interrupt mid-sentence
 * without tapping any button. Uses `VOICE_COMMUNICATION` + hardware `AcousticEchoCanceler`
 * so AIRA doesn't self-interrupt on her own speaker output.
 */
class VoiceBargeInMonitor(
    context: Context,
    private val voiceOut: VoiceOutputManager,
    private val offlineSpeech: OfflineSpeechManager,
    private val logger: AiraLogger
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var monitorJob: Job? = null

    fun start(
        onStopOnly: () -> Unit,
        onInterruptToListen: () -> Unit,
        onInlineCommand: (String) -> Unit
    ) {
        stop()
        if (DeviceAudioGuard.isInCallOrCommunication(appContext)) return
        val hasMic = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) return

        monitorJob = scope.launch {
            // Brief settle so initial speaker transient doesn't trip RMS barge-in
            delay(260L)
            if (!isActive || !voiceOut.isSpeaking) return@launch

            val headset = DeviceAudioGuard.isHeadsetConnected(appContext)
            val chunkSize = WakePhraseEngine.SAMPLE_RATE / 10 // 100 ms
            val minBuf = AudioRecord.getMinBufferSize(
                WakePhraseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSize * 4)

            var recorder: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var voskRec: Recognizer? = null

            try {
                val created = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        WakePhraseEngine.SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                } catch (_: Throwable) { null }
                    ?: AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        WakePhraseEngine.SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    )
                if (created.state != AudioRecord.STATE_INITIALIZED) {
                    created.release()
                    return@launch
                }
                recorder = created

                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(created.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Throwable) {}
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(created.audioSessionId)?.apply { enabled = true }
                    }
                } catch (_: Throwable) {}

                if (offlineSpeech.isReady) {
                    voskRec = offlineSpeech.createBargeInRecognizer()
                }

                created.startRecording()
                val chunk = ShortArray(chunkSize)
                var echoFloorRms = 350f
                var warmupChunks = 0
                var surgeChunks = 0
                val startMs = System.currentTimeMillis()

                while (isActive && voiceOut.isSpeaking && System.currentTimeMillis() - startMs < 25_000L) {
                    val read = created.read(chunk, 0, chunk.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = chunk[i].toDouble()
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / read).toFloat()

                    // 1) Calibrate echo floor during first 300ms
                    if (warmupChunks < 3) {
                        echoFloorRms = if (warmupChunks == 0) rms else echoFloorRms * 0.5f + rms * 0.5f
                        warmupChunks++
                        continue
                    }

                    // 2) Check phonetic Vosk barge-in (filtered against AIRA's own currently speaking text!)
                    val activeRec = voskRec
                    if (activeRec != null) {
                        val isFinal = activeRec.acceptWaveForm(chunk, read)
                        val json = if (isFinal) activeRec.result else activeRec.partialResult
                        val hit = VoiceBargeInFilter.shouldTriggerOnHypothesis(
                            voskJson = json,
                            currentlySpeakingText = voiceOut.currentlySpeakingText
                        )
                        if (hit != null) {
                            voiceOut.stop()
                            logger.i("AUDIO", "Voice barge-in detected (phrase='$hit', headset=$headset)")
                            try { activeRec.reset() } catch (_: Exception) {}
                            mainHandler.post {
                                when {
                                    VoiceBargeInFilter.isPureStopPhrase(hit) -> onStopOnly()
                                    hit.split(' ').size >= 2 -> onInlineCommand(hit)
                                    else -> onInterruptToListen()
                                }
                            }
                            return@launch
                        }
                    }

                    // 3) Check near-field acoustic surge barge-in
                    val surgeLimit = if (headset) 780f else max(echoFloorRms * 2.75f, 2500f)
                    val requiredChunks = if (headset) 2 else 3
                    if (rms > surgeLimit) {
                        surgeChunks++
                        if (surgeChunks >= requiredChunks) {
                            voiceOut.stop()
                            logger.i("AUDIO", "Acoustic barge-in detected (rms=${rms.toInt()}, floor=${echoFloorRms.toInt()}, headset=$headset)")
                            mainHandler.post { onInterruptToListen() }
                            return@launch
                        }
                    } else {
                        surgeChunks = 0
                        echoFloorRms = echoFloorRms * 0.90f + rms * 0.10f
                    }
                }
            } catch (_: Throwable) {
                // Best-effort barge-in monitor
            } finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { voskRec?.close() } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
    }
}
