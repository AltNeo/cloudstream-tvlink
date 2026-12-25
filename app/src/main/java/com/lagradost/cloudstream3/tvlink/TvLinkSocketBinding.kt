package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import com.lagradost.cloudstream3.lanlink.transport.FrameSink
import com.lagradost.cloudstream3.lanlink.transport.TimedFrameSource
import com.lagradost.cloudstream3.lanlink.transport.TimedInboundTransport
import com.lagradost.cloudstream3.lanlink.transport.TRANSPORT_HANDSHAKE_TIMEOUT_NANOS
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.transport.timedInboundTransport
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Never call on the main thread. Connecting consumes the handshake budget. */
internal fun connectTvLinkSocket(
    address: InetAddress,
    port: Int,
    scheduler: TransportDeadlineScheduler,
    socketFactory: () -> Socket = ::Socket,
): TvLinkSocket {
    val startedAtNanos = scheduler.nowNanos()
    val socket = socketFactory()
    try {
        val remainingNanos = startedAtNanos + TRANSPORT_HANDSHAKE_TIMEOUT_NANOS - scheduler.nowNanos()
        if (remainingNanos <= 0L) {
            throw SocketTimeoutException("TV Link connect budget exhausted")
        }
        val timeoutMillis = ((remainingNanos + 999_999L) / 1_000_000L)
            .coerceIn(1L, TRANSPORT_HANDSHAKE_TIMEOUT_NANOS / 1_000_000L)
            .toInt()
        socket.connect(InetSocketAddress(address, port), timeoutMillis)
        return adoptTvLinkSocket(socket, scheduler, startedAtNanos)
    } catch (t: Throwable) {
        try {
            socket.close()
        } catch (closeFailure: Exception) {
            t.addSuppressed(closeFailure)
        }
        throw t
    }
}

/** Never call on the main thread. Takes ownership with the monotonic start time of accept. */
internal fun adoptTvLinkSocket(
    socket: Socket,
    scheduler: TransportDeadlineScheduler,
    startedAtNanos: Long,
): TvLinkSocket {
    val source = try {
        SocketTimedFrameSource(socket)
    } catch (t: Throwable) {
        closeQuietly(socket)
        throw t
    }
    val transport = try {
        timedInboundTransport(source, scheduler, startedAtNanos)
    } catch (t: Throwable) {
        source.close()
        throw t
    }
    return TvLinkSocketBinding(socket, transport)
}

private class SocketTimedFrameSource(
    private val socket: Socket,
) : TimedFrameSource {
    private val input = socket.getInputStream()

    override fun read(destination: ByteArray, offset: Int, length: Int): Int =
        input.read(destination, offset, length)

    override fun enableKeepAlive() {
        socket.keepAlive = true
    }

    override fun close() {
        closeQuietly(socket)
    }
}

/** Test-only hook run when a socket frame is about to be written (after Noise encryption). */
internal object TvLinkSocketWriteGuard {
    @Volatile
    var beforeSocketWrite: (() -> Unit)? = null
}

private class TvLinkSocketBinding(
    private val socket: Socket,
    private val transport: TimedInboundTransport,
) : TvLinkSocket {
    private val sendLock = ReentrantLock()

    @Volatile
    private var closed = false

    override fun runReceiver() = transport.runReceiver()

    override fun take(): ByteArray? = transport.take()

    override fun send(payload: ByteArray) {
        sendLock.withLock {
            if (closed || transport.end != null) {
                throw IOException("TV Link socket is closed")
            }
            val frame = ByteArrayOutputStream()
            FrameCodec.write(FrameSink { source, offset, length ->
                frame.write(source, offset, length)
                length
            }, payload)
            TvLinkSocketWriteGuard.beforeSocketWrite?.invoke()
            try {
                val output = socket.getOutputStream()
                output.write(frame.toByteArray())
                output.flush()
            } catch (failure: IOException) {
                closed = true
                transport.cancel()
                throw failure
            }
        }
    }

    override fun completeHandshake() {
        transport.completeHandshake()
    }

    override fun cancel() {
        closed = true
        transport.cancel()
    }

    override fun close() {
        closed = true
        transport.close()
    }
}

private fun closeQuietly(socket: Socket) {
    try {
        socket.close()
    } catch (_: Exception) {
        // Cleanup is best effort; the terminal failure is reported elsewhere.
    }
}
