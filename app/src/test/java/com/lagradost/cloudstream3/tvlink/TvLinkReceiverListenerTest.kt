package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.transport.TRANSPORT_HANDSHAKE_TIMEOUT_NANOS
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkReceiverListenerTest {
    private lateinit var threadsBefore: Set<Long>

    @Before
    fun recordThreads() {
        threadsBefore = liveThreadIds()
    }

    @After
    fun verifyNoListenerThreadsRemain() {
        val remaining = liveThreadIds() - threadsBefore
        assertTrue("Unexpected live application threads: ${remaining.size}", remaining.isEmpty())
    }

    private fun liveThreadIds(): Set<Long> = Thread.getAllStackTraces().keys
        .filter { it.isAlive && !it.isDaemon }
        .map { it.id }
        .toSet()

    @Test
    fun receiver_bounds_pending_connections() {
        val pending = LinkedBlockingQueue<Runnable>()
        val callbacks = AtomicInteger()
        val acceptor = Executors.newSingleThreadExecutor()
        try {
            val adopts = AtomicInteger()
            bindTvLinkReceiver(
                { loopback }, 0, 2, SocketTestScheduler(clock = System::nanoTime),
                Executor { task -> pending.add(task) },
                allowLoopbackForTest = true,
                adopt = { socket, clock, startedAt ->
                    adopts.incrementAndGet()
                    adoptTvLinkSocket(socket, clock, startedAt)
                },
            ) {
                callbacks.incrementAndGet()
            }.use { receiver ->
                val running = acceptor.submit { receiver.runListener() }
                client(receiver).use { first ->
                    val firstJob = requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                    client(receiver).use { second ->
                        val secondJob = requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                        client(receiver).use { excess ->
                            assertNull(excess.readFrame())
                            assertTrue(pending.isEmpty())
                            assertEquals(2, adopts.get())
                        }
                        receiver.close()
                        assertNull(first.readFrame())
                        assertNull(second.readFrame())
                        firstJob.run()
                        secondJob.run()
                        assertEquals(0, callbacks.get())
                        assertThrows(ConnectException::class.java) { client(receiver).close() }
                        running.get(3, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            acceptor.shutdownNow()
            assertTrue(acceptor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun receiver_close_releases_listener_and_active_sessions() {
        val acceptor = Executors.newSingleThreadExecutor()
        val workers = Executors.newFixedThreadPool(2)
        val payload = byteArrayOf(8, 3, 1)
        val finished = LinkedBlockingQueue<Unit>()
        try {
            bindTvLinkReceiver({ loopback }, 0, 2, SocketTestScheduler(clock = System::nanoTime), workers, allowLoopbackForTest = true) { connection ->
                try {
                    connection.send(payload)
                    connection.runReceiver()
                } finally {
                    finished.add(Unit)
                }
            }.use { receiver ->
                val running = acceptor.submit { receiver.runListener() }
                val port = receiver.localPort
                client(receiver).use { first ->
                    assertArrayEquals(payload, first.readFrame())
                    client(receiver).use { second ->
                        assertArrayEquals(payload, second.readFrame())
                        client(receiver).use { excess -> assertNull(excess.readFrame()) }

                        first.close()
                        requireNotNull(finished.poll(3, TimeUnit.SECONDS))
                        connectAfterRelease(receiver, payload).use { replacement ->
                            receiver.close()
                            assertNull(second.readFrame())
                            assertNull(replacement.readFrame())
                            assertThrows(ConnectException::class.java) { connect(loopback, port).close() }
                            requireNotNull(finished.poll(3, TimeUnit.SECONDS))
                            requireNotNull(finished.poll(3, TimeUnit.SECONDS))
                            running.get(3, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        } finally {
            acceptor.shutdownNow()
            assertTrue(acceptor.awaitTermination(3, TimeUnit.SECONDS))
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun receiver_binds_only_the_chosen_interface() {
        val alternate = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))
        assumeTrue("Alternate loopback route required for isolation probe", runCatching {
            ServerSocket(0, 1, alternate).use { probe -> connect(alternate, probe.localPort).use {} }
        }.isSuccess)
        val selections = AtomicInteger()
        bindTvLinkReceiver(
            chooseAddress = { selections.incrementAndGet(); loopback },
            allowLoopbackForTest = true,
            port = 0,
            scheduler = SocketTestScheduler(clock = System::nanoTime),
            executor = Executor { throw AssertionError("No listener worker expected") },
        ) {}.use {
            connect(loopback, it.localPort).use {}
            assertThrows(ConnectException::class.java) { connect(alternate, it.localPort).close() }
            assertEquals(1, selections.get())
        }
    }

    @Test
    fun receiver_default_cap_is_four_and_nonpositive_caps_are_rejected() {
        val pending = LinkedBlockingQueue<Runnable>()
        val executor = Executor { task -> pending.add(task) }
        val clock = SocketTestScheduler(clock = System::nanoTime)
        for (cap in listOf(0, -1)) {
            assertThrows(IllegalArgumentException::class.java) {
                bindTvLinkReceiver({ loopback }, 0, cap, clock, executor, allowLoopbackForTest = true) {}.close()
            }
        }
        val acceptor = Executors.newSingleThreadExecutor()
        val connected = mutableListOf<Socket>()
        try {
            bindTvLinkReceiver({ loopback }, 0, scheduler = clock, executor = executor, allowLoopbackForTest = true) {}.use { receiver ->
                val running = acceptor.submit { receiver.runListener() }
                repeat(4) {
                    connected += client(receiver)
                    requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                }
                client(receiver).use { excess -> assertNull(excess.readFrame()) }
                assertTrue(pending.isEmpty())
                receiver.close()
                running.get(3, TimeUnit.SECONDS)
                connected.forEach { assertNull(it.readFrame()) }
            }
        } finally {
            connected.forEach(Socket::close)
            acceptor.shutdownNow()
            assertTrue(acceptor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun receiver_expires_unstarted_handshake_and_reclaims_its_slot() {
        val pending = LinkedBlockingQueue<Runnable>()
        val executor = Executor { task -> pending.add(task) }
        val clock = ControlledScheduler()
        val acceptor = Executors.newSingleThreadExecutor()
        val callbacks = AtomicInteger()
        try {
            bindTvLinkReceiver({ loopback }, 0, 1, clock, executor, allowLoopbackForTest = true) { callbacks.incrementAndGet() }.use { receiver ->
                val running = acceptor.submit { receiver.runListener() }
                client(receiver).use { stalled ->
                    val abandoned = requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                    assertTrue(clock.deadlines().contains(TRANSPORT_HANDSHAKE_TIMEOUT_NANOS))
                    clock.fireThrough(TRANSPORT_HANDSHAKE_TIMEOUT_NANOS)
                    assertNull(stalled.readFrame())
                    client(receiver).use { replacement ->
                        val replacementJob = requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                        abandoned.run()
                        assertEquals(0, callbacks.get())
                        replacementJob.run()
                        assertEquals(1, callbacks.get())
                    }
                }
                receiver.close()
                running.get(3, TimeUnit.SECONDS)
            }
        } finally {
            acceptor.shutdownNow()
            assertTrue(acceptor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    private class ControlledScheduler : TransportDeadlineScheduler {
        private class Scheduled(val deadline: Long, val action: () -> Unit) {
            @Volatile var cancelled = false
        }

        @Volatile private var now = 0L
        private val alarms = java.util.concurrent.CopyOnWriteArrayList<Scheduled>()

        override fun nowNanos(): Long = now

        override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm {
            val alarm = Scheduled(deadlineNanos, action)
            alarms += alarm
            return TransportAlarm { alarm.cancelled = true }
        }

        fun deadlines(): List<Long> = alarms.map { it.deadline }

        fun fireThrough(deadline: Long) {
            now = deadline
            alarms.filter { it.deadline <= deadline }.forEach { if (!it.cancelled) it.action() }
        }
    }

    private fun connect(address: InetAddress, port: Int): Socket {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(address, port), 500)
            socket
        } catch (error: Throwable) {
            socket.close()
            throw error
        }
    }

    private fun connectAfterRelease(receiver: TvLinkReceiverListener, payload: ByteArray): Socket {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            val candidate = client(receiver)
            val frame = try {
                candidate.readFrame()
            } catch (error: Throwable) {
                candidate.close()
                throw error
            }
            if (frame != null) {
                assertArrayEquals(payload, frame)
                return candidate
            }
            candidate.close()
        }
        throw AssertionError("Closed connection did not return its receiver slot")
    }

    private fun client(receiver: TvLinkReceiverListener): Socket =
        connect(loopback, receiver.localPort).apply { soTimeout = 3_000 }

    private fun Socket.readFrame() = FrameCodec.read(getInputStream()::read)

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
