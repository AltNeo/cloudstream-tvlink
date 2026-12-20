package com.lagradost.cloudstream3.tvlink

interface DiscoveryPlatform {
    fun acquireMulticastLock()
    fun startBrowse()
    fun stopBrowse()
    fun releaseMulticastLock()
}

interface DiscoveryLifecycle : AutoCloseable {
    fun update(foreground: Boolean, pairedCount: Int)
}
