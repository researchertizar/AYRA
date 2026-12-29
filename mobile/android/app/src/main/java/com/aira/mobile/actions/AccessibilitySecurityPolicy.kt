package com.aira.mobile.actions

import java.util.Locale

/**
 * Pure-Kotlin security policy guarding Accessibility tree inspection, automated UI typing,
 * and external URL launches so elevated permissions never touch password/PIN/OTP fields
 * or unsafe URI schemes.
 */
object AccessibilitySecurityPolicy {
    private val SENSITIVE_VIEW_ID_TOKENS = listOf(
        "password",
        "passcode",
        "pin_entry",
        "pin_input",
        "otp_input",
        "cvv"
    )

    fun shouldExcludeNode(
        isVisible: Boolean,
        isPassword: Boolean,
        className: String?,
        viewIdResourceName: String?
    ): Boolean {
        if (!isVisible || isPassword) return true
        val viewId = viewIdResourceName?.lowercase(Locale.US).orEmpty()
        if (viewId.isNotEmpty() && SENSITIVE_VIEW_ID_TOKENS.any { viewId.contains(it) }) {
            return true
        }
        val cls = className?.lowercase(Locale.US).orEmpty()
        if (cls.contains("password")) {
            return true
        }
        return false
    }

    fun isSafeWebUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isWhitespace() || it.code < 32 }) return false
        val low = trimmed.lowercase(Locale.US)
        return (low.startsWith("https://") || low.startsWith("http://")) && trimmed.length > 8
    }
}
