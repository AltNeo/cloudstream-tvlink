package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executor

/** Stop the owning receiver and deliver the terminal failure to its error sink. */
internal fun receiverServiceFailureHandler(
    stopReceiver: () -> Unit,
    publishError: (IOException) -> Unit,
): (IOException) -> Unit = { failure ->
    stopReceiver()
    publishError(failure)
}

/** Production service binding: stops the receiver before publishing a terminal accept failure. */
internal fun bindTvLinkReceiverForService(
    chooseAddress: () -> InetAddress,
    port: Int,
    scheduler: TransportDeadlineScheduler,
    executor: Executor,
    stopReceiver: () -> Unit,
    publishError: (IOException) -> Unit,
    maxConnections: Int = 4,
    adopt: (Socket, TransportDeadlineScheduler, Long) -> TvLinkSocket = ::adoptTvLinkSocket,
    onConnection: (TvLinkSocket) -> Unit,
): TvLinkReceiverListener = bindTvLinkReceiver(
    chooseAddress = chooseAddress,
    port = port,
    maxConnections = maxConnections,
    scheduler = scheduler,
    executor = executor,
    adopt = adopt,
    onAcceptFailure = receiverServiceFailureHandler(stopReceiver, publishError),
    onConnection = onConnection,
)
