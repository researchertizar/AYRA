package com.aira.mobile.voice

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import com.aira.mobile.hud.AssistHudActivity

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
        val hud = Intent(service, AssistHudActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(AssistHudActivity.EXTRA_WAKE_TRIGGERED, true)
        }
        try {
            service.startActivity(hud)
        } catch (_: Exception) {
            startAssistantActivity(hud)
        }
        hide()
    }
}

/** Required by Android 12–16 so AIRA appears in the Default Digital Assistant picker. */
class AiraRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        val hud = Intent(this, AssistHudActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(AssistHudActivity.EXTRA_WAKE_TRIGGERED, true)
        }
        startActivity(hud)
        listener?.endOfSpeech()
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit
}
