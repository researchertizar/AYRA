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
        """["hey aira","hey ayra","hey ayrah","aira","ayra","ayrah","hey ira","ira","eyra","era","air a","hey era","jarvis","[unk]"]"""

    private val CORE_FAST_COMMAND_WORDS = listOf(
        "flashlight", "torch", "lights", "light", "flash",
        "on", "off", "turn", "it", "this", "that", "switch",
        "open", "close", "exit", "quit", "stop",
        "whatsapp", "telegram", "youtube", "instagram", "camera", "settings",
        "wifi", "bluetooth", "volume", "up", "down", "mute", "max",
        "play", "pause", "next", "previous",
        "go", "home", "back", "scroll", "read", "screen", "screenshot",
        "battery", "time", "date"
    )

    private val PARTIAL_RE = Regex("\"partial\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    private val TEXT_RE = Regex("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

    private val EXPLICIT_MEDIA_SAFE_TOKENS = setOf(
        "hey aira",
        "hey ayra",
        "hey ayrah",
        "hey ira",
        "hey era",
        "jarvis"
    )

    private val STRICT_TOKENS = setOf(
        "hey aira",
        "hey ayra",
        "hey ayrah",
        "aira",
        "ayra",
        "ayrah",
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

    private val WEAK_SINGLE_TOKENS = setOf("ira", "eyra", "era")

    fun isWeakSingleToken(matchedPhrase: String): Boolean = matchedPhrase in WEAK_SINGLE_TOKENS

    /**
     * Builds a compact Vosk grammar JSON combining wake phrases + core fast commands
     * + sanitized installed app names so one-breath calls like "ayrah flashlight" or
     * "hey aira close whatsapp" are captured completely offline without reopening the mic.
     */
    fun buildWakeGrammarJson(extraAppNames: Collection<String> = emptyList()): String {
        val tokens = LinkedHashSet<String>()
        listOf(
            "hey aira", "hey ayra", "hey ayrah",
            "aira", "ayra", "ayrah",
            "hey ira", "ira", "eyra", "era", "air a", "hey era", "jarvis"
        ).forEach { tokens.add(it) }
        CORE_FAST_COMMAND_WORDS.forEach { tokens.add(it) }
        for (app in extraAppNames) {
            val cleaned = app.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val wordCount = cleaned.split(' ').size
            if (cleaned.length in 3..18 && wordCount in 1..2 && tokens.size < 140) {
                tokens.add(cleaned)
            }
        }
        tokens.add("[unk]")
        return tokens.joinToString(prefix = "[", postfix = "]", separator = ",") { "\"$it\"" }
    }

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
     * respecting sensitivity ("strict" | "balanced" | "sensitive") and loudspeaker media playback.
     *
     * When `mediaPlayingOnSpeaker == true`, single-word tokens ("aira", "era", "ira", "eyra")
     * are strictly rejected unless followed by a 2+-word command, preventing video/Reel dialogue
     * from falsely waking AIRA.
     */
    fun extractWakeMatch(
        voskJson: String,
        sensitivity: String = "balanced",
        mediaPlayingOnSpeaker: Boolean = false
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

        val allowed = buildList {
            if (mediaPlayingOnSpeaker) {
                addAll(EXPLICIT_MEDIA_SAFE_TOKENS)
            } else {
                addAll(STRICT_TOKENS)
                if (sens != "strict") {
                    addAll(BALANCED_EXTRA_TOKENS)
                }
            }
        }.sortedByDescending { it.length }

        for (phrase in allowed) {
            val phraseParts = phrase.split(' ')
            val matchStart = findWordSubsequence(collapsedWords, phraseParts)
            if (matchStart >= 0) {
                val afterWords = words.drop(matchStart + phraseParts.size)
                val cleanTrailing = stripLeadingWakeWords(afterWords, allowed)
                // Even in quiet rooms, reject bare standalone "era" unless preceded by "hey" or followed by a command
                if (phrase == "era" && cleanTrailing.isEmpty()) continue
                return WakeMatchResult(
                    matchedPhrase = phrase,
                    trailingCommand = cleanTrailing.joinToString(" "),
                    isPartial = isPartial
                )
            }
        }

        // During loudspeaker media playback, still allow explicit single wake word + 2-word command ("aira close whatsapp")
        if (mediaPlayingOnSpeaker) {
            val strongSingle = listOf("aira", "ayra", "ayrah")
            for (phrase in strongSingle) {
                val matchStart = findWordSubsequence(collapsedWords, listOf(phrase))
                if (matchStart >= 0) {
                    val afterWords = words.drop(matchStart + 1)
                    val cleanTrailing = stripLeadingWakeWords(afterWords, strongSingle)
                    if (cleanTrailing.size >= 2) {
                        return WakeMatchResult(
                            matchedPhrase = phrase,
                            trailingCommand = cleanTrailing.joinToString(" "),
                            isPartial = isPartial
                        )
                    }
                }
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
