package com.aira.mobile.voice

import java.util.Locale

data class WakeMatchResult(
    val matchedPhrase: String,
    val trailingCommand: String,
    val isPartial: Boolean
)

/**
 * Pure-Kotlin fuzzy phonetic wake-phrase matcher for Vosk grammar-constrained KWS.
 * Zero org.json dependency so unit tests run directly on JVM.
 *
 * Acoustic HMM self-loops in Vosk naturally collapse stretched vowels
 * ("AIRAaaa", "AYRAaaa", "heyyy airaaa") into the grammar tokens below without training.
 */
object WakePhraseMatcher {
    const val VOSK_WAKE_GRAMMAR_JSON =
        """["hey aira","hey ayra","aira","ayra","hey ira","ira","eyra","era","air a","hey era","jarvis","[unk]"]"""

    private val PARTIAL_RE = Regex("\"partial\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    private val TEXT_RE = Regex("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

    private val STRICT_TOKENS = setOf(
        "hey aira",
        "hey ayra",
        "aira",
        "ayra",
        "hey ira",
        "hey era",
        "jarvis"
    )

    private val BALANCED_EXTRA_TOKENS = setOf(
        "ira",
        "eyra",
        "air a",
        "era"
    )

    /** Parses a Vosk `partialResult` or `result` JSON string into plain text. */
    fun extractHypothesis(voskJson: String): Pair<String, Boolean> {
        TEXT_RE.find(voskJson)?.let {
            return unescapeJson(it.groupValues[1]).trim() to false
        }
        PARTIAL_RE.find(voskJson)?.let {
            return unescapeJson(it.groupValues[1]).trim() to true
        }
        return "" to true
    }

    /**
     * Checks a Vosk JSON hypothesis against allowed AIRA / AYRA phonetic variants
     * respecting sensitivity ("strict" | "balanced" | "sensitive").
     */
    fun extractWakeMatch(
        voskJson: String,
        sensitivity: String = "balanced"
    ): WakeMatchResult? {
        val (raw, isPartial) = extractHypothesis(voskJson)
        if (raw.isEmpty()) return null
        val cleaned = raw
            .lowercase(Locale.US)
            .replace("[unk]", " ")
            .replace(Regex("[^a-z\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return null

        val sens = sensitivity.lowercase(Locale.US)
        val words = cleaned.split(' ').filter { it.isNotEmpty() }
        val collapsedWords = words.map { collapseElongations(it) }

        // Allow exact/contains match on multi-word phrases first, then single tokens
        val allowed = buildList {
            addAll(STRICT_TOKENS)
            if (sens != "strict") {
                addAll(BALANCED_EXTRA_TOKENS)
            }
        }.sortedByDescending { it.length }

        for (phrase in allowed) {
            val phraseParts = phrase.split(' ')
            val matchStart = findWordSubsequence(collapsedWords, phraseParts)
            if (matchStart >= 0) {
                val afterWords = words.drop(matchStart + phraseParts.size)
                val cleanTrailing = stripLeadingWakeWords(afterWords, allowed)
                return WakeMatchResult(
                    matchedPhrase = phrase,
                    trailingCommand = cleanTrailing.joinToString(" "),
                    isPartial = isPartial
                )
            }
        }
        return null
    }

    private fun findWordSubsequence(haystack: List<String>, needle: List<String>): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (i in 0..(haystack.size - needle.size)) {
            var ok = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    ok = false
                    break
                }
            }
            if (ok) return i
        }
        return -1
    }

    private fun stripLeadingWakeWords(words: List<String>, tokens: List<String>): List<String> {
        var idx = 0
        val collapsed = words.map { collapseElongations(it) }
        while (idx < words.size) {
            var matchedLen = 0
            for (t in tokens) {
                val parts = t.split(' ')
                if (idx + parts.size <= collapsed.size) {
                    var ok = true
                    for (j in parts.indices) {
                        if (collapsed[idx + j] != parts[j]) {
                            ok = false
                            break
                        }
                    }
                    if (ok && parts.size > matchedLen) {
                        matchedLen = parts.size
                    }
                }
            }
            if (matchedLen == 0) break
            idx += matchedLen
        }
        return words.drop(idx)
    }

    private fun collapseElongations(text: String): String {
        if (text.length < 3) return text
        val sb = StringBuilder(text.length)
        var prev = '\u0000'
        for (ch in text) {
            if (ch == ' ' || ch != prev) {
                sb.append(ch)
                prev = ch
            }
        }
        return sb.toString()
    }

    private fun unescapeJson(value: String): String =
        value
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
}
