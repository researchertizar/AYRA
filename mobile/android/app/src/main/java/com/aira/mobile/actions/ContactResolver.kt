package com.aira.mobile.actions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

data class ResolvedContact(
    val displayName: String,
    val phoneNumber: String
)

/**
 * Optional local-only contact lookup for voice commands like "Call Mom" or "WhatsApp Rahul".
 * Never uploads or caches contact lists; runs strictly on-device when READ_CONTACTS is granted.
 */
object ContactResolver {
    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED

    fun normalizePhone(raw: String): String =
        raw.filter { it.isDigit() || it == '+' }

    fun looksLikePhoneNumber(target: String): Boolean {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return false
        val hasLetters = trimmed.any { it.isLetter() }
        val digitCount = trimmed.count { it.isDigit() }
        return !hasLetters && digitCount >= 3
    }

    fun resolve(context: Context, query: String): ResolvedContact? {
        if (!hasPermission(context)) return null
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return null

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        var best: ResolvedContact? = null
        var bestScore = 0

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (nameIdx < 0 || numIdx < 0) return null

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.trim().orEmpty()
                    val numRaw = cursor.getString(numIdx)?.trim().orEmpty()
                    if (name.isEmpty() || numRaw.isEmpty()) continue
                    val normPhone = normalizePhone(numRaw)
                    if (normPhone.length < 3) continue

                    val lowName = name.lowercase()
                    val words = lowName.split(Regex("\\s+"))
                    val score = when {
                        lowName == needle -> 100
                        words.any { it == needle } -> 85
                        lowName.startsWith(needle) -> 75
                        lowName.contains(needle) -> 60
                        else -> 0
                    }
                    if (score > bestScore) {
                        bestScore = score
                        best = ResolvedContact(displayName = name, phoneNumber = normPhone)
                        if (score == 100) break
                    }
                }
            }
        } catch (_: SecurityException) {
            return null
        } catch (_: Exception) {
            return null
        }
        return best
    }
}
