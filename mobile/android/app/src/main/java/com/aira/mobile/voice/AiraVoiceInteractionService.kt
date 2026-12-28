package com.aira.mobile.voice

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import androidx.core.content.ContextCompat
import com.aira.mobile.hud.OverlayHudService

/** Registers AIRA as a valid Android 12–16 Digital Assistant (ROLE_ASSISTANT). */
class AiraVoiceInteractionService : VoiceInteractionService()

class AiraVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        AiraVoiceInteractionSession(this)
}

class AiraVoiceInteractionSession(
    private val service: VoiceInteractionSessionService
) : VoiceInteractionSession(service) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        ContextCompat.startForegroundService(service, Intent(service, OverlayHudService::class.java))
        hide()
    }
}

/** Required by Android 12–16 so AIRA appears in the Default Digital Assistant picker. */
class AiraRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        ContextCompat.startForegroundService(this, Intent(this, OverlayHudService::class.java))
        listener?.endOfSpeech()
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit
}
