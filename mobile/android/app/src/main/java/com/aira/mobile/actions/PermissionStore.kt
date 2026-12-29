package com.aira.mobile.actions

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class AiraPermission(val key: String, val title: String, val description: String) {
    SYSTEM_APPS("system_apps", "Apps & System Controls", "Launch apps, flashlight, alarms, timers, volume, media, settings panels."),
    CALLS_SMS("calls_sms", "Calls, SMS & WhatsApp", "Open pre-filled dialer, SMS, and WhatsApp chats (always asks before sending)."),
    ACCESSIBILITY("accessibility", "Screen Control (Accessibility)", "Tap buttons, scroll, type, screenshot, and read active screen text offline."),
    VISION("vision", "On-Demand Screen Reading", "Inspect the current screen only when you explicitly ask AIRA."),
    CLOUD_FALLBACK("cloud_fallback", "Optional Cloud Brain", "Allow opt-in OpenRouter/Gemini fallback (OFF by default).")
}

/** Pure-Kotlin permission policy (unit-testable on JVM without Android framework). */
class PermissionPolicy(initialGranted: Set<AiraPermission> = setOf(AiraPermission.SYSTEM_APPS, AiraPermission.CALLS_SMS)) {
    private val granted = initialGranted.toMutableSet()

    fun isGranted(permission: AiraPermission): Boolean = granted.contains(permission)

    fun setGranted(permission: AiraPermission, enabled: Boolean) {
        if (enabled) granted.add(permission) else granted.remove(permission)
    }

    fun revokeAll() {
        granted.clear()
    }

    fun snapshot(): Set<AiraPermission> = granted.toSet()
}

class PermissionStore(private val context: Context) {
    private val prefs: SharedPreferences = run {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "aira_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun bootPrefs(): SharedPreferences {
        val dp = context.createDeviceProtectedStorageContext()
        return dp.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun loadGranted(): Set<AiraPermission> {
        val saved = prefs.getStringSet(KEY_PERMS, null)
            ?: return setOf(AiraPermission.SYSTEM_APPS, AiraPermission.CALLS_SMS)
        return AiraPermission.entries.filter { saved.contains(it.key) }.toSet()
    }

    fun isGranted(permission: AiraPermission): Boolean = loadGranted().contains(permission)

    fun setGranted(permission: AiraPermission, enabled: Boolean) {
        val next = loadGranted().toMutableSet()
        if (enabled) next.add(permission) else next.remove(permission)
        prefs.edit().putStringSet(KEY_PERMS, next.map { it.key }.toSet()).apply()
    }

    fun revokeAll() {
        prefs.edit().putStringSet(KEY_PERMS, emptySet()).apply()
    }

    var cloudProvider: String
        get() = prefs.getString(KEY_PROVIDER, "openrouter") ?: "openrouter"
        set(value) = prefs.edit().putString(KEY_PROVIDER, value).apply()

    var cloudModel: String
        get() = prefs.getString(KEY_MODEL, "openai/gpt-4o-mini") ?: "openai/gpt-4o-mini"
        set(value) = prefs.edit().putString(KEY_MODEL, value).apply()

    var cloudApiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_WAKE_ENABLED, value).apply()
            try {
                bootPrefs().edit().putBoolean(KEY_WAKE_ENABLED, value).apply()
            } catch (_: Exception) {
                // Best effort device-protected mirror for LOCKED_BOOT_COMPLETED
            }
        }

    var selectedModelFile: String
        get() = prefs.getString(KEY_SELECTED_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SELECTED_MODEL, value.trim()).apply()

    var wakeSensitivity: String
        get() = prefs.getString(KEY_WAKE_SENSITIVITY, "balanced") ?: "balanced"
        set(value) = prefs.edit().putString(KEY_WAKE_SENSITIVITY, value).apply()

    var preferredLlmBackend: String
        get() = prefs.getString(KEY_LLM_BACKEND, "cpu") ?: "cpu"
        set(value) = prefs.edit().putString(KEY_LLM_BACKEND, value.lowercase()).apply()

    var conversationalFollowUp: Boolean
        get() = prefs.getBoolean(KEY_FOLLOW_UP, true)
        set(value) = prefs.edit().putBoolean(KEY_FOLLOW_UP, value).apply()

    var userName: String
        get() = prefs.getString(KEY_USER_NAME, "Ahayas")?.trim().takeUnless { it.isNullOrEmpty() } ?: "Ahayas"
        set(value) = prefs.edit().putString(KEY_USER_NAME, value.trim().ifEmpty { "Ahayas" }).apply()

    var neuralVoiceId: String
        get() = prefs.getString(KEY_NEURAL_VOICE_ID, "aira_jenny")?.trim().takeUnless { it.isNullOrEmpty() } ?: "aira_jenny"
        set(value) = prefs.edit().putString(KEY_NEURAL_VOICE_ID, value.trim().ifEmpty { "aira_jenny" }).apply()

    companion object {
        const val BOOT_PREFS_NAME = "aira_boot_prefs"
        const val KEY_WAKE_ENABLED = "wake_word_enabled"
        private const val KEY_PERMS = "granted_permissions"
        private const val KEY_PROVIDER = "cloud_provider"
        private const val KEY_MODEL = "cloud_model"
        private const val KEY_API_KEY = "cloud_api_key"
        private const val KEY_SELECTED_MODEL = "selected_model_file"
        private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity"
        private const val KEY_LLM_BACKEND = "preferred_llm_backend"
        private const val KEY_FOLLOW_UP = "conversational_follow_up"
        private const val KEY_USER_NAME = "creator_user_name"
        private const val KEY_NEURAL_VOICE_ID = "neural_voice_id"

        fun isWakeEnabledFromBootStorage(context: Context): Boolean = try {
            val dp = context.createDeviceProtectedStorageContext()
            dp.getSharedPreferences(BOOT_PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAKE_ENABLED, false)
        } catch (_: Exception) {
            false
        }
    }
}
