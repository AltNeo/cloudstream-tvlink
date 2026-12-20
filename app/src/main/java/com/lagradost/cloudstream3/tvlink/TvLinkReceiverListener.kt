package com.lagradost.cloudstream3.tvlink

internal interface TvLinkReceiverListener : AutoCloseable {
    val localPort: Int

    /** Own the accept loop off the main thread until the listener closes. */
    fun runListener()
}
