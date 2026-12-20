package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executor

/** Binds only the chosen interface address and retains ownership of admitted sockets until their workers exit. */
internal fun bindTvLinkReceiver(
    chooseAddress: () -> InetAddress,
    port: Int,
    maxConnections: Int = 4,
    scheduler: TransportDeadlineScheduler,
    executor: Executor,
    adopt: (Socket, TransportDeadlineScheduler, Long) -> TvLinkSocket = ::adoptTvLinkSocket,
    onConnection: (TvLinkSocket) -> Unit,
): TvLinkReceiverListener = throw NotImplementedError("TVLINK-RED:receiver_bounds_pending_connections")
