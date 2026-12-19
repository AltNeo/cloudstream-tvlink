package com.lagradost.cloudstream3.lanlink.transport

internal fun readFrame(source: FrameSource): ByteArray? =
    TODO("TVLINK-RED:frame_length_bound_before_body")

internal fun writeFrame(sink: FrameSink, payload: ByteArray): Unit =
    TODO("TVLINK-RED:frame_round_trip_partial_reads")
