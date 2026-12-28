package com.aira.mobile.actions

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class AiraPermission(val key: String, val title: String, val description: String) {
    SYSTEM_APPS("system_apps", "Apps & System Controls", "Launch apps, flashlight, alarms, timers, volume, media."),
    CALLS_SMS("calls_sms", "Calls, SMS & WhatsApp", "Initiate phone calls, SMS, and WhatsApp chats."),
    ACCESSIBILITY("accessibility", "Screen Control (Accessibility)", "Tap buttons, scroll, type, and navigate inside apps locally."),
    VISION("vision", "On-Demand Screen Vision", "Capture in-memory screenshots when you ask AIRA to see the screen."),
    CLOUD_FALLBACK("cloud_fallback", "Optional Cloud Fallback", "Allow opt-in OpenRouter/Gemini calls (OFF by default).")
}

/** Pure-Kotlin permission policy (unit-testable on JVM without Android framework). */
class PermissionPolicy(initialGranted: Set<AiraPermission> = setOf(AiraPermission.SYSTEM_APPS)) {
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

class PermissionStore(context: Context) {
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

    private val policy = PermissionPolicy(loadGranted())

    private fun loadGranted(): Set<AiraPermission> {
        val saved = prefs.getStringSet(KEY_PERMS, null) ?: return setOf(AiraPermission.SYSTEM_APPS)
        return AiraPermission.entries.filter { saved.contains(it.key) }.toSet()
    }

    fun isGranted(permission: AiraPermission): Boolean = loadGranted().contains(permission)

    fun setGranted(permission: AiraPermission, enabled: Boolean) {
        val next = loadGranted().toMutableSet()
        if (enabled) next.add(permission) else next.remove(permission)
        policy.setGranted(permission, enabled)
        prefs.edit().putStringSet(KEY_PERMS, next.map { it.key }.toSet()).apply()
    }

    fun revokeAll() {
        policy.revokeAll()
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
        set(value) = prefs.edit().putBoolean(KEY_WAKE_ENABLED, value).apply()

    companion object {
        private const val KEY_PERMS = "granted_permissions"
        private const val KEY_PROVIDER = "cloud_provider"
        private const val KEY_MODEL = "cloud_model"
        private const val KEY_API_KEY = "cloud_api_key"
        private const val KEY_WAKE_ENABLED = "wake_word_enabled"
    }
}
