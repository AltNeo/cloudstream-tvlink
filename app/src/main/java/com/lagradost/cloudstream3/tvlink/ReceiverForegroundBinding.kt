package com.lagradost.cloudstream3.tvlink

/** Calls receiver actions synchronously from eligible foreground changes. */
internal fun receiverForeground(
    isMainThread: () -> Boolean,
    startReceiver: () -> Unit,
    invalidatePairingOffer: () -> Unit,
    stopReceiver: () -> Unit,
): ReceiverForeground = object : ReceiverForeground {
    private val instances = mutableMapOf<Any, Boolean>()
    private var running = false

    private fun requireMainThread() {
        check(isMainThread()) { "ReceiverForeground must be called on the main thread" }
    }

    private fun hasEligible() = instances.values.any { it }

    private fun stopIfNoEligible() {
        if (running && !hasEligible()) {
            invalidatePairingOffer()
            stopReceiver()
            running = false
        }
    }

    override fun started(instance: Any, host: ReceiverHost, authorized: Boolean) {
        requireMainThread()
        val eligible = authorized && (host == ReceiverHost.MAIN || host == ReceiverHost.SETTINGS)
        instances[instance] = eligible
        if (eligible && !running) {
            startReceiver()
            running = true
        } else {
            stopIfNoEligible()
        }
    }

    override fun stopped(instance: Any) {
        requireMainThread()
        instances.remove(instance)
        stopIfNoEligible()
    }

    override fun fenceAuthorization() {
        requireMainThread()
        instances.clear()
        stopIfNoEligible()
    }
}
