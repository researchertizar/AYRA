package com.aira.mobile.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraRuntime
import com.aira.mobile.MainActivity
import com.aira.mobile.R
import com.aira.mobile.hud.AssistHudActivity
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Low-power, zero-beep background "Hey AIRA" wake-word listener using AudioRecord + MFCC/DTW.
 * - Uses proper Android 14–16 FOREGROUND_SERVICE_TYPE_MICROPHONE
 * - Releases AudioRecord immediately on ACTION_PAUSE_WAKE so the HUD/app gets exclusive mic access
 * - Launches the translucent Siri/JARVIS AssistHudActivity immediately on wake detection
 */
class WakeWordService : Service() {
    @Volatile
    private var stopRequested = false

    @Volatile
    private var paused = false

    @Volatile
    private var templates: List<Array<FloatArray>> = emptyList()

    private var workerThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        templates = WakeTemplateStore.loadTemplates(WakeTemplateStore.fileIn(filesDir))
        if (!promoteToForeground()) {
            isRunning = false
            stopSelf()
            return
        }
        isRunning = true
        startCaptureLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested = true
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_WAKE -> {
                paused = true
                return START_STICKY
            }
            ACTION_RESUME_WAKE -> {
                paused = false
                return START_STICKY
            }
            ACTION_RELOAD_TEMPLATES -> {
                templates = WakeTemplateStore.loadTemplates(WakeTemplateStore.fileIn(filesDir))
                return START_STICKY
            }
        }
        if (!promoteToForeground()) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        paused = false
        if (workerThread?.isAlive != true) {
            startCaptureLoop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopRequested = true
        paused = true
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
        super.onDestroy()
    }

    private fun promoteToForeground(): Boolean {
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) return false
        return try {
            val notif = buildStandbyNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun startCaptureLoop() {
        stopRequested = false
        workerThread = thread(name = "aira-wake-dsp", priority = Thread.MIN_PRIORITY + 1) {
            val segmenter = UtteranceVadSegmenter()
            val chunkSize = WakePhraseEngine.SAMPLE_RATE / 10 // 100 ms (1600 shorts)
            val minBuf = AudioRecord.getMinBufferSize(
                WakePhraseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSize * 4)

            while (!stopRequested) {
                if (paused) {
                    try {
                        Thread.sleep(160L)
                    } catch (_: InterruptedException) {
                        if (stopRequested) break
                    }
                    continue
                }
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasMic) {
                    stopSelf()
                    break
                }

                var recorder: AudioRecord? = null
                try {
                    recorder = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        WakePhraseEngine.SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf
                    )
                    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                        recorder.release()
                        Thread.sleep(500L)
                        continue
                    }
                    recorder.startRecording()
                    val chunk = ShortArray(chunkSize)
                    while (!stopRequested && !paused) {
                        val read = recorder.read(chunk, 0, chunk.size)
                        if (read <= 0) {
                            Thread.sleep(40L)
                            continue
                        }
                        val slice = if (read == chunk.size) chunk else chunk.copyOf(read)
                        val now = System.currentTimeMillis()
                        val utterance = segmenter.feed(slice, now) ?: continue
                        val sensitivity = AiraRuntime.orchestrator(this).permissions.wakeSensitivity
                        val currentTemplates = templates
                        val triggered = if (currentTemplates.isNotEmpty()) {
                            val mfcc = WakePhraseEngine.extractMfcc(utterance)
                            WakePhraseEngine.matchesTemplates(mfcc, currentTemplates, sensitivity)
                        } else {
                            WakePhraseEngine.matchesDefaultCadence(utterance)
                        }
                        if (triggered) {
                            segmenter.markTriggered(now)
                            paused = true
                            onWakeDetected()
                            break
                        }
                    }
                } catch (_: InterruptedException) {
                    if (stopRequested) break
                } catch (_: SecurityException) {
                    stopSelf()
                    break
                } catch (_: Exception) {
                    try { Thread.sleep(300L) } catch (_: InterruptedException) {}
                } finally {
                    try { recorder?.stop() } catch (_: Exception) {}
                    try { recorder?.release() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun onWakeDetected() {
        pulseHaptic()
        val hudIntent = Intent(this, AssistHudActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(AssistHudActivity.EXTRA_WAKE_TRIGGERED, true)
        }
        try {
            startActivity(hudIntent)
        } catch (_: Exception) {
            // Android background activity launch restrictions fallback: post high-priority fullScreenIntent
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val pi = PendingIntent.getActivity(
                this,
                302,
                hudIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alert = NotificationCompat.Builder(this, WAKE_ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aira_orb)
                .setContentTitle("AIRA heard you")
                .setContentText("Tap to speak")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ALERT_ID, alert)
        }
    }

    private fun pulseHaptic() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
            // Optional haptic
        }
    }

    private fun createChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.wake_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                WAKE_ALERT_CHANNEL_ID,
                "AIRA Wake Activation",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }

    private fun buildStandbyNotification(): Notification {
        val hudPending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, AssistHudActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(AssistHudActivity.EXTRA_WAKE_TRIGGERED, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPending = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            2,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val modeTxt = if (templates.isNotEmpty()) {
            "Listening for your trained \"Hey AIRA\""
        } else {
            "Silent standby · Tap Speak or train \"Hey AIRA\""
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aira_orb)
            .setContentTitle("AIRA awake in background")
            .setContentText(modeTxt)
            .setContentIntent(hudPending)
            .addAction(0, "Speak", hudPending)
            .addAction(0, "Open", openPending)
            .addAction(0, "Stop", stopPending)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.aira.mobile.action.STOP_WAKE"
        const val ACTION_PAUSE_WAKE = "com.aira.mobile.action.PAUSE_WAKE"
        const val ACTION_RESUME_WAKE = "com.aira.mobile.action.RESUME_WAKE"
        const val ACTION_RELOAD_TEMPLATES = "com.aira.mobile.action.RELOAD_TEMPLATES"
        private const val CHANNEL_ID = "aira_standby_silent"
        private const val WAKE_ALERT_CHANNEL_ID = "aira_wake_alert"
        private const val NOTIF_ID = 1001
        private const val NOTIF_ALERT_ID = 1003

        @Volatile
        var isRunning: Boolean = false
            private set

        fun sendAction(context: Context, action: String) {
            if (!isRunning) return
            try {
                context.startService(Intent(context, WakeWordService::class.java).setAction(action))
            } catch (_: Exception) {
                // Best effort
            }
        }

        /**
         * Blocking helper (call on Dispatchers.IO) that records one short "Hey AIRA"
         * enrollment utterance while WakeWordService is paused.
         */
        fun recordEnrollmentSample(
            context: Context,
            durationMs: Int = 1500,
            onLevel: (Float) -> Unit
        ): ShortArray {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) throw SecurityException("Microphone permission is required to train wake word.")

            val totalSamples = (WakePhraseEngine.SAMPLE_RATE * durationMs) / 1000
            val chunk = ShortArray(WakePhraseEngine.SAMPLE_RATE / 20) // 50 ms
            val out = ShortArray(totalSamples)
            val minBuf = AudioRecord.getMinBufferSize(
                WakePhraseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunk.size * 4)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WakePhraseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                throw IllegalStateException("Microphone is busy — try again in a second.")
            }
            var offset = 0
            try {
                recorder.startRecording()
                while (offset < totalSamples) {
                    val toRead = minOf(chunk.size, totalSamples - offset)
                    val read = recorder.read(chunk, 0, toRead)
                    if (read <= 0) continue
                    System.arraycopy(chunk, 0, out, offset, read)
                    offset += read
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = chunk[i].toDouble()
                        sumSq += v * v
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    onLevel((rms / 6000f).coerceIn(0f, 1f))
                }
            } finally {
                try { recorder.stop() } catch (_: Exception) {}
                try { recorder.release() } catch (_: Exception) {}
                onLevel(0f)
            }
            return out
        }
    }
}
