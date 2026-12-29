package com.aira.mobile.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Process-wide microphone ownership coordinator.
 * Guarantees WakeWordService's AudioRecord is 100% stopped and released before
 * any foreground SpeechRecognizer / offline Vosk command capture / voice enrollment opens,
 * eliminating Android ERROR_RECOGNIZER_BUSY (8) race conditions.
 *
 * Pure Kotlin (no android.* imports) so unit tests run directly on JVM.
 */
class AudioArbitrator {
    private val lock = Mutex()

    @Volatile
    var wakeHoldingMic: Boolean = false
        private set

    @Volatile
    var wakePausedForForeground: Boolean = false
        private set

    @Volatile
    private var pauseWakeCallback: (() -> Unit)? = null

    @Volatile
    private var resumeWakeCallback: (() -> Unit)? = null

    @Volatile
    private var releaseWaiter: CompletableDeferred<Unit>? = null

    fun registerWakeCallbacks(onPause: () -> Unit, onResume: () -> Unit) {
        pauseWakeCallback = onPause
        resumeWakeCallback = onResume
    }

    fun unregisterWakeCallbacks() {
        pauseWakeCallback = null
        resumeWakeCallback = null
        notifyWakeAudioReleased()
    }

    fun notifyWakeAudioAcquired() {
        wakeHoldingMic = true
    }

    fun notifyWakeAudioReleased() {
        wakeHoldingMic = false
        releaseWaiter?.complete(Unit)
        releaseWaiter = null
    }

    /**
     * Requests WakeWordService to pause and release its AudioRecord, suspending until
     * release is confirmed (or timeoutMs expires). Returns true if the mic is provably free.
     */
    suspend fun acquireForForegroundCommand(timeoutMs: Long = 750L): Boolean = lock.withLock {
        wakePausedForForeground = true
        if (!wakeHoldingMic) {
            pauseWakeCallback?.invoke()
            return true
        }
        val waiter = CompletableDeferred<Unit>()
        releaseWaiter = waiter
        pauseWakeCallback?.invoke()
        val released = withTimeoutOrNull(timeoutMs) {
            waiter.await()
            true
        } ?: !wakeHoldingMic
        if (!released) {
            releaseWaiter = null
        }
        released
    }

    fun releaseForegroundCommand(shouldResumeWake: Boolean) {
        wakePausedForForeground = false
        if (shouldResumeWake) {
            resumeWakeCallback?.invoke()
        }
    }
}
