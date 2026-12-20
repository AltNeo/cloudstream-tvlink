package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.net.InetAddress
import java.net.Socket

/** Captures the start before dialing and bounds the connect by the handshake budget. */
internal fun connectTvLinkSocket(
    address: InetAddress,
    port: Int,
    scheduler: TransportDeadlineScheduler,
): TvLinkSocket = throw NotImplementedError("TVLINK-RED:tcp_round_trips_frames_and_enables_keepalive")

/** Takes ownership, including on failure. Pass the monotonic timestamp when accept began. */
internal fun adoptTvLinkSocket(
    socket: Socket,
    scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
): TvLinkSocket = throw NotImplementedError("TVLINK-RED:tcp_close_unblocks_receiver")
