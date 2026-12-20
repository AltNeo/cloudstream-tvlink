package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.net.InetAddress
import java.util.concurrent.Executor

/** Binds only address and retains ownership of admitted sockets until their workers exit. */
internal fun bindTvLinkReceiver(
    address: InetAddress,
    port: Int,
    maxConnections: Int,
    scheduler: TransportDeadlineScheduler,
    executor: Executor,
    onConnection: (TvLinkSocket) -> Unit,
): TvLinkReceiverListener = throw NotImplementedError("TVLINK-RED:receiver_bounds_pending_connections")
