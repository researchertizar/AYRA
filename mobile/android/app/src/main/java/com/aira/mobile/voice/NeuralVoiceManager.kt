package com.aira.mobile.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import com.aira.mobile.actions.PermissionStore
import com.aira.mobile.diagnostics.AiraLogger
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class NeuralVoicePreset(
    val id: String,
    val title: String,
    val shortLabel: String,
    val url: String,
    val expectedBytes: Long
)

sealed interface NeuralVoiceState {
    data object NotInstalled : NeuralVoiceState
    data class Downloading(val presetId: String, val progress: Float, val detail: String) : NeuralVoiceState
    data class Ready(val presetId: String) : NeuralVoiceState
    data class Error(val message: String) : NeuralVoiceState
}

/**
 * 100% Self-Contained Offline Neural Voice Synthesizer powered by Sherpa-ONNX + Piper VITS INT8.
 *
 * Works reliably on devices (such as ColorOS / Realme UI phones) that ship with ZERO Android
 * system `TTS_SERVICE` packages installed (`Discovered TTS engines: none`).
 * - Downloads a compact ~20 MB INT8 Piper English neural voice archive once over HTTPS.
 * - Synthesizes 22.05 kHz speech completely offline on ARM64 CPU in <90 ms per clause.
 * - Streams 16-bit PCM slices through `AudioTrack` (`USAGE_ASSISTANT`) with <45 ms barge-in stop.
 */
class NeuralVoiceManager(
    context: Context,
    private val logger: AiraLogger
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val synthScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engineLock = Any()
    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var activePresetId: String = loadPreferredVoiceId()

    @Volatile
    private var loadedEnginePresetId: String? = null

    @Volatile
    private var ttsEngine: OfflineTts? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    private var downloadJob: Job? = null
    private var playbackJob: Job? = null

    private val _state = MutableStateFlow<NeuralVoiceState>(
        if (isPresetExtracted(activePresetId)) NeuralVoiceState.Ready(activePresetId)
        else NeuralVoiceState.NotInstalled
    )
    val state: StateFlow<NeuralVoiceState> = _state.asStateFlow()

    val isReady: Boolean
        get() = isPresetExtracted(activePresetId)

    val currentPreset: NeuralVoicePreset
        get() = presetById(activePresetId)

    private fun loadPreferredVoiceId(): String = try {
        PermissionStore(appContext).neuralVoiceId
    } catch (_: Exception) {
        DEFAULT_PRESET_ID
    }

    fun voiceRootDir(): File = File(appContext.filesDir, "neural-tts")

    fun presetDir(presetId: String): File = File(voiceRootDir(), presetId)

    fun isPresetExtracted(presetId: String): Boolean {
        val dir = presetDir(presetId)
        if (!dir.isDirectory) return false
        val hasOnnx = dir.listFiles()?.any { it.isFile && it.name.endsWith(".onnx") && it.length() > 1_000_000L } == true
        val hasTokens = File(dir, "tokens.txt").isFile
        val hasEspeak = File(dir, "espeak-ng-data/phontab").isFile
        return hasOnnx && hasTokens && hasEspeak
    }

    fun selectPreset(presetId: String) {
        val resolved = presetById(presetId).id
        activePresetId = resolved
        try {
            PermissionStore(appContext).neuralVoiceId = resolved
        } catch (_: Exception) {}
        if (isPresetExtracted(resolved)) {
            _state.value = NeuralVoiceState.Ready(resolved)
        } else {
            _state.value = NeuralVoiceState.NotInstalled
            ensureVoicePackAsync(resolved)
        }
    }

    fun ensureVoicePackAsync(targetPresetId: String = activePresetId) {
        val preset = presetById(targetPresetId)
        activePresetId = preset.id
        if (isPresetExtracted(preset.id)) {
            _state.value = NeuralVoiceState.Ready(preset.id)
            return
        }
        if (downloadJob?.isActive == true) return
        downloadJob = ioScope.launch {
            downloadAndExtract(preset)
        }
    }

    private fun downloadAndExtract(preset: NeuralVoicePreset) {
        val archiveFile = File(appContext.filesDir, "neural-${preset.id}.tar.bz2.part")
        val stagingDir = File(voiceRootDir(), "${preset.id}-tmp")
        val targetDir = presetDir(preset.id)
        try {
            voiceRootDir().mkdirs()
            logger.i("NEURAL_TTS", "Downloading 20 MB offline neural voice (${preset.shortLabel})…")
            _state.value = NeuralVoiceState.Downloading(preset.id, 0.03f, "Connecting…")

            val parsedUrl = URL(preset.url)
            if (parsedUrl.protocol.lowercase(Locale.US) != "https") {
                throw SecurityException("Insecure neural voice URL rejected.")
            }

            // Follow GitHub release redirects explicitly while enforcing HTTPS on every hop
            var currentUrl = parsedUrl
            var conn: HttpURLConnection? = null
            var hops = 0
            while (hops < 6) {
                val c = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 35_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "AIRA-Mobile/4.3")
                }
                val code = c.responseCode
                if (code in 301..308) {
                    val loc = c.getHeaderField("Location")?.trim().orEmpty()
                    c.disconnect()
                    if (loc.isEmpty()) throw IllegalStateException("Empty redirect location for neural voice.")
                    val nextUrl = URL(currentUrl, loc)
                    if (nextUrl.protocol.lowercase(Locale.US) != "https") {
                        throw SecurityException("Insecure redirect rejected: ${nextUrl.protocol}")
                    }
                    currentUrl = nextUrl
                    hops++
                    continue
                }
                if (code !in 200..299) {
                    c.disconnect()
                    throw IllegalStateException("HTTP $code downloading neural voice")
                }
                conn = c
                break
            }
            val activeConn = conn ?: throw IllegalStateException("Too many redirects downloading neural voice")

            val total = activeConn.contentLengthLong.takeIf { it > 0L } ?: preset.expectedBytes
            var downloaded = 0L
            var lastEmit = 0L
            activeConn.inputStream.use { inp ->
                FileOutputStream(archiveFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 160L) {
                            lastEmit = now
                            val pct = (downloaded.toFloat() / total.toFloat()).coerceIn(0.03f, 0.84f)
                            val mb = downloaded / (1024 * 1024)
                            val totMb = (total / (1024 * 1024)).coerceAtLeast(1)
                            _state.value = NeuralVoiceState.Downloading(preset.id, pct, "$mb / $totMb MB")
                        }
                    }
                }
            }
            activeConn.disconnect()

            _state.value = NeuralVoiceState.Downloading(preset.id, 0.90f, "Unpacking neural voice…")
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            val canonicalStaging = stagingDir.canonicalPath + File.separator

            TarArchiveInputStream(
                BZip2CompressorInputStream(
                    BufferedInputStream(archiveFile.inputStream(), 64 * 1024)
                )
            ).use { tar ->
                val buf = ByteArray(32 * 1024)
                var totalExtracted = 0L
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val rawName = entry.name.replace('\\', '/').trimStart('/')
                    // Strip top-level folder inside tar archive
                    val stripped = rawName.substringAfter('/', "").trimStart('/')
                    if (stripped.isEmpty()) continue
                    if (!entry.isDirectory && !entry.isFile) continue
                    if (entry.size > MAX_SINGLE_ENTRY_BYTES) {
                        throw SecurityException("Oversized neural archive entry rejected: $stripped")
                    }
                    val outFile = File(stagingDir, stripped)
                    if (!outFile.canonicalPath.startsWith(canonicalStaging)) {
                        throw SecurityException("Unsafe tar entry rejected: $stripped")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val r = tar.read(buf)
                                if (r <= 0) break
                                totalExtracted += r
                                if (totalExtracted > MAX_TOTAL_EXTRACTED_BYTES) {
                                    throw SecurityException("Archive exceeded maximum allowed extraction size.")
                                }
                                fos.write(buf, 0, r)
                            }
                        }
                    }
                }
            }
            archiveFile.delete()

            val onnxOk = stagingDir.listFiles()?.any { it.isFile && it.name.endsWith(".onnx") && it.length() > 1_000_000L } == true
            if (!onnxOk || !File(stagingDir, "tokens.txt").isFile || !File(stagingDir, "espeak-ng-data/phontab").isFile) {
                stagingDir.deleteRecursively()
                throw IllegalStateException("Neural voice archive incomplete after extraction.")
            }

            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!stagingDir.renameTo(targetDir)) {
                throw IllegalStateException("Failed to finalize neural voice directory.")
            }
            _state.value = NeuralVoiceState.Ready(preset.id)
            logger.i("NEURAL_TTS", "Offline neural voice READY: ${preset.title}")
        } catch (exc: Throwable) {
            try { archiveFile.delete() } catch (_: Exception) {}
            try { stagingDir.deleteRecursively() } catch (_: Exception) {}
            val msg = exc.message ?: exc.javaClass.simpleName
            _state.value = NeuralVoiceState.Error("Neural voice download failed: $msg")
            logger.e("NEURAL_TTS", "Download/extract failed for ${preset.id}", exc)
        }
    }

    private fun getOrLoadEngineBlocking(presetId: String): OfflineTts? = synchronized(engineLock) {
        if (ttsEngine != null && loadedEnginePresetId == presetId) {
            return ttsEngine
        }
        val dir = presetDir(presetId)
        val onnxFile = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") } ?: return null
        val tokensFile = File(dir, "tokens.txt")
        val dataDir = File(dir, "espeak-ng-data")
        if (!tokensFile.isFile || !dataDir.isDirectory) return null

        try {
            ttsEngine?.release()
        } catch (_: Throwable) {}
        ttsEngine = null
        loadedEnginePresetId = null

        return try {
            val started = System.currentTimeMillis()
            val vits = OfflineTtsVitsModelConfig(
                model = onnxFile.absolutePath,
                lexicon = "",
                tokens = tokensFile.absolutePath,
                dataDir = dataDir.absolutePath,
                dictDir = "",
                noiseScale = 0.667f,
                noiseScaleW = 0.8f,
                lengthScale = 1.0f
            )
            val modelCfg = OfflineTtsModelConfig(
                vits = vits,
                numThreads = 2,
                debug = false,
                provider = "cpu"
            )
            val cfg = OfflineTtsConfig(
                model = modelCfg,
                ruleFsts = "",
                ruleFars = "",
                maxNumSentences = 1,
                silenceScale = 0.22f
            )
            // assetManager = null instructs Sherpa-ONNX JNI to call newFromFile(cfg) directly
            OfflineTts(assetManager = null, config = cfg).also { created ->
                ttsEngine = created
                loadedEnginePresetId = presetId
                val elapsed = System.currentTimeMillis() - started
                logger.i("NEURAL_TTS", "Loaded Sherpa-ONNX Piper VITS '$presetId' (${created.sampleRate()} Hz) in ${elapsed}ms")
            }
        } catch (exc: Throwable) {
            logger.e("NEURAL_TTS", "Failed to initialize OfflineTts for '$presetId'", exc)
            null
        }
    }

    fun speak(
        cleanText: String,
        requestFocus: () -> Unit,
        abandonFocus: () -> Unit,
        onStart: () -> Unit,
        onDone: () -> Unit,
        onFailed: () -> Unit
    ) {
        val clauses = splitIntoClauses(cleanText)
        if (clauses.isEmpty()) {
            mainHandler.post(onDone)
            return
        }
        stop()
        val myGen = generationCounter.incrementAndGet()
        val targetPreset = activePresetId

        playbackJob = synthScope.launch {
            var track: AudioTrack? = null
            var startedPlayback = false
            try {
                val engine = getOrLoadEngineBlocking(targetPreset)
                if (engine == null || generationCounter.get() != myGen) {
                    if (generationCounter.get() == myGen) mainHandler.post(onFailed)
                    return@launch
                }

                for (clause in clauses) {
                    if (!isActive || generationCounter.get() != myGen) break
                    val generated = synchronized(engineLock) {
                        if (generationCounter.get() != myGen) null
                        else engine.generate(text = clause, sid = 0, speed = 1.03f)
                    } ?: break

                    val samples = generated.samples
                    val sr = generated.sampleRate
                    if (samples.isEmpty() || sr <= 0) continue
                    if (generationCounter.get() != myGen) break

                    if (track == null) {
                        val minBuf = AudioTrack.getMinBufferSize(
                            sr,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT
                        ).coerceAtLeast(sr / 2)
                        val createdTrack = AudioTrack.Builder()
                            .setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(sr)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .build()
                            )
                            .setBufferSizeInBytes(minBuf)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build()
                        track = createdTrack
                        activeTrack = createdTrack
                        requestFocus()
                        startedPlayback = true
                        mainHandler.post(onStart)
                        createdTrack.play()
                    }

                    val activeAudioTrack = track ?: break
                    val pcmSlice = ShortArray(SLICE_SAMPLES)
                    var offset = 0
                    while (offset < samples.size && isActive && generationCounter.get() == myGen) {
                        val count = minOf(SLICE_SAMPLES, samples.size - offset)
                        for (i in 0 until count) {
                            val clamped = samples[offset + i].coerceIn(-1f, 1f)
                            pcmSlice[i] = (clamped * 32767f).toInt().toShort()
                        }
                        val written = activeAudioTrack.write(pcmSlice, 0, count)
                        if (written <= 0) break
                        offset += written
                    }
                }
            } catch (exc: Throwable) {
                logger.e("NEURAL_TTS", "Synthesis/playback error", exc)
                if (!startedPlayback && generationCounter.get() == myGen) {
                    mainHandler.post(onFailed)
                    return@launch
                }
            } finally {
                try {
                    track?.let { t ->
                        if (generationCounter.get() != myGen) {
                            try { t.pause() } catch (_: Exception) {}
                            try { t.flush() } catch (_: Exception) {}
                        } else {
                            try { t.stop() } catch (_: Exception) {}
                        }
                        try { t.release() } catch (_: Exception) {}
                    }
                } catch (_: Exception) {}
                if (activeTrack === track) activeTrack = null
                if (generationCounter.get() == myGen) {
                    abandonFocus()
                    mainHandler.post(onDone)
                }
            }
        }
    }

    fun stop() {
        generationCounter.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        val t = activeTrack
        activeTrack = null
        if (t != null) {
            try { t.pause() } catch (_: Exception) {}
            try { t.flush() } catch (_: Exception) {}
            try { t.release() } catch (_: Exception) {}
        }
    }

    companion object {
        const val DEFAULT_PRESET_ID = "aira_jenny"
        private const val SLICE_SAMPLES = 1024 // ~46 ms at 22050 Hz for instant barge-in cutoff
        private const val MAX_SINGLE_ENTRY_BYTES = 85L * 1024L * 1024L
        private const val MAX_TOTAL_EXTRACTED_BYTES = 130L * 1024L * 1024L

        val PRESETS = listOf(
            NeuralVoicePreset(
                id = "aira_jenny",
                title = "AIRA Neural (Clear Assistant · 20 MB)",
                shortLabel = "AIRA Neural",
                url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_GB-jenny_dioco-medium-int8.tar.bz2",
                expectedBytes = 20_950_000L
            ),
            NeuralVoicePreset(
                id = "jarvis_alan",
                title = "JARVIS Neural (British Male · 20 MB)",
                shortLabel = "JARVIS Neural",
                url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_GB-alan-medium-int8.tar.bz2",
                expectedBytes = 21_100_000L
            )
        )

        fun presetById(id: String): NeuralVoicePreset =
            PRESETS.firstOrNull { it.id == id } ?: PRESETS.first()

        fun splitIntoClauses(text: String, maxLen: Int = 200): List<String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            val rawSentences = trimmed.split(Regex("(?<=[.!?])\\s+"))
            val result = ArrayList<String>(rawSentences.size)
            for (s in rawSentences) {
                val clean = s.trim()
                if (clean.isEmpty()) continue
                if (clean.length <= maxLen) {
                    result.add(clean)
                } else {
                    var rem = clean
                    while (rem.length > maxLen) {
                        val cut = rem.lastIndexOf(' ', maxLen).takeIf { it >= 40 } ?: maxLen
                        result.add(rem.substring(0, cut).trim())
                        rem = rem.substring(cut).trim()
                    }
                    if (rem.isNotEmpty()) result.add(rem)
                }
            }
            return result
        }
    }
}
