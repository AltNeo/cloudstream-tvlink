package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TRANSPORT_HANDSHAKE_TIMEOUT_NANOS
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Binds only the chosen interface address and owns sockets until their workers exit.
 * The executor must dispatch asynchronously, never inline on the acceptor.
 * A retry waiter is injectable for deterministic tests.
 */
internal fun bindTvLinkReceiver(
    chooseAddress: () -> InetAddress,
    port: Int,
    maxConnections: Int = 4,
    scheduler: TransportDeadlineScheduler,
    executor: Executor,
    adopt: (Socket, TransportDeadlineScheduler, Long) -> TvLinkSocket = ::adoptTvLinkSocket,
    allowLoopbackForTest: Boolean = false,
    serverFactory: () -> ServerSocket = ::ServerSocket,
    awaitAcceptRetry: ((delayMillis: Long) -> Unit)? = null,
    onAcceptFailure: (IOException) -> Unit = { throw it },
    onConnection: (TvLinkSocket) -> Unit,
): TvLinkReceiverListener {
    require(maxConnections > 0) { "TV Link connection cap must be positive" }
    val address = chooseAddress()
    require(!address.isAnyLocalAddress) { "TV Link listener requires a concrete interface address" }
    val server = serverFactory()
    try {
        server.bind(InetSocketAddress(address, port))
    } catch (t: Throwable) {
        closeQuietly(server)
        throw t
    }
    return TvLinkReceiverListenerImpl(server, maxConnections, scheduler, executor, adopt, onConnection)
}

private class TvLinkReceiverListenerImpl(
    private val server: ServerSocket,
    private val maxConnections: Int,
    private val scheduler: TransportDeadlineScheduler,
    private val executor: Executor,
    private val adopt: (Socket, TransportDeadlineScheduler, Long) -> TvLinkSocket,
    private val onConnection: (TvLinkSocket) -> Unit,
) : TvLinkReceiverListener {
    private class Connection(
        val raw: Socket,
        val startedAtNanos: Long,
    ) {
        @Volatile var socket: TvLinkSocket? = null
        var expiryAlarm: TransportAlarm? = null
        var started = false
        var closed = false
        var released = false
    }

    private val lock = ReentrantLock()
    private val acceptSettled = lock.newCondition()
    private val owned = LinkedHashSet<Connection>()
    private var admitted = 0
    private var inFlightAdmissions = 0

    @Volatile
    private var closed = false

    override val localPort: Int
        get() = server.localPort

    override fun runListener() {
        while (true) {
            lock.withLock {
                if (closed) return
                inFlightAdmissions += 1
            }
            var settled = false
            try {
                val raw = try {
                    server.accept()
                } catch (e: IOException) {
                    return
                }
                val startedAt = scheduler.nowNanos()
                val connection = admit(raw, startedAt)
                settleAdmission()
                settled = true
                if (connection != null) {
                    val task = Runnable { runAdmitted(connection) }
                    try {
                        executor.execute(task)
                    } catch (t: Throwable) {
                        release(connection)
                        if (t is Error) throw t
                    }
                }
            } finally {
                if (!settled) settleAdmission()
            }
        }
    }

    private fun admit(raw: Socket, startedAt: Long): Connection? {
        var connection: Connection? = null
        val rejected = lock.withLock {
            if (closed || admitted >= maxConnections) {
                true
            } else {
                val admittedConnection = Connection(raw, startedAt)
                owned.add(admittedConnection)
                admitted += 1
                connection = admittedConnection
                false
            }
        }
        if (rejected) {
            closeQuietly(raw)
            return null
        }
        val target = requireNotNull(connection)
        val socket = try {
            adopt(raw, scheduler, startedAt)
        } catch (t: Throwable) {
            release(target)
            return null
        }
        var cancelled = false
        lock.withLock {
            if (closed || target.closed || target.released) {
                cancelled = true
            } else {
                target.socket = socket
            }
        }
        if (cancelled) {
            closeQuietly(socket)
            closeQuietly(raw)
            release(target)
            return null
        }
        val alarm = try {
            scheduler.scheduleAt(startedAt + TRANSPORT_HANDSHAKE_TIMEOUT_NANOS) {
                expire(target)
            }
        } catch (t: Throwable) {
            release(target)
            if (t is Error) throw t
            return null
        }
        var cancelAlarm = false
        lock.withLock {
            if (closed || target.closed || target.released || target.started) {
                cancelAlarm = true
            } else {
                target.expiryAlarm = alarm
            }
        }
        if (cancelAlarm) {
            cancelQuietly(alarm)
            release(target)
            return null
        }
        return target
    }

    private fun runAdmitted(connection: Connection) {
        var socket: TvLinkSocket? = null
        var alarm: TransportAlarm? = null
        val runnable = lock.withLock {
            if (closed || connection.closed || connection.released || connection.started || connection.socket == null) {
                false
            } else {
                connection.started = true
                alarm = connection.expiryAlarm
                connection.expiryAlarm = null
                socket = connection.socket
                true
            }
        }
        cancelQuietly(alarm)
        if (!runnable) return
        try {
            onConnection(requireNotNull(socket))
        } finally {
            release(connection)
        }
    }

    private fun expire(connection: Connection) {
        var shouldClose = false
        lock.withLock {
            if (closed || connection.closed || connection.released || connection.started) {
                shouldClose = false
            } else {
                connection.closed = true
                connection.released = true
                connection.expiryAlarm = null
                admitted -= 1
                shouldClose = true
            }
        }
        if (!shouldClose) return
        closeResources(connection)
        lock.withLock { owned.remove(connection) }
    }

    private fun release(connection: Connection) {
        var alarm: TransportAlarm? = null
        val releaseNow = lock.withLock {
            if (connection.released) {
                false
            } else {
                connection.released = true
                connection.closed = true
                admitted -= 1
                alarm = connection.expiryAlarm
                connection.expiryAlarm = null
                true
            }
        }
        if (!releaseNow) return
        cancelQuietly(alarm)
        closeResources(connection)
        lock.withLock { owned.remove(connection) }
    }

    private fun cancelQuietly(alarm: TransportAlarm?) {
        try {
            alarm?.cancel()
        } catch (_: Exception) {
            // Alarm cancellation is best effort; resources must still close.
        }
    }

    private fun closeResources(connection: Connection) {
        connection.socket?.let { closeQuietly(it) }
        closeQuietly(connection.raw)
    }

    private fun settleAdmission() {
        lock.withLock {
            inFlightAdmissions -= 1
            if (inFlightAdmissions == 0) acceptSettled.signalAll()
        }
    }


    override fun close() {
        val snapshot: List<Connection>
        val alarms = ArrayList<TransportAlarm>()
        lock.withLock {
            if (closed) return
            closed = true
            snapshot = owned.toList()
            owned.clear()
            for (connection in snapshot) {
                connection.closed = true
                connection.expiryAlarm?.let { alarms += it }
                connection.expiryAlarm = null
                if (!connection.released) {
                    connection.released = true
                    admitted -= 1
                }
            }
        }
        for (alarm in alarms) cancelQuietly(alarm)
        closeQuietly(server)
        for (connection in snapshot) closeResources(connection)
        lock.withLock {
            while (inFlightAdmissions > 0) {
                try {
                    acceptSettled.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }
}

private fun closeQuietly(socket: Socket) {
    try {
        socket.close()
    } catch (_: Exception) {
        // Cleanup is best effort; the terminal failure is reported elsewhere.
    }
}

private fun closeQuietly(socket: TvLinkSocket) {
    try {
        socket.close()
    } catch (_: Exception) {
        // Cleanup is best effort; the terminal failure is reported elsewhere.
    }
}

private fun closeQuietly(server: ServerSocket) {
    try {
        server.close()
    } catch (_: Exception) {
        // Cleanup is best effort; the terminal failure is reported elsewhere.
    }
}
