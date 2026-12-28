package com.aira.mobile.voice

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.aira.mobile.hud.OverlayHudService

/** Registers AIRA as an optional Android Digital Assistant (Power-button / swipe gesture). */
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
        service.startService(Intent(service, OverlayHudService::class.java))
        hide()
    }
}
