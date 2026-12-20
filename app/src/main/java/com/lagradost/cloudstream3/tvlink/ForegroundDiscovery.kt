package com.lagradost.cloudstream3.tvlink

class ForegroundDiscovery(
    private val platform: DiscoveryPlatform,
) : DiscoveryLifecycle {
    private var active = false
    private var closed = false

    override fun update(foreground: Boolean, pairedCount: Int) {
        if (closed) return
        val shouldBrowse = foreground && pairedCount > 0
        if (shouldBrowse == active) return
        if (shouldBrowse) {
            platform.acquireMulticastLock()
            try {
                platform.startBrowse()
                active = true
            } catch (error: Throwable) {
                platform.releaseMulticastLock()
                throw error
            }
        } else {
            stopAndRelease()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (active) stopAndRelease()
    }

    private fun stopAndRelease() {
        active = false
        try {
            platform.stopBrowse()
        } finally {
            platform.releaseMulticastLock()
        }
    }
}
