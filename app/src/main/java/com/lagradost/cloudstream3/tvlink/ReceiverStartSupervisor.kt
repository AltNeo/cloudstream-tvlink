package com.lagradost.cloudstream3.tvlink

internal enum class ReceiverStartOutcome { STARTED, NOT_READY, NULL_SERVICE, FAILED }

internal fun interface StartTimer {
    fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit
}

/**
 * Keeps asking for the receiver service until it really attaches, instead of trusting that one
 * request worked. Requests only while an eligible host is RESUMED and authorized, retries a bounded
 * number of times, and never starts after [cancel] (stop, fence, HOME, selector, account change).
 * Main-thread only.
 */
internal class ReceiverStartSupervisor(
    private val hostReady: () -> Boolean,
    private val isAttached: () -> Boolean,
    private val tryStart: () -> ReceiverStartOutcome,
    private val timer: StartTimer,
    private val log: (String) -> Unit = TvLinkLog::log,
    private val maxAttempts: Int = MAX_ATTEMPTS,
) {
    private var desired = false
    private var attempts = 0
    private var cancelPending: (() -> Unit)? = null

    /** The gate wants a receiver. Starts at once if a host is already resumed. */
    fun request() {
        desired = true
        attempts = 0
        ensure()
    }

    /** Re-evaluate on host resume, runtime configured, or any eligible start. */
    fun ensure() {
        if (!desired) return
        if (isAttached()) {
            clearPending()
            return
        }
        if (cancelPending != null) return
        if (attempts >= maxAttempts) {
            // A new foreground event gets a fresh bounded budget.
            if (!hostReady()) return
            attempts = 0
        }
        attempt()
    }

    fun cancel(reason: String) {
        if (desired || cancelPending != null) log("cancel reason=$reason")
        desired = false
        attempts = 0
        clearPending()
    }

    private fun attempt() {
        if (!hostReady()) {
            log("defer host-not-resumed")
            return
        }
        attempts++
        log("request attempt=$attempts")
        val outcome = try {
            tryStart()
        } catch (error: Throwable) {
            log("result=throw type=${error.javaClass.simpleName}")
            ReceiverStartOutcome.FAILED
        }
        log("result=${outcome.name.lowercase()} attempt=$attempts")
        val delay = if (outcome == ReceiverStartOutcome.STARTED) {
            VERIFY_MILLIS
        } else {
            retryDelay(attempts)
        }
        cancelPending = timer.schedule(delay) { onTimer() }
    }

    private fun onTimer() {
        cancelPending = null
        if (!desired) return
        if (isAttached()) {
            attempts = 0
            return
        }
        if (attempts >= maxAttempts) {
            log("gave-up attempts=$attempts")
            return
        }
        if (!hostReady()) {
            log("pause host-not-resumed")
            return
        }
        attempt()
    }

    private fun clearPending() {
        cancelPending?.invoke()
        cancelPending = null
    }

    companion object {
        const val MAX_ATTEMPTS = 6
        const val VERIFY_MILLIS = 1_500L

        fun retryDelay(attempt: Int): Long =
            (500L shl (attempt - 1).coerceIn(0, 3)).coerceAtMost(4_000L)
    }
}
