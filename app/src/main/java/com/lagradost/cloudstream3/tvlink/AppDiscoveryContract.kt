package com.lagradost.cloudstream3.tvlink

/** All lifecycle and peer-count updates run on the main thread. */
internal interface AppDiscovery : AutoCloseable {
    fun setPairedCount(pairedCount: Int)
}
