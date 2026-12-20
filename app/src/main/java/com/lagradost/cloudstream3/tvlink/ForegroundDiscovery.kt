package com.lagradost.cloudstream3.tvlink

class ForegroundDiscovery(
    @Suppress("UNUSED_PARAMETER") private val platform: DiscoveryPlatform,
) : DiscoveryLifecycle {
    override fun update(foreground: Boolean, pairedCount: Int): Unit =
        throw NotImplementedError("TVLINK-RED:browse_foreground_paired_only|multicast_lock_released_on_stop")

    override fun close(): Unit =
        throw NotImplementedError("TVLINK-RED:multicast_lock_released_on_stop")
}
