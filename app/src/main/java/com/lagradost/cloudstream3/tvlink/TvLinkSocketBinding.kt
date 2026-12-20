package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.net.InetAddress
import java.net.Socket

/** Never call on the main thread. Connecting consumes the handshake budget. */
internal fun connectTvLinkSocket(
    address: InetAddress,
    port: Int,
    scheduler: TransportDeadlineScheduler,
    socketFactory: () -> Socket = ::Socket,
): TvLinkSocket = throw NotImplementedError("TVLINK-RED:tcp_round_trips_frames_and_enables_keepalive")

/** Never call on the main thread. Takes ownership with the monotonic start time of accept. */
internal fun adoptTvLinkSocket(
    socket: Socket,
    scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
): TvLinkSocket = throw NotImplementedError("TVLINK-RED:tcp_close_unblocks_receiver")
