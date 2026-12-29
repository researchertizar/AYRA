package com.aira.mobile.security

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal

/**
 * Native framework Biometric / Device-Credential Strong Authenticator (zero extra Gradle deps,
 * works directly with `ComponentActivity` without requiring `FragmentActivity`).
 *
 * Used to protect Owner Voiceprint enrollment/reset and high-risk approvals (Spec §3, §6.1).
 */
object OwnerDeviceAuthenticator {

    fun isDeviceSecure(context: Context): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isDeviceSecure == true
    }

    fun authenticateOwner(
        activity: Activity,
        title: String = "Verify Owner Identity",
        subtitle: String = "Confirm fingerprint, face, or PIN for AYRA",
        onAuthenticated: () -> Unit,
        onFailed: (String) -> Unit
    ) {
        if (!isDeviceSecure(activity)) {
            // Device has no lockscreen PIN/biometric configured; proceed directly
            onAuthenticated()
            return
        }
        try {
            val builder = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(subtitle)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }

            val prompt = builder.build()
            val cancel = CancellationSignal()
            prompt.authenticate(
                cancel,
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onAuthenticated()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        onFailed(errString?.toString() ?: "Owner verification cancelled.")
                    }

                    override fun onAuthenticationFailed() {
                        // System prompt automatically retries until success or error
                    }
                }
            )
        } catch (exc: Throwable) {
            onFailed("Biometric verification unavailable: ${exc.message}")
        }
    }
}
