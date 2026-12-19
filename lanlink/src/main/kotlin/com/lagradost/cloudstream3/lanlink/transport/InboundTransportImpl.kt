package com.lagradost.cloudstream3.lanlink.transport

@Suppress("UNUSED_PARAMETER")
internal fun createInboundTransport(source: InboundFrameSource): InboundTransport =
    throw NotImplementedError("TVLINK-RED:transport_queue_backpressure_and_close")
