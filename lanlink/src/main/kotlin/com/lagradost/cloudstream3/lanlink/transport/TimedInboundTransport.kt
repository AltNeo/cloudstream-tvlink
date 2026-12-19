package com.lagradost.cloudstream3.lanlink.transport

interface TimedFrameSource : InboundFrameSource {
    fun enableKeepAlive()
}

fun interface TransportAlarm {
    fun cancel()
}

interface TransportDeadlineScheduler {
    fun nowNanos(): Long

    /** Schedule against the same monotonic clock as [nowNanos]. */
    fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm
}

interface TimedInboundTransport : InboundTransport {
    fun completeHandshake()
}

fun timedInboundTransport(
    source: TimedFrameSource,
    scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
): TimedInboundTransport = createTimedInboundTransport(source, scheduler, startedAtNanos)
