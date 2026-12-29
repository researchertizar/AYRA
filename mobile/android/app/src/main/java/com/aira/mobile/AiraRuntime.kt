package com.aira.mobile

import android.content.Context
import android.content.Intent
import com.aira.mobile.brain.ModelTransferManager
import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.hud.OverlayHudService
import com.aira.mobile.voice.AudioArbitrator
import com.aira.mobile.voice.NeuralVoiceManager
import com.aira.mobile.voice.OfflineSpeechManager
import com.aira.mobile.voice.OwnerSpeakerVerifier
import com.aira.mobile.voice.VoiceOutputManager
import com.aira.mobile.voice.WakeWordService
import java.io.File

/**
 * Process-wide singleton container so MainActivity, AssistHudActivity,
 * WakeWordService, OverlayHudService, and AiraAccessibilityService all share
 * one crash-hardened logger, one audio arbitrator, one NeuralVoiceManager + VoiceOutputManager,
 * one offline Vosk speech manager, one orchestrator, one SQLite v3 database, one LLM engine,
 * and one model transfer manager.
 */
object AiraRuntime {
    val audioArbitrator = AudioArbitrator()

    @Volatile
    private var loggerInstance: AiraLogger? = null

    @Volatile
    private var neuralVoiceInstance: NeuralVoiceManager? = null

    @Volatile
    private var voiceOutInstance: VoiceOutputManager? = null

    @Volatile
    private var offlineSpeechInstance: OfflineSpeechManager? = null

    @Volatile
    private var speakerVerifierInstance: OwnerSpeakerVerifier? = null

    @Volatile
    private var orchestratorInstance: AiraOrchestrator? = null

    @Volatile
    private var transfersInstance: ModelTransferManager? = null

    fun logger(context: Context): AiraLogger =
        loggerInstance ?: synchronized(this) {
            loggerInstance ?: AiraLogger(File(context.applicationContext.filesDir, "logs")).also {
                it.installGlobalCrashHandler()
                loggerInstance = it
            }
        }

    fun neuralVoice(context: Context): NeuralVoiceManager =
        neuralVoiceInstance ?: synchronized(this) {
            val app = context.applicationContext
            neuralVoiceInstance ?: NeuralVoiceManager(app, logger(app)).also {
                neuralVoiceInstance = it
            }
        }

    fun voiceOut(context: Context): VoiceOutputManager =
        voiceOutInstance ?: synchronized(this) {
            val app = context.applicationContext
            voiceOutInstance ?: VoiceOutputManager(app, logger(app), neuralVoice(app)).also {
                voiceOutInstance = it
            }
        }

    fun offlineSpeech(context: Context): OfflineSpeechManager =
        offlineSpeechInstance ?: synchronized(this) {
            val app = context.applicationContext
            offlineSpeechInstance ?: OfflineSpeechManager(app, logger(app)).also {
                offlineSpeechInstance = it
            }
        }

    fun speakerVerifier(context: Context): OwnerSpeakerVerifier =
        speakerVerifierInstance ?: synchronized(this) {
            val app = context.applicationContext
            speakerVerifierInstance ?: OwnerSpeakerVerifier(app, logger(app)).also {
                speakerVerifierInstance = it
            }
        }

    fun orchestrator(context: Context): AiraOrchestrator =
        orchestratorInstance ?: synchronized(this) {
            val app = context.applicationContext
            orchestratorInstance ?: AiraOrchestrator(app, logger(app)).also {
                orchestratorInstance = it
            }
        }

    fun transfers(context: Context): ModelTransferManager =
        transfersInstance ?: synchronized(this) {
            val app = context.applicationContext
            transfersInstance ?: ModelTransferManager(app, orchestrator(app).llm.modelsDir()).also {
                transfersInstance = it
            }
        }

    /**
     * Immediate 1-tap hardware & overlay kill switch:
     * halts active TTS, disables & stops 24/7 wake word, dismisses any floating overlay HUD,
     * releases mic arbitration locks, and unloads on-device LLM RAM.
     */
    fun emergencyStopAll(context: Context) {
        val app = context.applicationContext
        val log = logger(app)
        log.w("SECURITY", "Emergency Stop All triggered — releasing mic, HUD, voice, and wake services")
        try {
            orchestrator(app).permissions.wakeWordEnabled = false
        } catch (_: Exception) {}
        try {
            voiceOutInstance?.stop()
        } catch (_: Exception) {}
        try {
            neuralVoiceInstance?.stop()
        } catch (_: Exception) {}
        try {
            app.stopService(Intent(app, OverlayHudService::class.java))
        } catch (_: Exception) {}
        try {
            app.stopService(Intent(app, WakeWordService::class.java))
        } catch (_: Exception) {}
        try {
            audioArbitrator.releaseForegroundCommand(shouldResumeWake = false)
            audioArbitrator.notifyWakeAudioReleased()
        } catch (_: Exception) {}
        try {
            orchestratorInstance?.unloadLlm()
        } catch (_: Exception) {}
    }
}
