package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkReceiverListenerTest {
    @Test
    fun receiver_bounds_pending_connections() {
        val pending = LinkedBlockingQueue<Runnable>()
        val callbacks = AtomicInteger()
        val acceptor = Executors.newSingleThreadExecutor()
        try {
            bindTvLinkReceiver(loopback, 0, 2, SocketTestScheduler(clock = System::nanoTime), Executor { task -> pending.add(task) }) {
                callbacks.incrementAndGet()
            }.use { receiver ->
                val otherInterface = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))
                assertThrows(ConnectException::class.java) { Socket(otherInterface, receiver.localPort).close() }
                val running = acceptor.submit { receiver.runListener() }
                client(receiver).use { first ->
                    val firstJob = requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                    client(receiver).use { second ->
                        val secondJob = requireNotNull(pending.poll(3, TimeUnit.SECONDS))
                        client(receiver).use { excess ->
                            assertNull(excess.readFrame())
                            assertTrue(pending.isEmpty())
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
        }
    }

    @Test
    fun receiver_releases_listener_and_sessions_in_background() {
        val acceptor = Executors.newSingleThreadExecutor()
        val workers = Executors.newFixedThreadPool(2)
        val payload = byteArrayOf(8, 3, 1)
        val finished = LinkedBlockingQueue<Unit>()
        try {
            bindTvLinkReceiver(loopback, 0, 2, SocketTestScheduler(clock = System::nanoTime), workers) { connection ->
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
                            assertThrows(ConnectException::class.java) { Socket(loopback, port).close() }
                            requireNotNull(finished.poll(3, TimeUnit.SECONDS))
                            requireNotNull(finished.poll(3, TimeUnit.SECONDS))
                            running.get(3, TimeUnit.SECONDS)
                        }
                    }
                }
            }
        } finally {
            acceptor.shutdownNow()
            workers.shutdownNow()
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
        Socket(loopback, receiver.localPort).apply { soTimeout = 3_000 }

    private fun Socket.readFrame() = FrameCodec.read(getInputStream()::read)

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
