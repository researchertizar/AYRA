package com.aira.mobile.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Lightweight, zero-asset crystalline JARVIS earcons synthesized in memory via AudioTrack.
 * Plays subtle wake chime & confirmation tick (<20 KB, no audio focus theft) so AIRA feels
 * immediately alive even before TTS starts speaking.
 */
object HudSoundEffects {
    private const val SAMPLE_RATE = 24_000

    fun playWakeChime() {
        playToneAsync(
            notes = listOf(523.25 to 55, 783.99 to 75), // C5 -> G5 crisp ascending chime
            gain = 0.20f
        )
    }

    fun playAckTick() {
        playToneAsync(
            notes = listOf(659.25 to 50), // E5 soft confirmation tick
            gain = 0.14f
        )
    }

    private fun playToneAsync(notes: List<Pair<Double, Int>>, gain: Float) {
        thread(name = "aira-earcon", isDaemon = true) {
            try {
                val totalSamples = notes.sumOf { (SAMPLE_RATE * it.second) / 1000 }
                val pcm = ShortArray(totalSamples)
                var offset = 0
                for ((freqHz, durationMs) in notes) {
                    val count = (SAMPLE_RATE * durationMs) / 1000
                    for (i in 0 until count) {
                        val t = i.toDouble() / SAMPLE_RATE
                        val progress = i.toDouble() / count.coerceAtLeast(1)
                        val attack = (progress * 18.0).coerceAtMost(1.0)
                        val decay = exp(-progress * 3.8)
                        val env = attack * decay
                        val fundamental = sin(2.0 * PI * freqHz * t)
                        val overtone = 0.22 * sin(2.0 * PI * freqHz * 2.0 * t)
                        val sample = ((fundamental + overtone) * env * gain * 32767.0)
                            .toInt()
                            .coerceIn(-32767, 32767)
                        pcm[offset + i] = sample.toShort()
                    }
                    offset += count
                }
                val bufBytes = pcm.size * 2
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                val sleepMs = (totalSamples * 1000L) / SAMPLE_RATE + 40L
                Thread.sleep(sleepMs)
                track.release()
            } catch (_: Throwable) {
                // Best-effort earcon — never disrupt wake or STT flow
            }
        }
    }
}
