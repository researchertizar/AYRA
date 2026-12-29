package com.aira.mobile.voice

import android.Manifest
import android.app.AlarmManager
import android.app.KeyguardManager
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
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aira.mobile.AiraRuntime
import com.aira.mobile.MainActivity
import com.aira.mobile.R
import com.aira.mobile.actions.PermissionStore
import com.aira.mobile.core.SpeakerAuthStatus
import com.aira.mobile.hud.AssistHudActivity
import com.aira.mobile.hud.OverlayHudService
import org.vosk.Recognizer
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * 24/7 Always-On offline wake-word service tuned for Realme 13 5G (Android 16):
 * - Primary engine: Vosk dynamic grammar-constrained phonetic spotter + fast command words
 *   ("Hey AIRA", "Hey AYRA", "AIRAaaa", "ayrah flashlight", "aira lights on", "close whatsapp").
 * - Front-end conditioning: hardware AGC + NoiseSuppressor + software AudioSignalProcessor
 *   so quiet / low-volume / distant calls trigger reliably.
 * - Zero-gap tail-capture window: plays crisp crystalline JARVIS chime immediately on wake
 *   and stays open up to 1.25s to capture one-breath fast commands without reopening STT.
 * - Survives app swipe-close (ignoring AssistHudActivity dismissals), screen-off Doze, & reboot.
 */
class WakeWordService : Service() {
    @Volatile
    private var stopRequested = false

    @Volatile
    private var paused = false

    @Volatile
    private var templates: List<Array<FloatArray>> = emptyList()

    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockRenewMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val logger = AiraRuntime.logger(this)
        createChannels()
        templates = WakeTemplateStore.loadTemplates(WakeTemplateStore.fileIn(filesDir))

        try {
            val prefs = AiraRuntime.orchestrator(this).permissions
            if (prefs.wakeWordEnabled) {
                prefs.wakeWordEnabled = true
            }
        } catch (_: Exception) {}

        if (!promoteToForeground()) {
            logger.w("WAKE", "Cannot promote WakeWordService to foreground")
            isRunning = false
            stopSelf()
            return
        }

        AiraRuntime.audioArbitrator.registerWakeCallbacks(
            onPause = {
                paused = true
                workerThread?.interrupt()
            },
            onResume = {
                if (!stopRequested) {
                    paused = false
                    updateNotificationText()
                }
            }
        )

        isRunning = true
        logger.i("WAKE", "WakeWordService started (24/7 mode, voskReady=${AiraRuntime.offlineSpeech(this).isReady})")
        AiraRuntime.offlineSpeech(this).ensureVoicePackAsync()
        AiraRuntime.neuralVoice(this).ensureVoicePackAsync()
        startCaptureLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val logger = AiraRuntime.logger(this)
        when (intent?.action) {
            ACTION_STOP -> {
                logger.i("WAKE", "Stop requested — disabling wake & releasing HUD/voice")
                stopRequested = true
                try {
                    AiraRuntime.orchestrator(this).permissions.wakeWordEnabled = false
                } catch (_: Exception) {}
                try {
                    AiraRuntime.voiceOut(this).stop()
                } catch (_: Exception) {}
                try {
                    stopService(Intent(this, OverlayHudService::class.java))
                } catch (_: Exception) {}
                releaseWakeLock()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_WAKE -> {
                paused = true
                workerThread?.interrupt()
                return START_STICKY
            }
            ACTION_RESUME_WAKE -> {
                paused = false
                if (workerThread?.isAlive != true) {
                    startCaptureLoop()
                }
                return START_STICKY
            }
            ACTION_RELOAD_TEMPLATES -> {
                templates = WakeTemplateStore.loadTemplates(WakeTemplateStore.fileIn(filesDir))
                updateNotificationText()
                return START_STICKY
            }
        }

        // Idempotent: don't tear down or spam logs if already running smoothly
        if (isRunning && workerThread?.isAlive == true) {
            paused = false
            return START_STICKY
        }

        if (!promoteToForeground()) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        paused = false
        AiraRuntime.offlineSpeech(this).ensureVoicePackAsync()
        AiraRuntime.neuralVoice(this).ensureVoicePackAsync()
        if (workerThread?.isAlive != true) {
            startCaptureLoop()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Ignore transient AssistHudActivity task removals (fixed false restart storm in logs!)
        val removedClass = rootIntent?.component?.className.orEmpty()
        if (removedClass.contains("AssistHudActivity")) {
            super.onTaskRemoved(rootIntent)
            return
        }
        val logger = AiraRuntime.logger(this)
        val shouldStayAlive = try {
            AiraRuntime.orchestrator(this).permissions.wakeWordEnabled || PermissionStore.isWakeEnabledFromBootStorage(this)
        } catch (_: Exception) {
            PermissionStore.isWakeEnabledFromBootStorage(this)
        }
        if (shouldStayAlive) {
            logger.i("SERVICE", "Main task swiped away (${removedClass.substringAfterLast('.')}) — scheduling 800ms WakeWordService restart")
            scheduleRestart(this, 800L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopRequested = true
        paused = true
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
        AiraRuntime.audioArbitrator.unregisterWakeCallbacks()
        releaseWakeLock()
        try {
            AiraRuntime.logger(this).i("WAKE", "WakeWordService destroyed")
        } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun acquireOrRenewWakeLock() {
        val now = SystemClock.elapsedRealtime()
        if (wakeLock?.isHeld == true && now - lastWakeLockRenewMs < WAKE_LOCK_RENEW_MS) return
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aira:WakeAudioLock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            lastWakeLockRenewMs = now
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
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
        } catch (exc: Throwable) {
            try {
                AiraRuntime.logger(this).e("WAKE", "startForeground failed", exc)
            } catch (_: Exception) {}
            false
        }
    }

    private fun updateNotificationText() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildStandbyNotification())
        } catch (_: Exception) {}
    }

    private fun loadInstalledAppLabels(): List<String> = try {
        AiraRuntime.orchestrator(this).executor.listInstalledApps().map { it.label }
    } catch (_: Exception) {
        emptyList()
    }

    private fun startCaptureLoop() {
        stopRequested = false
        workerThread = thread(name = "aira-wake-engine", priority = Thread.MIN_PRIORITY + 2) {
            val logger = AiraRuntime.logger(this)
            val arbitrator = AiraRuntime.audioArbitrator
            val offlineSpeech = AiraRuntime.offlineSpeech(this)
            val segmenter = UtteranceVadSegmenter()
            val agc = AudioSignalProcessor()
            val vadGate = WakeVadGate()
            val wakeRing = WakeAudioRingBuffer()
            val speakerVerifier = AiraRuntime.speakerVerifier(this)
            val chunkSize = WakePhraseEngine.SAMPLE_RATE / 10 // 100 ms (1600 shorts)
            val minBuf = AudioRecord.getMinBufferSize(
                WakePhraseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSize * 4)

            var voskRecognizer: Recognizer? = null
            var lastWakeTriggerMs = 0L

            try {
                while (!stopRequested) {
                    if (paused || arbitrator.wakePausedForForeground) {
                        releaseWakeLock()
                        try {
                            Thread.sleep(150L)
                        } catch (_: InterruptedException) {
                            if (stopRequested) break
                        }
                        continue
                    }

                    // Yield mic completely to active phone/VoIP calls or other apps recording audio
                    if (DeviceAudioGuard.isInCallOrCommunication(this) ||
                        DeviceAudioGuard.isOtherAppRecordingMic(this)
                    ) {
                        releaseWakeLock()
                        try {
                            Thread.sleep(1000L)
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
                        logger.w("WAKE", "RECORD_AUDIO revoked — stopping WakeWordService")
                        stopSelf()
                        break
                    }

                    if (voskRecognizer == null && offlineSpeech.isReady) {
                        val appNames = loadInstalledAppLabels()
                        voskRecognizer = offlineSpeech.createWakeRecognizer(appNames)
                        if (voskRecognizer != null) {
                            logger.i("WAKE", "Vosk dynamic wake+command engine ACTIVE (AGC on, apps=${appNames.size})")
                            updateNotificationText()
                        }
                    }

                    var recorder: AudioRecord? = null
                    var hwAec: AcousticEchoCanceler? = null
                    var hwAgc: AutomaticGainControl? = null
                    var hwNs: NoiseSuppressor? = null
                    try {
                        acquireOrRenewWakeLock()
                        val activeRecorder = AudioRecord(
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            WakePhraseEngine.SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            minBuf
                        )
                        recorder = activeRecorder
                        if (activeRecorder.state != AudioRecord.STATE_INITIALIZED) {
                            activeRecorder.release()
                            recorder = null
                            Thread.sleep(450L)
                            continue
                        }
                        try {
                            if (AcousticEchoCanceler.isAvailable()) {
                                hwAec = AcousticEchoCanceler.create(activeRecorder.audioSessionId)?.apply { enabled = true }
                            }
                        } catch (_: Throwable) {}
                        try {
                            if (AutomaticGainControl.isAvailable()) {
                                hwAgc = AutomaticGainControl.create(activeRecorder.audioSessionId)?.apply { enabled = true }
                            }
                        } catch (_: Throwable) {}
                        try {
                            if (NoiseSuppressor.isAvailable()) {
                                hwNs = NoiseSuppressor.create(activeRecorder.audioSessionId)?.apply { enabled = true }
                            }
                        } catch (_: Throwable) {}

                        activeRecorder.startRecording()
                        arbitrator.notifyWakeAudioAcquired()
                        vadGate.reset()
                        wakeRing.clearAndZero()

                        val chunk = ShortArray(chunkSize)
                        var pendingWeakAtMs = 0L
                        var speakerBleedFloorRms = 400f
                        var yieldLogged = false

                        while (!stopRequested && !paused && !arbitrator.wakePausedForForeground) {
                            acquireOrRenewWakeLock()
                            if (DeviceAudioGuard.isInCallOrCommunication(this) ||
                                DeviceAudioGuard.isOtherAppRecordingMic(this, activeRecorder.audioSessionId)
                            ) {
                                if (!yieldLogged) {
                                    logger.i("WAKE", "Yielding mic to active call / other app recording")
                                    yieldLogged = true
                                }
                                break
                            }
                            yieldLogged = false

                            val read = activeRecorder.read(chunk, 0, chunk.size)
                            if (read <= 0) {
                                Thread.sleep(25L)
                                continue
                            }

                            val now = System.currentTimeMillis()
                            if (now - lastWakeTriggerMs < WAKE_COOLDOWN_MS) {
                                continue
                            }

                            val sensitivity = try {
                                AiraRuntime.orchestrator(this).permissions.wakeSensitivity
                            } catch (_: Exception) { "balanced" }

                            val speakerMediaPlaying = DeviceAudioGuard.isDeviceLoudspeakerPlayingMedia(this)

                            // Raw RMS check before AGC so loudspeaker videos/music & digital silence don't get amplified into false wakes
                            var rawSumSq = 0.0
                            for (i in 0 until read) {
                                val v = chunk[i].toDouble()
                                rawSumSq += v * v
                            }
                            val rawRms = sqrt(rawSumSq / read).toFloat()

                            val activeVosk = voskRecognizer
                            if (activeVosk != null) {
                                val speechFloor = vadGate.speechFloorRawRms(sensitivity)
                                val postAgcRms = if (!speakerMediaPlaying && (rawRms >= speechFloor * 0.75f || vadGate.isInSpeech)) {
                                    agc.process(chunk, read, sensitivity)
                                } else {
                                    rawRms
                                }
                                wakeRing.append(chunk, read)

                                when (vadGate.onFrame(rawRms, postAgcRms, sensitivity)) {
                                    VadFrameDecision.SKIP_SILENCE -> {
                                        if (speakerMediaPlaying) {
                                            speakerBleedFloorRms = speakerBleedFloorRms * 0.90f + rawRms * 0.10f
                                        }
                                        continue
                                    }
                                    VadFrameDecision.RESET_AFTER_SILENCE -> {
                                        pendingWeakAtMs = 0L
                                        try { activeVosk.reset() } catch (_: Exception) {}
                                        continue
                                    }
                                    VadFrameDecision.FEED_SPEECH -> Unit
                                }

                                val isFinal = activeVosk.acceptWaveForm(chunk, read)
                                val json = if (isFinal) activeVosk.result else activeVosk.partialResult
                                val match = WakePhraseMatcher.extractWakeMatch(
                                    voskJson = json,
                                    sensitivity = sensitivity,
                                    mediaPlayingOnSpeaker = speakerMediaPlaying
                                )
                                if (match != null) {
                                    if (!vadGate.acceptsMatch(match, sensitivity)) {
                                        continue
                                    }
                                    // Loudspeaker video/audio bleed gate: require clear near-field voice above media floor
                                    if (speakerMediaPlaying && vadGate.peakRawRms < maxOf(speakerBleedFloorRms * 2.15f, 1250f)) {
                                        speakerBleedFloorRms = speakerBleedFloorRms * 0.90f + rawRms * 0.10f
                                        continue
                                    }
                                    pendingWeakAtMs = 0L

                                    // Zero-gap tail-capture window: stay open briefly for one-breath commands,
                                    // or release within 220ms if user paused after "Hey AIRA" so SpeechEngine gets mic immediately!
                                    var bestPhrase = match.matchedPhrase
                                    var bestInline = match.trailingCommand
                                    if (!isFinal) {
                                        val tailStart = System.currentTimeMillis()
                                        var lastVoiceMs = tailStart
                                        while (!stopRequested && !paused && !arbitrator.wakePausedForForeground) {
                                            val elapsedTail = System.currentTimeMillis() - tailStart
                                            if (elapsedTail >= TAIL_MAX_MS) break
                                            val tRead = activeRecorder.read(chunk, 0, chunk.size)
                                            if (tRead <= 0) continue
                                            val tRms = if (speakerMediaPlaying) {
                                                var sq = 0.0
                                                for (k in 0 until tRead) sq += chunk[k].toDouble() * chunk[k].toDouble()
                                                sqrt(sq / tRead).toFloat()
                                            } else {
                                                agc.process(chunk, tRead, sensitivity)
                                            }
                                            wakeRing.append(chunk, tRead)
                                            if (tRms > 460f) lastVoiceMs = System.currentTimeMillis()

                                            val tFinal = activeVosk.acceptWaveForm(chunk, tRead)
                                            val tJson = if (tFinal) activeVosk.result else activeVosk.partialResult
                                            val tMatch = WakePhraseMatcher.extractWakeMatch(
                                                voskJson = tJson,
                                                sensitivity = sensitivity,
                                                mediaPlayingOnSpeaker = speakerMediaPlaying
                                            )
                                            if (tMatch != null) {
                                                bestPhrase = tMatch.matchedPhrase
                                                if (tMatch.trailingCommand.length >= bestInline.length) {
                                                    bestInline = tMatch.trailingCommand
                                                }
                                            }
                                            if (tFinal) break
                                            val silenceMs = System.currentTimeMillis() - lastVoiceMs
                                            val silenceCutoff = if (bestInline.isNotEmpty()) 380L else 220L
                                            if (silenceMs >= silenceCutoff) break
                                        }
                                    }

                                    // Owner-Only Neural Speaker Biometric Gate (Stealth Ignore for non-owners!)
                                    val requireOwnerVoice = try {
                                        AiraRuntime.orchestrator(this).permissions.requireOwnerVoice
                                    } catch (_: Exception) { false }
                                    if (requireOwnerVoice && speakerVerifier.isEnrolled && speakerVerifier.isModelReady) {
                                        val wakeClip = wakeRing.snapshotRecent(25_600) // ~1.6s wake + tail speech
                                        val (spkStatus, spkScore) = speakerVerifier.verifyWakeOrCommandPcm(wakeClip)
                                        if (spkStatus == SpeakerAuthStatus.REJECTED) {
                                            logger.w(
                                                "AUTH",
                                                "Stealth-ignored non-owner wake '$bestPhrase' (score=${"%.2f".format(spkScore)}, thresh=${"%.2f".format(speakerVerifier.currentThreshold)})"
                                            )
                                            vadGate.reset()
                                            wakeRing.clearAndZero()
                                            try { activeVosk.reset() } catch (_: Exception) {}
                                            lastWakeTriggerMs = System.currentTimeMillis() - (WAKE_COOLDOWN_MS / 2)
                                            continue
                                        }
                                    }

                                    // Verified owner (or voice lock disabled) -> play crystalline chime & haptic!
                                    HudSoundEffects.playWakeChime()
                                    pulseHaptic()

                                    val matchedPeakRaw = vadGate.peakRawRms.toInt()
                                    val matchedPeakAgc = vadGate.peakAgcRms.toInt()
                                    vadGate.reset()
                                    lastWakeTriggerMs = System.currentTimeMillis()
                                    try { activeVosk.reset() } catch (_: Exception) {}
                                    logger.i(
                                        "WAKE",
                                        "Matched '$bestPhrase' (peakRaw=$matchedPeakRaw, peakAgc=$matchedPeakAgc, media=$speakerMediaPlaying, inline='$bestInline')"
                                    )
                                    paused = true
                                    try { hwAec?.release(); hwAec = null } catch (_: Exception) {}
                                    try { hwAgc?.release(); hwAgc = null } catch (_: Exception) {}
                                    try { hwNs?.release(); hwNs = null } catch (_: Exception) {}
                                    try { activeRecorder.stop() } catch (_: Exception) {}
                                    try { activeRecorder.release() } catch (_: Exception) {}
                                    recorder = null
                                    arbitrator.notifyWakeAudioReleased()
                                    onWakeDetected(bestInline)
                                    break
                                } else {
                                    pendingWeakAtMs = 0L
                                    if (speakerMediaPlaying) {
                                        speakerBleedFloorRms = speakerBleedFloorRms * 0.90f + rawRms * 0.10f
                                    }
                                }
                            } else {
                                // Bootstrap fallback while 39 MB offline voice pack downloads
                                if (speakerMediaPlaying) continue
                                if (!speakerMediaPlaying && rawRms >= 130f) {
                                    agc.process(chunk, read, sensitivity)
                                }
                                val slice = if (read == chunk.size) chunk else chunk.copyOf(read)
                                val utterance = segmenter.feed(slice, now) ?: continue
                                val currentTemplates = templates
                                val triggered = if (currentTemplates.isNotEmpty()) {
                                    val mfcc = WakePhraseEngine.extractMfcc(utterance)
                                    WakePhraseEngine.matchesTemplates(mfcc, currentTemplates, sensitivity)
                                } else {
                                    WakePhraseEngine.matchesDefaultCadence(utterance)
                                }
                                if (triggered) {
                                    segmenter.markTriggered(now)
                                    lastWakeTriggerMs = now
                                    HudSoundEffects.playWakeChime()
                                    pulseHaptic()
                                    logger.i("WAKE", "Matched fallback cadence/DTW trigger")
                                    paused = true
                                    try { hwAec?.release(); hwAec = null } catch (_: Exception) {}
                                    try { hwAgc?.release(); hwAgc = null } catch (_: Exception) {}
                                    try { hwNs?.release(); hwNs = null } catch (_: Exception) {}
                                    try { activeRecorder.stop() } catch (_: Exception) {}
                                    try { activeRecorder.release() } catch (_: Exception) {}
                                    recorder = null
                                    arbitrator.notifyWakeAudioReleased()
                                    onWakeDetected("")
                                    break
                                }
                            }
                        }
                    } catch (_: InterruptedException) {
                        if (stopRequested) break
                    } catch (_: SecurityException) {
                        stopSelf()
                        break
                    } catch (exc: Throwable) {
                        logger.w("WAKE", "Audio loop transient error: ${exc.message}")
                        try { Thread.sleep(280L) } catch (_: InterruptedException) {}
                    } finally {
                        try { hwAec?.release() } catch (_: Exception) {}
                        try { hwAgc?.release() } catch (_: Exception) {}
                        try { hwNs?.release() } catch (_: Exception) {}
                        try { recorder?.stop() } catch (_: Exception) {}
                        try { recorder?.release() } catch (_: Exception) {}
                        arbitrator.notifyWakeAudioReleased()
                    }
                }
            } finally {
                try { voskRecognizer?.close() } catch (_: Exception) {}
                releaseWakeLock()
                arbitrator.notifyWakeAudioReleased()
            }
        }
    }

    private fun onWakeDetected(inlineCommand: String) {
        val logger = AiraRuntime.logger(this)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val isScreenInteractive = pm.isInteractive
        val isLocked = km.isKeyguardLocked
        val canOverlay = Settings.canDrawOverlays(this)

        if (isScreenInteractive && !isLocked && canOverlay) {
            logger.i("HUD", "Summoning windowless OverlayHudService (inline='${inlineCommand.take(40)}')")
            val ov = Intent(this, OverlayHudService::class.java).apply {
                putExtra(OverlayHudService.EXTRA_AUTO_DISMISS, true)
                if (inlineCommand.length >= 2) {
                    putExtra(OverlayHudService.EXTRA_COMMAND, inlineCommand)
                }
            }
            try {
                // Plain startService inside our already-foreground WakeWordService process!
                // Never call startForegroundService here (avoids Android 16 5s FGS timeout kill).
                startService(ov)
                return
            } catch (exc: Throwable) {
                logger.w("HUD", "OverlayHudService launch blocked, falling back to AssistHudActivity", exc)
            }
        }

        logger.i("HUD", "Summoning lockscreen/direct AssistHudActivity (interactive=$isScreenInteractive, locked=$isLocked)")
        val hudIntent = Intent(this, AssistHudActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
            putExtra(AssistHudActivity.EXTRA_WAKE_TRIGGERED, true)
            if (inlineCommand.length >= 2) {
                putExtra(AssistHudActivity.EXTRA_INLINE_COMMAND, inlineCommand)
            }
        }
        try {
            startActivity(hudIntent)
        } catch (exc: Throwable) {
            logger.w("HUD", "Direct startActivity blocked — posting wake fullScreenIntent", exc)
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val pi = PendingIntent.getActivity(
                this,
                302,
                hudIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alert = NotificationCompat.Builder(this, WAKE_ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_aira_orb)
                .setContentTitle("AIRA")
                .setContentText("Listening…")
                .setPriority(NotificationCompat.PRIORITY_MAX)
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
            vibrator.vibrate(VibrationEffect.createOneShot(38L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }

    private fun createChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.wake_notification_channel),
                NotificationManager.IMPORTANCE_MIN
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
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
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
        val modeTxt = if (AiraRuntime.offlineSpeech(this).isReady) {
            "24/7 Offline · Say \"Hey AIRA\" or \"AYRA flashlight\""
        } else {
            "Setting up offline voice engine…"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aira_orb)
            .setContentTitle("AIRA Active")
            .setContentText(modeTxt)
            .setContentIntent(hudPending)
            .addAction(0, "Speak", hudPending)
            .addAction(0, "Open", openPending)
            .addAction(0, "Off", stopPending)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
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
        private const val WAKE_COOLDOWN_MS = 2_000L
        private const val TAIL_MAX_MS = 1_250L
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MS = 8 * 60 * 1000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun ensureRunningIfEnabled(context: Context, reason: String) {
            val app = context.applicationContext
            val enabled = PermissionStore.isWakeEnabledFromBootStorage(app) || try {
                AiraRuntime.orchestrator(app).permissions.wakeWordEnabled
            } catch (_: Exception) {
                false
            }
            if (!enabled || isRunning) return
            val hasMic = ContextCompat.checkSelfPermission(
                app,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) return
            try {
                AiraRuntime.logger(app).i("SERVICE", "Starting WakeWordService (reason=$reason)")
                ContextCompat.startForegroundService(app, Intent(app, WakeWordService::class.java))
            } catch (exc: Throwable) {
                try {
                    AiraRuntime.logger(app).w("SERVICE", "Deferred WakeWordService start ($reason): ${exc.message}")
                } catch (_: Exception) {}
            }
        }

        fun scheduleRestart(context: Context, delayMs: Long) {
            try {
                val app = context.applicationContext
                val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val restartIntent = Intent(app, WakeWordService::class.java)
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(
                        app,
                        707,
                        restartIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                } else {
                    PendingIntent.getService(
                        app,
                        707,
                        restartIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                }
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs,
                    pi
                )
            } catch (_: Exception) {}
        }

        fun sendAction(context: Context, action: String) {
            if (!isRunning) return
            try {
                context.startService(Intent(context, WakeWordService::class.java).setAction(action))
            } catch (_: Exception) {}
        }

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
            val chunk = ShortArray(WakePhraseEngine.SAMPLE_RATE / 20)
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
