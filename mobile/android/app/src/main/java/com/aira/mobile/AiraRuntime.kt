package com.aira.mobile

import android.content.Context
import com.aira.mobile.brain.ModelTransferManager
import com.aira.mobile.diagnostics.AiraLogger
import com.aira.mobile.voice.AudioArbitrator
import com.aira.mobile.voice.OfflineSpeechManager
import com.aira.mobile.voice.VoiceOutputManager
import java.io.File

/**
 * Process-wide singleton container so MainActivity, AssistHudActivity,
 * WakeWordService, OverlayHudService, and AiraAccessibilityService all share
 * one logger, one audio arbitrator, one VoiceOutputManager (TTS), one offline
 * Vosk speech manager, one orchestrator, one SQLite v3 database, one LLM engine,
 * and one model transfer manager.
 */
object AiraRuntime {
    val audioArbitrator = AudioArbitrator()

    @Volatile
    private var loggerInstance: AiraLogger? = null

    @Volatile
    private var voiceOutInstance: VoiceOutputManager? = null

    @Volatile
    private var offlineSpeechInstance: OfflineSpeechManager? = null

    @Volatile
    private var orchestratorInstance: AiraOrchestrator? = null

    @Volatile
    private var transfersInstance: ModelTransferManager? = null

    fun logger(context: Context): AiraLogger =
        loggerInstance ?: synchronized(this) {
            loggerInstance ?: AiraLogger(File(context.applicationContext.filesDir, "logs")).also {
                loggerInstance = it
            }
        }

    fun voiceOut(context: Context): VoiceOutputManager =
        voiceOutInstance ?: synchronized(this) {
            val app = context.applicationContext
            voiceOutInstance ?: VoiceOutputManager(app, logger(app)).also {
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
}
