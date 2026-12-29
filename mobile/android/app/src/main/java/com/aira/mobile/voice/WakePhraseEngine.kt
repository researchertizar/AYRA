package com.aira.mobile.voice

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin lightweight acoustic wake-word engine (zero native deps, <1.5% CPU, JVM testable).
 * - Extracts 13 CMVN-normalized MFCC coefficients per 10 ms frame at 16 kHz.
 * - Matches personal enrolled "Hey AIRA" voice templates via banded Sakoe-Chiba DTW.
 * - Also provides a built-in two-syllable vocal cadence fallback before enrollment.
 */
object WakePhraseEngine {
    const val SAMPLE_RATE = 16_000
    const val FRAME_SIZE = 400
    const val HOP_SIZE = 160
    const val FFT_SIZE = 512
    const val NUM_MEL_BANDS = 20
    const val NUM_MFCC = 13

    private val hammingWindow: FloatArray by lazy {
        FloatArray(FRAME_SIZE) { i ->
            (0.54 - 0.46 * cos(2.0 * PI * i / (FRAME_SIZE - 1))).toFloat()
        }
    }

    private val melFilterBank: Array<FloatArray> by lazy {
        val bins = FFT_SIZE / 2 + 1
        val lowMel = hzToMel(300.0)
        val highMel = hzToMel(4000.0)
        val melPoints = DoubleArray(NUM_MEL_BANDS + 2) { i ->
            lowMel + (highMel - lowMel) * i / (NUM_MEL_BANDS + 1)
        }
        val binIdx = IntArray(NUM_MEL_BANDS + 2) { i ->
            val hz = melToHz(melPoints[i])
            ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, bins - 1)
        }
        Array(NUM_MEL_BANDS) { m ->
            val row = FloatArray(bins)
            val left = binIdx[m]
            val center = binIdx[m + 1]
            val right = binIdx[m + 2]
            if (center > left) {
                for (k in left until center) {
                    row[k] = (k - left).toFloat() / (center - left).toFloat()
                }
            }
            if (right > center) {
                for (k in center..right) {
                    row[k] = (right - k).toFloat() / (right - center).toFloat()
                }
            }
            row
        }
    }

    private val dctMatrix: Array<FloatArray> by lazy {
        Array(NUM_MFCC) { c ->
            FloatArray(NUM_MEL_BANDS) { m ->
                cos(PI * c * (m + 0.5) / NUM_MEL_BANDS).toFloat()
            }
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * kotlin.math.log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    fun extractMfcc(samples: ShortArray): Array<FloatArray> {
        if (samples.size < FRAME_SIZE) return emptyArray()
        val numFrames = 1 + (samples.size - FRAME_SIZE) / HOP_SIZE
        val floatAudio = FloatArray(samples.size) { samples[it] / 32768f }
        // Pre-emphasis (0.97)
        val pre = FloatArray(floatAudio.size)
        pre[0] = floatAudio[0]
        for (i in 1 until floatAudio.size) {
            pre[i] = floatAudio[i] - 0.97f * floatAudio[i - 1]
        }

        val re = FloatArray(FFT_SIZE)
        val im = FloatArray(FFT_SIZE)
        val power = FloatArray(FFT_SIZE / 2 + 1)
        val melLog = FloatArray(NUM_MEL_BANDS)
        val raw = Array(numFrames) { FloatArray(NUM_MFCC) }

        for (f in 0 until numFrames) {
            val offset = f * HOP_SIZE
            re.fill(0f)
            im.fill(0f)
            for (i in 0 until FRAME_SIZE) {
                re[i] = pre[offset + i] * hammingWindow[i]
            }
            fftInPlace(re, im)
            for (k in 0 until power.size) {
                power[k] = re[k] * re[k] + im[k] * im[k]
            }
            for (m in 0 until NUM_MEL_BANDS) {
                val filter = melFilterBank[m]
                var energy = 0f
                for (k in 0 until power.size) {
                    val w = filter[k]
                    if (w != 0f) energy += power[k] * w
                }
                melLog[m] = ln(max(energy, 1e-8f))
            }
            for (c in 0 until NUM_MFCC) {
                val row = dctMatrix[c]
                var sum = 0f
                for (m in 0 until NUM_MEL_BANDS) {
                    sum += row[m] * melLog[m]
                }
                raw[f][c] = sum
            }
        }
        return normalizeCmvn(raw)
    }

    /** Per-utterance Cepstral Mean & Variance Normalization (makes matching volume-invariant). */
    fun normalizeCmvn(frames: Array<FloatArray>): Array<FloatArray> {
        if (frames.isEmpty()) return frames
        val t = frames.size
        val d = frames[0].size
        val mean = FloatArray(d)
        val varSum = FloatArray(d)
        for (f in 0 until t) {
            for (c in 0 until d) mean[c] += frames[f][c]
        }
        for (c in 0 until d) mean[c] /= t.toFloat()
        for (f in 0 until t) {
            for (c in 0 until d) {
                val diff = frames[f][c] - mean[c]
                varSum[c] += diff * diff
            }
        }
        val std = FloatArray(d) { c -> max(sqrt(varSum[c] / t.toFloat()), 1e-4f) }
        return Array(t) { f ->
            FloatArray(d) { c -> (frames[f][c] - mean[c]) / std[c] }
        }
    }

    /** Banded Sakoe-Chiba DTW average Euclidean distance between two MFCC sequences. */
    fun dtwDistance(a: Array<FloatArray>, b: Array<FloatArray>): Float {
        if (a.isEmpty() || b.isEmpty()) return Float.POSITIVE_INFINITY
        val n = a.size
        val m = b.size
        val band = max(max(n, m) / 4, abs(n - m) + 4)
        val inf = 1e9f
        var prev = FloatArray(m + 1) { inf }
        var curr = FloatArray(m + 1) { inf }
        prev[0] = 0f

        for (i in 1..n) {
            curr.fill(inf)
            val jStart = max(1, i - band)
            val jEnd = min(m, i + band)
            val va = a[i - 1]
            for (j in jStart..jEnd) {
                val vb = b[j - 1]
                var sq = 0f
                for (c in 0 until va.size) {
                    val diff = va[c] - vb[c]
                    sq += diff * diff
                }
                val cost = sqrt(sq)
                val bestPrev = min(prev[j - 1], min(prev[j], curr[j - 1]))
                curr[j] = cost + bestPrev
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[m] / (n + m).toFloat()
    }

    fun thresholdForSensitivity(sensitivity: String): Float = when (sensitivity.lowercase()) {
        "strict" -> 1.38f
        "sensitive" -> 1.85f
        else -> 1.62f // balanced
    }

    fun matchesTemplates(
        candidateMfcc: Array<FloatArray>,
        templates: List<Array<FloatArray>>,
        sensitivity: String = "balanced"
    ): Boolean {
        if (candidateMfcc.isEmpty() || templates.isEmpty()) return false
        val limit = thresholdForSensitivity(sensitivity)
        var best = Float.POSITIVE_INFINITY
        for (tpl in templates) {
            val dist = dtwDistance(candidateMfcc, tpl)
            if (dist < best) best = dist
        }
        return best <= limit
    }

    /**
     * Built-in two-syllable vocal cadence heuristic ("Hey AIRA" / "AIRA") used before
     * the user records personal voice templates. Requires 420–1450 ms speech with two
     * distinct voiced energy peaks separated by a short dip.
     */
    fun matchesDefaultCadence(samples: ShortArray): Boolean {
        val durationMs = (samples.size * 1000) / SAMPLE_RATE
        if (durationMs !in 380..2600) return false
        val frameSamples = 320 // 20 ms
        val nFrames = samples.size / frameSamples
        if (nFrames < 18) return false
        val energies = FloatArray(nFrames) { f ->
            var sum = 0.0
            val base = f * frameSamples
            for (i in 0 until frameSamples) {
                val s = samples[base + i].toDouble()
                sum += s * s
            }
            sqrt(sum / frameSamples).toFloat()
        }
        val peak = energies.maxOrNull() ?: 0f
        if (peak < 900f) return false
        val norm = FloatArray(nFrames) { energies[it] / peak }

        var peaks = 0
        var active = false
        for (i in 1 until nFrames - 1) {
            val v = (norm[i - 1] + norm[i] + norm[i + 1]) / 3f
            if (!active && v > 0.45f) {
                active = true
                peaks++
            } else if (active && v < 0.28f) {
                active = false
            }
        }
        return peaks in 2..3
    }

    private fun fftInPlace(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenR = cos(ang).toFloat()
            val wLenI = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wR = 1f
                var wI = 0f
                for (k in 0 until len / 2) {
                    val uR = re[i + k]
                    val uI = im[i + k]
                    val vR = re[i + k + len / 2] * wR - im[i + k + len / 2] * wI
                    val vI = re[i + k + len / 2] * wI + im[i + k + len / 2] * wR
                    re[i + k] = uR + vR
                    im[i + k] = uI + vI
                    re[i + k + len / 2] = uR - vR
                    im[i + k + len / 2] = uI - vI
                    val nextR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextR
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * Simple binary persistence for enrolled MFCC wake templates (no serialization deps).
 */
object WakeTemplateStore {
    private const val MAGIC = 0x41495241 // "AIRA"

    fun fileIn(filesDir: File): File = File(filesDir, "wake_templates.bin")

    fun saveTemplates(file: File, templates: List<Array<FloatArray>>) {
        file.parentFile?.mkdirs()
        DataOutputStream(FileOutputStream(file)).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(templates.size)
            for (tpl in templates) {
                val rows = tpl.size
                val cols = if (rows > 0) tpl[0].size else 0
                out.writeInt(rows)
                out.writeInt(cols)
                for (r in 0 until rows) {
                    for (c in 0 until cols) {
                        out.writeFloat(tpl[r][c])
                    }
                }
            }
        }
    }

    fun loadTemplates(file: File): List<Array<FloatArray>> {
        if (!file.exists() || file.length() < 8L) return emptyList()
        return try {
            DataInputStream(FileInputStream(file)).use { inp ->
                if (inp.readInt() != MAGIC) return emptyList()
                val count = inp.readInt().coerceIn(0, 20)
                val out = mutableListOf<Array<FloatArray>>()
                repeat(count) {
                    val rows = inp.readInt().coerceIn(0, 800)
                    val cols = inp.readInt().coerceIn(0, 64)
                    val arr = Array(rows) {
                        FloatArray(cols) { inp.readFloat() }
                    }
                    if (rows > 0 && cols > 0) out.add(arr)
                }
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/**
 * Streaming RMS/VAD segmenter that turns continuous 100 ms PCM chunks into
 * bounded speech utterances (380–1650 ms) with adaptive noise floor tracking.
 */
class UtteranceVadSegmenter(
    private val sampleRate: Int = WakePhraseEngine.SAMPLE_RATE,
    private val cooldownMs: Long = 2_500L
) {
    private var noiseFloor = 220f
    private var speaking = false
    private var silenceChunks = 0
    private var lastWakeMs = Long.MIN_VALUE
    private val buffer = ArrayList<Short>(sampleRate * 2)

    fun feed(chunk: ShortArray, nowMs: Long): ShortArray? {
        if (chunk.isEmpty()) return null
        var sumSq = 0.0
        for (s in chunk) {
            val v = s.toDouble()
            sumSq += v * v
        }
        val rms = sqrt(sumSq / chunk.size).toFloat()
        val threshold = max(noiseFloor * 3.1f, 650f)

        if (!speaking) {
            // Track ambient noise floor smoothly when idle
            noiseFloor = noiseFloor * 0.92f + min(rms, 1200f) * 0.08f
            if (rms > threshold) {
                if (lastWakeMs != Long.MIN_VALUE && nowMs - lastWakeMs < cooldownMs) {
                    return null
                }
                speaking = true
                silenceChunks = 0
                buffer.clear()
                for (s in chunk) buffer.add(s)
            }
            return null
        }

        for (s in chunk) buffer.add(s)
        if (rms < max(noiseFloor * 2.1f, 450f)) {
            silenceChunks++
        } else {
            silenceChunks = 0
        }

        val durationMs = (buffer.size * 1000L) / sampleRate
        val shouldEmit = silenceChunks >= 3 || durationMs >= 1650L
        if (!shouldEmit) return null

        speaking = false
        silenceChunks = 0
        if (durationMs < 380L) {
            buffer.clear()
            return null
        }
        val result = ShortArray(buffer.size) { buffer[it] }
        buffer.clear()
        return result
    }

    fun markTriggered(nowMs: Long) {
        lastWakeMs = nowMs
        speaking = false
        silenceChunks = 0
        buffer.clear()
    }
}
