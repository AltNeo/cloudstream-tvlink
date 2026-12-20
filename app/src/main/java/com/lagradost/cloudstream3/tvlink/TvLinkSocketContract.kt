package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.InboundEnd

/** One TCP connection with one receiver and serialized frame writes. */
internal interface TvLinkSocket : AutoCloseable {
    fun runReceiver(): InboundEnd
    fun take(): ByteArray?
    fun send(payload: ByteArray)
    fun completeHandshake()
    fun cancel()
}
