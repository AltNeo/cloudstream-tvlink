package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TvLinkSocketBindingTest {
    @Test
    fun tcp_round_trips_frames_and_enables_keepalive() {
        val scheduler = ManualScheduler()
        val receiver = Executors.newFixedThreadPool(2)
        try {
            withListener { listener ->
                connectTvLinkSocket(loopback, listener.localPort, scheduler).use { client ->
                    val rawServer = listener.accept()
                    adoptTvLinkSocket(rawServer, scheduler, 0).use { server ->
                        assertTrue(rawServer.keepAlive)
                        val serverWorker = receiver.submit<InboundEnd> { server.runReceiver() }
                        val clientWorker = receiver.submit<InboundEnd> { client.runReceiver() }
                        val request = byteArrayOf(1, 8, 4)
                        client.send(request)
                        assertArrayEquals(request, receiverResult { server.take() })
                        val response = byteArrayOf(2, 9, 5, 7)
                        server.send(response)
                        assertArrayEquals(response, receiverResult { client.take() })
                        client.close()
                        assertEquals(InboundEnd.LOCAL_CLOSE, clientWorker.get(3, TimeUnit.SECONDS))
                        assertEquals(InboundEnd.PEER_EOF, serverWorker.get(3, TimeUnit.SECONDS))
                    }
                }
            }
        } finally {
            receiver.shutdownNow()
        }
    }

    @Test
    fun tcp_close_unblocks_receiver() {
        val receiver = Executors.newSingleThreadExecutor()
        try {
            withListener { listener ->
                Socket(loopback, listener.localPort).use {
                    val accepted = listener.accept()
                    adoptTvLinkSocket(accepted, ManualScheduler(), 0).use { server ->
                        val worker = receiver.submit<InboundEnd> { server.runReceiver() }
                        try {
                            worker.get(100, TimeUnit.MILLISECONDS)
                            fail("Receiver returned while the peer was still connected")
                        } catch (_: TimeoutException) {
                            server.close()
                        }
                        assertEquals(InboundEnd.LOCAL_CLOSE, worker.get(3, TimeUnit.SECONDS))
                        assertTrue(accepted.isClosed)
                    }
                }
            }
        } finally {
            receiver.shutdownNow()
        }
    }

    @Test
    fun tcp_adoption_counts_time_spent_in_accept() {
        withListener { listener ->
            Socket(loopback, listener.localPort).use {
                val accepted = listener.accept()
                val scheduler = ManualScheduler(now = TimeUnit.SECONDS.toNanos(5))
                adoptTvLinkSocket(accepted, scheduler, 0).use { server ->
                    assertEquals(InboundEnd.HANDSHAKE_TIMEOUT, receiverResult { server.runReceiver() })
                    assertTrue(accepted.isClosed)
                }
            }
        }
    }

    private fun <T> receiverResult(read: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        return try {
            executor.submit<T> { read() }.get(3, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun withListener(run: (ServerSocket) -> Unit) {
        ServerSocket(0, 1, loopback).use { listener ->
            listener.soTimeout = 3000
            run(listener)
        }
    }

    private class ManualScheduler(private val now: Long = 0) : TransportDeadlineScheduler {
        override fun nowNanos(): Long = now
        override fun scheduleAt(deadlineNanos: Long, action: () -> Unit) = TransportAlarm {}
    }

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
