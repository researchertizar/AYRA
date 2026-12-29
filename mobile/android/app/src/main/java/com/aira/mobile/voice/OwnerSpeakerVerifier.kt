package com.aira.mobile.voice

import android.content.Context
import com.aira.mobile.core.SpeakerAuthStatus
import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.security.EncryptedEnvelope
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class CalibratedOwnerVoiceProfile(
    val centroid: FloatArray,
    val samples: List<FloatArray>,
    val threshold: Float,
    val uncertainMargin: Float = 0.08f,
    val enrolledAtMs: Long = System.currentTimeMillis()
)

/**
 * Pure-Kotlin vector math & threshold calibration for Neural Speaker Verification (JVM unit-testable).
 */
object SpeakerMath {
    fun l2Normalize(vec: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vec) sumSq += v.toDouble() * v.toDouble()
        val norm = sqrt(sumSq).toFloat()
        if (norm < 1e-7f) return FloatArray(vec.size)
        return FloatArray(vec.size) { vec[it] / norm }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            na += va * va
            nb += vb * vb
        }
        val denom = sqrt(na * nb)
        return if (denom < 1e-8) 0f else (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun calibrateOwnerProfile(
        rawEmbeddings: List<FloatArray>,
        sensitivity: String = "balanced"
    ): CalibratedOwnerVoiceProfile {
        require(rawEmbeddings.isNotEmpty()) { "At least one voice embedding is required." }
        val normalized = rawEmbeddings.map { l2Normalize(it) }
        val dim = normalized[0].size
        val sum = FloatArray(dim)
        for (emb in normalized) {
            for (i in 0 until dim) sum[i] += emb[i]
        }
        val centroid = l2Normalize(sum)

        var minIntra = 1.0f
        if (normalized.size >= 2) {
            for (i in normalized.indices) {
                val sim = cosineSimilarity(normalized[i], centroid)
                minIntra = min(minIntra, sim)
            }
        } else {
            minIntra = 0.74f
        }

        val sensBias = when (sensitivity.lowercase(Locale.US)) {
            "strict" -> 0.04f
            "sensitive" -> -0.04f
            else -> 0.0f
        }
        val calibratedThreshold = ((minIntra - 0.16f) + sensBias).coerceIn(0.50f, 0.72f)
        return CalibratedOwnerVoiceProfile(
            centroid = centroid,
            samples = normalized,
            threshold = calibratedThreshold,
            uncertainMargin = 0.08f
        )
    }

    fun evaluateCandidate(
        candidateRaw: FloatArray,
        profile: CalibratedOwnerVoiceProfile
    ): Pair<SpeakerAuthStatus, Float> {
        val cand = l2Normalize(candidateRaw)
        var best = cosineSimilarity(cand, profile.centroid)
        for (sample in profile.samples) {
            best = max(best, cosineSimilarity(cand, sample))
        }
        val status = when {
            best >= profile.threshold -> SpeakerAuthStatus.VERIFIED_OWNER
            best >= (profile.threshold - profile.uncertainMargin) -> SpeakerAuthStatus.UNCERTAIN
            else -> SpeakerAuthStatus.REJECTED
        }
        return status to best
    }

    fun serializeProfile(profile: CalibratedOwnerVoiceProfile): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(MAGIC)
            d.writeFloat(profile.threshold)
            d.writeFloat(profile.uncertainMargin)
            d.writeLong(profile.enrolledAtMs)
            d.writeInt(profile.centroid.size)
            for (v in profile.centroid) d.writeFloat(v)
            d.writeInt(profile.samples.size)
            for (s in profile.samples) {
                d.writeInt(s.size)
                for (v in s) d.writeFloat(v)
            }
        }
        return out.toByteArray()
    }

    fun deserializeProfile(bytes: ByteArray): CalibratedOwnerVoiceProfile? = try {
        DataInputStream(ByteArrayInputStream(bytes)).use { d ->
            if (d.readInt() != MAGIC) return null
            val thresh = d.readFloat()
            val margin = d.readFloat()
            val ts = d.readLong()
            val dim = d.readInt().coerceIn(1, 2048)
            val centroid = FloatArray(dim) { d.readFloat() }
            val count = d.readInt().coerceIn(1, 12)
            val samples = List(count) {
                val sDim = d.readInt().coerceIn(1, 2048)
                FloatArray(sDim) { d.readFloat() }
            }
            CalibratedOwnerVoiceProfile(centroid, samples, thresh, margin, ts)
        }
    } catch (_: Exception) {
        null
    }

    private const val MAGIC = 0x41595253 // "AYRS"
}

/**
 * Circular 16 kHz PCM ring buffer preserving the last `capacitySamples` (~1.8s) of audio
 * so the wake utterance ("Hey AYRA...") can be speaker-verified immediately with zero latency.
 */
class WakeAudioRingBuffer(private val capacitySamples: Int = 28_800) {
    private val ring = ShortArray(capacitySamples)
    private var writePos = 0
    private var filled = 0

    fun append(chunk: ShortArray, count: Int) {
        val n = count.coerceIn(0, chunk.size)
        for (i in 0 until n) {
            ring[writePos] = chunk[i]
            writePos = (writePos + 1) % capacitySamples
            if (filled < capacitySamples) filled++
        }
    }

    fun snapshotRecent(maxSamples: Int = capacitySamples): ShortArray {
        val take = min(filled, maxSamples.coerceAtMost(capacitySamples))
        if (take <= 0) return ShortArray(0)
        val out = ShortArray(take)
        var idx = (writePos - take + capacitySamples) % capacitySamples
        for (i in 0 until take) {
            out[i] = ring[idx]
            idx = (idx + 1) % capacitySamples
        }
        return out
    }

    fun clearAndZero() {
        ring.fill(0)
        writePos = 0
        filled = 0
    }
}

sealed interface SpeakerModelState {
    data object NotInstalled : SpeakerModelState
    data class Downloading(val progress: Float, val detail: String) : SpeakerModelState
    data object Ready : SpeakerModelState
    data class Error(val message: String) : SpeakerModelState
}

/**
 * Local Neural Speaker Verification Gateway (Spec §3, §6.1).
 *
 * - Model: NVIDIA NeMo SpeakerNet ONNX (`nemo_en_speakerverification_speakernet.onnx`, 22.3 MB, Apache-2.0)
 * - Verified against pinned SHA-256 (`d204dc8aac0014b8543f05fc8e310510c7022bc65b6452c203ec205ef7a66b23`) before load.
 * - Embeddings encrypted via `EncryptedEnvelope` (`AndroidKeyStore` AES-256-GCM); raw enrollment audio is zeroed immediately.
 */
class OwnerSpeakerVerifier(
    context: Context,
    private val logger: AiraLogger,
    private val crypto: EncryptedEnvelope = EncryptedEnvelope()
) {
    private val appContext = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var downloadJob: Job? = null

    @Volatile
    private var extractor: SpeakerEmbeddingExtractor? = null

    @Volatile
    private var cachedProfile: CalibratedOwnerVoiceProfile? = loadEncryptedProfile()

    @Volatile
    var lastWakeStatus: SpeakerAuthStatus = SpeakerAuthStatus.NOT_ENROLLED
        private set

    @Volatile
    var lastWakeScore: Float = 0f
        private set

    @Volatile
    var lastVerifiedAtMs: Long = 0L
        private set

    private val _modelState = MutableStateFlow<SpeakerModelState>(
        if (isModelVerifiedOnDisk()) SpeakerModelState.Ready else SpeakerModelState.NotInstalled
    )
    val modelState: StateFlow<SpeakerModelState> = _modelState.asStateFlow()

    val isModelReady: Boolean
        get() = isModelVerifiedOnDisk()

    val isEnrolled: Boolean
        get() = cachedProfile != null

    val enrolledSampleCount: Int
        get() = cachedProfile?.samples?.size ?: 0

    val currentThreshold: Float
        get() = cachedProfile?.threshold ?: 0.58f

    private fun speakerDir(): File = File(appContext.filesDir, "speaker-id").apply { mkdirs() }
    private fun modelFile(): File = File(speakerDir(), "speakernet.onnx")
    private fun profileFile(): File = File(speakerDir(), "owner_voiceprint.enc")

    private fun isModelVerifiedOnDisk(): Boolean {
        val f = modelFile()
        return f.isFile && f.length() == EXPECTED_MODEL_BYTES
    }

    fun ensureModelAsync() {
        if (isModelVerifiedOnDisk()) {
            _modelState.value = SpeakerModelState.Ready
            return
        }
        if (downloadJob?.isActive == true) return
        downloadJob = ioScope.launch {
            downloadAndVerifyModel()
        }
    }

    private fun downloadAndVerifyModel() {
        val partFile = File(speakerDir(), "speakernet.onnx.part")
        val target = modelFile()
        try {
            logger.i("SPEAKER_ID", "Downloading 22 MB NeMo SpeakerNet biometric model…")
            _modelState.value = SpeakerModelState.Downloading(0.03f, "Connecting…")

            var currentUrl = URL(MODEL_URL)
            var conn: HttpURLConnection? = null
            var hops = 0
            while (hops < 6) {
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
                    throw SecurityException("Insecure speaker model URL rejected.")
                }
                val c = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 35_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "AYRA-Mobile/5.0")
                }
                val code = c.responseCode
                if (code in 301..308) {
                    val loc = c.getHeaderField("Location").orEmpty()
                    c.disconnect()
                    currentUrl = URL(currentUrl, loc)
                    hops++
                    continue
                }
                if (code !in 200..299) {
                    c.disconnect()
                    throw IllegalStateException("HTTP $code downloading speaker model")
                }
                conn = c
                break
            }
            val activeConn = conn ?: throw IllegalStateException("Too many redirects")
            val sha = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastEmit = 0L

            activeConn.inputStream.use { inp ->
                FileOutputStream(partFile).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sha.update(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 160L) {
                            lastEmit = now
                            val pct = (downloaded.toFloat() / EXPECTED_MODEL_BYTES.toFloat()).coerceIn(0.03f, 0.94f)
                            val mb = downloaded / (1024 * 1024)
                            _modelState.value = SpeakerModelState.Downloading(pct, "$mb / 22 MB")
                        }
                    }
                }
            }
            activeConn.disconnect()

            val digestHex = sha.digest().joinToString("") { "%02x".format(it) }
            if (downloaded != EXPECTED_MODEL_BYTES || !digestHex.equals(EXPECTED_SHA256, ignoreCase = true)) {
                partFile.delete()
                throw SecurityException("Speaker model SHA-256 mismatch (got ${digestHex.take(12)}…)")
            }

            if (target.exists()) target.delete()
            if (!partFile.renameTo(target)) {
                throw IllegalStateException("Failed to finalize verified speaker model")
            }
            _modelState.value = SpeakerModelState.Ready
            logger.i("SPEAKER_ID", "Verified NeMo SpeakerNet model SHA-256 OK (22.3 MB)")
        } catch (exc: Throwable) {
            try { partFile.delete() } catch (_: Exception) {}
            _modelState.value = SpeakerModelState.Error("Speaker model failed: ${exc.message}")
            logger.e("SPEAKER_ID", "Speaker model download/verify error", exc)
        }
    }

    private fun getOrLoadExtractor(): SpeakerEmbeddingExtractor? = synchronized(lock) {
        extractor?.let { return it }
        if (!isModelVerifiedOnDisk()) return null
        return try {
            val cfg = SpeakerEmbeddingExtractorConfig(
                model = modelFile().absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu"
            )
            SpeakerEmbeddingExtractor(assetManager = null, config = cfg).also {
                extractor = it
                logger.i("SPEAKER_ID", "Loaded SpeakerEmbeddingExtractor (dim=${it.dim()})")
            }
        } catch (exc: Throwable) {
            logger.e("SPEAKER_ID", "Failed to load SpeakerEmbeddingExtractor", exc)
            null
        }
    }

    fun extractEmbeddingFromPcm(pcm16k: ShortArray): FloatArray? {
        if (pcm16k.size < 8_000) return null // require >= 0.5s speech
        val ext = getOrLoadExtractor() ?: return null
        val floats = FloatArray(pcm16k.size) { pcm16k[it] / 32768f }
        val stream = try { ext.createStream() } catch (_: Throwable) { null } ?: run {
            floats.fill(0f)
            return null
        }
        return try {
            stream.acceptWaveform(floats, WakePhraseEngine.SAMPLE_RATE)
            stream.inputFinished()
            if (!ext.isReady(stream)) null
            else SpeakerMath.l2Normalize(ext.compute(stream))
        } catch (exc: Throwable) {
            logger.w("SPEAKER_ID", "Embedding compute failed: ${exc.message}")
            null
        } finally {
            floats.fill(0f)
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    /**
     * Enrolls 3–5 owner voice samples, encrypts embeddings via Android Keystore AES-256-GCM,
     * and zeroes all raw PCM samples immediately.
     */
    fun enrollOwnerSamples(pcmClips: List<ShortArray>, sensitivity: String = "balanced"): CalibratedOwnerVoiceProfile {
        val embeddings = ArrayList<FloatArray>(pcmClips.size)
        for (clip in pcmClips) {
            try {
                val emb = extractEmbeddingFromPcm(clip)
                if (emb != null && emb.isNotEmpty()) {
                    embeddings.add(emb)
                }
            } finally {
                clip.fill(0)
            }
        }
        if (embeddings.size < 2) {
            throw IllegalStateException("Need at least 2 clear voice samples (make sure 22 MB Speaker Biometric Pack is ready).")
        }
        val profile = SpeakerMath.calibrateOwnerProfile(embeddings, sensitivity)
        val rawBytes = SpeakerMath.serializeProfile(profile)
        val encEnvelope = crypto.encryptBytes(rawBytes, AAD_SCOPE)
        rawBytes.fill(0)
        profileFile().writeText(encEnvelope, Charsets.UTF_8)
        cachedProfile = profile
        lastWakeStatus = SpeakerAuthStatus.VERIFIED_OWNER
        lastWakeScore = 1.0f
        lastVerifiedAtMs = System.currentTimeMillis()
        logger.i("SPEAKER_ID", "Enrolled owner voiceprint (${embeddings.size} embeddings, threshold=${"%.2f".format(profile.threshold)})")
        return profile
    }

    fun verifyWakeOrCommandPcm(pcm16k: ShortArray): Pair<SpeakerAuthStatus, Float> {
        val profile = cachedProfile ?: return (SpeakerAuthStatus.NOT_ENROLLED to 0f)
        val emb = try {
            extractEmbeddingFromPcm(pcm16k)
        } finally {
            pcm16k.fill(0)
        }
        if (emb == null) {
            lastWakeStatus = SpeakerAuthStatus.UNCERTAIN
            lastWakeScore = 0f
            lastVerifiedAtMs = System.currentTimeMillis()
            return SpeakerAuthStatus.UNCERTAIN to 0f
        }
        val (status, score) = SpeakerMath.evaluateCandidate(emb, profile)
        lastWakeStatus = status
        lastWakeScore = score
        lastVerifiedAtMs = System.currentTimeMillis()
        return status to score
    }

    fun recentSessionSpeakerStatus(nowMs: Long = System.currentTimeMillis()): Pair<SpeakerAuthStatus, Float> {
        if (!isEnrolled) return SpeakerAuthStatus.NOT_ENROLLED to 0f
        if (nowMs - lastVerifiedAtMs <= 45_000L) {
            return lastWakeStatus to lastWakeScore
        }
        return SpeakerAuthStatus.UNCERTAIN to 0f
    }

    fun clearOwnerProfile() {
        cachedProfile = null
        lastWakeStatus = SpeakerAuthStatus.NOT_ENROLLED
        lastWakeScore = 0f
        try { profileFile().delete() } catch (_: Exception) {}
        logger.i("SPEAKER_ID", "Cleared enrolled owner voiceprint")
    }

    private fun loadEncryptedProfile(): CalibratedOwnerVoiceProfile? {
        val f = profileFile()
        if (!f.isFile) return null
        return try {
            val env = f.readText(Charsets.UTF_8).trim()
            val raw = crypto.decryptBytes(env, AAD_SCOPE) ?: return null
            val prof = SpeakerMath.deserializeProfile(raw)
            raw.fill(0)
            prof
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/nemo_en_speakerverification_speakernet.onnx"
        const val EXPECTED_MODEL_BYTES = 23_411_863L
        const val EXPECTED_SHA256 = "d204dc8aac0014b8543f05fc8e310510c7022bc65b6452c203ec205ef7a66b23"
        const val MODEL_LICENSE = "Apache-2.0 (NVIDIA NeMo SpeakerNet)"
        private const val AAD_SCOPE = "speaker_profile:owner_v1"
    }
}
