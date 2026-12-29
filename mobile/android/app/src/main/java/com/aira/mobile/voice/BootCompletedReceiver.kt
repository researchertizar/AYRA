package com.aira.mobile.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aira.mobile.AiraRuntime
import com.aira.mobile.actions.PermissionStore

/**
 * Restarts AIRA's 24/7 always-on wake service automatically after device reboot
 * (including Direct Boot / LOCKED_BOOT_COMPLETED before first PIN unlock on Android 16)
 * and after APK updates.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return

        val enabledInBootStorage = PermissionStore.isWakeEnabledFromBootStorage(context)
        val enabled = enabledInBootStorage || try {
            AiraRuntime.orchestrator(context).permissions.wakeWordEnabled
        } catch (_: Exception) {
            false
        }
        try {
            AiraRuntime.logger(context).i("BOOT", "Received $action (wakeEnabled=$enabled)")
        } catch (_: Exception) {}

        // Reconcile persistent reminders & dynamic prayer/automation schedules after unlocked boot or app update
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            try {
                AiraRuntime.orchestrator(context).automation.reconcileAll("boot:${action.substringAfterLast('.')}")
            } catch (_: Exception) {}
        }

        if (enabled) {
            WakeWordService.ensureRunningIfEnabled(context, "boot:$action")
        }
    }

    companion object {
        private val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON"
        )
    }
}
