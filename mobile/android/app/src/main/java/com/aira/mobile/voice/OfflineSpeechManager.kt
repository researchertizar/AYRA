package com.aira.mobile.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import androidx.core.content.ContextCompat
import com.aira.mobile.diagnostics.AiraLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.sqrt

sealed interface OfflineVoiceState {
    data object NotInstalled : OfflineVoiceState
    data class Downloading(val progress: Float, val detail: String) : OfflineVoiceState
    data object Ready : OfflineVoiceState
    data class Error(val message: String) : OfflineVoiceState
}

/**
 * Manages AIRA's compact 100% offline Vosk phonetic wake-word + free-form English STT engine.
 * - Model: vosk-model-small-en-us-0.15 (~39 MB zip, downloaded once into filesDir/vosk-model-en).
 * - Wake mode: grammar-constrained spotter matching "Hey AIRA", "Hey AYRA", "AIRAaaa", "AYRAaaa"
 *   with zero voice training and <220 ms latency.
 * - Command mode: free-form offline English speech recognition when offline, locked, or when
 *   Google SpeechRecognizer throws Error 8 / Error 9.
 */
class OfflineSpeechManager(
    private val context: Context,
    private val logger: AiraLogger
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()
    private var downloadJob: Job? = null

    @Volatile
    private var modelInstance: Model? = null

    private val _state = MutableStateFlow<OfflineVoiceState>(
        if (isModelExtracted()) OfflineVoiceState.Ready else OfflineVoiceState.NotInstalled
    )
    val state: StateFlow<OfflineVoiceState> = _state.asStateFlow()

    val isReady: Boolean
        get() = isModelExtracted()

    fun modelDir(): File = File(context.filesDir, "vosk-model-en")

    private fun isModelExtracted(): Boolean {
        val dir = modelDir()
        return File(dir, "am/final.mdl").exists() && File(dir, "conf/mfcc.conf").exists()
    }

    fun ensureVoicePackAsync() {
        if (isModelExtracted()) {
            _state.value = OfflineVoiceState.Ready
            return
        }
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            downloadAndExtractModel()
        }
    }

    private suspend fun downloadAndExtractModel() {
        val zipFile = File(context.filesDir, "vosk-en.zip.part")
        val targetDir = modelDir()
        val stagingDir = File(context.filesDir, "vosk-model-en-tmp")
        try {
            logger.i("VOICE_PACK", "Starting 39 MB offline voice pack download…")
            _state.value = OfflineVoiceState.Downloading(0.02f, "Connecting…")

            val initialUrl = URL(MODEL_URL)
            if (initialUrl.protocol.lowercase(Locale.US) != "https") {
                throw SecurityException("Insecure voice pack URL rejected.")
            }
            val conn = (initialUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
            }
            conn.connect()
            if (conn.url.protocol.lowercase(Locale.US) != "https") {
                conn.disconnect()
                throw SecurityException("Insecure redirect rejected during voice pack download.")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: EXPECTED_ZIP_BYTES
            var downloaded = 0L
            var lastEmit = 0L
            conn.inputStream.use { inp ->
                FileOutputStream(zipFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 160L) {
                            lastEmit = now
                            val pct = (downloaded.toFloat() / total.toFloat()).coerceIn(0.02f, 0.85f)
                            val mb = downloaded / (1024 * 1024)
                            val totMb = total / (1024 * 1024)
                            _state.value = OfflineVoiceState.Downloading(pct, "$mb / $totMb MB")
                        }
                    }
                }
            }
            conn.disconnect()

            _state.value = OfflineVoiceState.Downloading(0.9f, "Unpacking offline voice engine…")
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val canonicalStaging = stagingDir.canonicalPath + File.separator
            ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val rawName = entry.name.replace('\\', '/')
                    // Strip top-level "vosk-model-small-en-us-0.15/" folder safely
                    val stripped = rawName.substringAfter('/', "").trimStart('/')
                    if (stripped.isEmpty()) continue
                    val outFile = File(stagingDir, stripped)
                    if (!outFile.canonicalPath.startsWith(canonicalStaging)) {
                        throw SecurityException("Unsafe zip entry rejected: $stripped")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val read = zis.read(buf)
                                if (read <= 0) break
                                fos.write(buf, 0, read)
                            }
                        }
                    }
                }
            }
            zipFile.delete()

            if (!File(stagingDir, "am/final.mdl").exists()) {
                stagingDir.deleteRecursively()
                throw IllegalStateException("Offline voice archive missing acoustic model files.")
            }
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!stagingDir.renameTo(targetDir)) {
                throw IllegalStateException("Failed to finalize offline voice pack.")
            }
            _state.value = OfflineVoiceState.Ready
            logger.i("VOICE_PACK", "Offline Vosk English voice pack ready at ${targetDir.name}")
        } catch (exc: Throwable) {
            try { zipFile.delete() } catch (_: Exception) {}
            try { stagingDir.deleteRecursively() } catch (_: Exception) {}
            val msg = exc.message ?: exc.javaClass.simpleName
            _state.value = OfflineVoiceState.Error("Voice pack download failed: $msg")
            logger.e("VOICE_PACK", "Download/unpack failed", exc)
        }
    }

    private fun getOrLoadModelBlocking(): Model? {
        modelInstance?.let { return it }
        if (!isModelExtracted()) return null
        return synchronized(this) {
            modelInstance ?: try {
                LibVosk.setLogLevel(LogLevel.WARNINGS)
                logger.i("VOSK", "Loading offline Vosk model…")
                Model(modelDir().absolutePath).also {
                    modelInstance = it
                    _state.value = OfflineVoiceState.Ready
                    logger.i("VOSK", "Offline Vosk model loaded")
                }
            } catch (exc: Throwable) {
                logger.e("VOSK", "Failed to load Vosk model", exc)
                null
            }
        }
    }

    suspend fun getOrLoadModel(): Model? = withContext(Dispatchers.IO) {
        loadMutex.withLock { getOrLoadModelBlocking() }
    }

    fun createWakeRecognizer(extraAppNames: Collection<String> = emptyList()): Recognizer? {
        val model = getOrLoadModelBlocking() ?: return null
        return try {
            val grammar = WakePhraseMatcher.buildWakeGrammarJson(extraAppNames)
            Recognizer(model, WakePhraseEngine.SAMPLE_RATE.toFloat(), grammar)
        } catch (exc: Throwable) {
            logger.e("VOSK", "Failed to create wake recognizer", exc)
            null
        }
    }

    fun createBargeInRecognizer(): Recognizer? {
        val model = getOrLoadModelBlocking() ?: return null
        return try {
            Recognizer(model, WakePhraseEngine.SAMPLE_RATE.toFloat(), VoiceBargeInFilter.BARGE_IN_GRAMMAR_JSON)
        } catch (exc: Throwable) {
            logger.w("VOSK", "Failed to create barge-in recognizer: ${exc.message}")
            null
        }
    }

    /**
     * Captures one spoken command 100% offline using Vosk free-form recognizer.
     * Caller must acquire AudioArbitrator first.
     */
    suspend fun listenCommandOffline(
        maxDurationMs: Long = 7_500L,
        silenceTimeoutMs: Long = 1_300L,
        onPartial: (String) -> Unit = {},
        onRms: (Float) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            return@withContext Result.failure(SecurityException("Grant Microphone permission to AIRA first."))
        }
        val model = getOrLoadModel()
            ?: return@withContext Result.failure(IllegalStateException("Offline voice pack is not ready yet."))

        val recognizer = try {
            Recognizer(model, WakePhraseEngine.SAMPLE_RATE.toFloat())
        } catch (exc: Throwable) {
            logger.e("VOSK", "Failed to open command recognizer", exc)
            return@withContext Result.failure(exc)
        }

        val chunkSize = WakePhraseEngine.SAMPLE_RATE / 10 // 100 ms
        val minBuf = AudioRecord.getMinBufferSize(
            WakePhraseEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkSize * 4)

        var recorder: AudioRecord? = null
        var hwAec: AcousticEchoCanceler? = null
        var hwAgc: AutomaticGainControl? = null
        var hwNs: NoiseSuppressor? = null
        val agcProcessor = AudioSignalProcessor()
        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WakePhraseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                return@withContext Result.failure(IllegalStateException("Microphone is currently unavailable."))
            }
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    hwAec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Throwable) {}
            try {
                if (AutomaticGainControl.isAvailable()) {
                    hwAgc = AutomaticGainControl.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Throwable) {}
            try {
                if (NoiseSuppressor.isAvailable()) {
                    hwNs = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                }
            } catch (_: Throwable) {}

            logger.i("AUDIO", "Offline Vosk command capture started (AGC enabled)")
            recorder.startRecording()
            val chunk = ShortArray(chunkSize)
            val startMs = System.currentTimeMillis()
            var lastVoiceMs = startMs
            var heardAnySpeech = false
            var lastPartial = ""

            while (isActive && System.currentTimeMillis() - startMs < maxDurationMs) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read <= 0) continue

                val rms = agcProcessor.process(chunk, read, "sensitive")
                onRms((rms / 4500f).coerceIn(0f, 1f))
                if (rms > 520f) {
                    lastVoiceMs = System.currentTimeMillis()
                    heardAnySpeech = true
                }

                val isFinal = recognizer.acceptWaveForm(chunk, read)
                if (isFinal) {
                    val (txt, _) = WakePhraseMatcher.extractHypothesis(recognizer.result)
                    if (txt.isNotBlank()) {
                        lastPartial = txt
                        onPartial(txt)
                        heardAnySpeech = true
                        break
                    }
                } else {
                    val (part, _) = WakePhraseMatcher.extractHypothesis(recognizer.partialResult)
                    if (part.isNotBlank() && part != lastPartial) {
                        lastPartial = part
                        onPartial(part)
                        lastVoiceMs = System.currentTimeMillis()
                        heardAnySpeech = true
                    }
                }

                if (heardAnySpeech && System.currentTimeMillis() - lastVoiceMs >= silenceTimeoutMs) {
                    break
                }
            }

            val (finalText, _) = WakePhraseMatcher.extractHypothesis(recognizer.finalResult)
            val best = finalText.ifBlank { lastPartial }.trim()
            onRms(0f)
            logger.i("AUDIO", "Offline Vosk heard: \"${best.take(80)}\"")
            if (best.isEmpty()) {
                Result.failure(IllegalStateException("No speech heard — tap the orb and try again."))
            } else {
                Result.success(best)
            }
        } catch (exc: Throwable) {
            logger.e("AUDIO", "Offline Vosk capture error", exc)
            Result.failure(exc)
        } finally {
            onRms(0f)
            try { hwAec?.release() } catch (_: Exception) {}
            try { hwAgc?.release() } catch (_: Exception) {}
            try { hwNs?.release() } catch (_: Exception) {}
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            try { recognizer.close() } catch (_: Exception) {}
        }
    }

    fun releaseModel() {
        synchronized(this) {
            try {
                modelInstance?.close()
            } catch (_: Exception) {}
            modelInstance = null
        }
    }

    companion object {
        const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        private const val EXPECTED_ZIP_BYTES = 41_205_931L
    }
}
