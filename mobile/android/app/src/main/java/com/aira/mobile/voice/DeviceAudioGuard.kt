package com.aira.mobile.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Coexistence guard ensuring AIRA never interrupts phone calls, VoIP calls,
 * WhatsApp voice notes, camera video recording, or falsely wakes on loudspeaker videos/music.
 */
object DeviceAudioGuard {
    fun isInCallOrCommunication(context: Context): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val mode = am.mode
        mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mode == AudioManager.MODE_CALL_SCREENING)
    } catch (_: Exception) {
        false
    }

    fun isOtherAppRecordingMic(context: Context, ownSessionId: Int = -1): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        am.activeRecordingConfigurations.any { cfg ->
            val session = cfg.clientAudioSessionId
            session != ownSessionId
        }
    } catch (_: Exception) {
        false
    }

    fun isHeadsetConnected(context: Context): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
    } catch (_: Exception) {
        false
    }

    fun isDeviceMediaPlaying(context: Context): Boolean = try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        am.isMusicActive || am.activePlaybackConfigurations.isNotEmpty()
    } catch (_: Exception) {
        false
    }

    fun isDeviceLoudspeakerPlayingMedia(context: Context): Boolean =
        isDeviceMediaPlaying(context) && !isHeadsetConnected(context)
}
