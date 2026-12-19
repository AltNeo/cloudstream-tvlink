package com.lagradost.cloudstream3.lanlink.transport

@Suppress("UNUSED_PARAMETER")
internal fun createTimedInboundTransport(
    source: TimedFrameSource,
    scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
): TimedInboundTransport = throw NotImplementedError("TVLINK-RED:transport_keepalive_and_deadlines")
