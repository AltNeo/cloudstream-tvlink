package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverAcceptRecoveryTest {
    @Test
    fun receiver_backs_off_then_accepts_again_and_resets_failure_count() {
        val raw = Socket()
        val errors = List(11) { IOException("Accept failed") }
        val accepts = errors.take(5) + raw + errors.drop(5)
        val server = ScriptedServer(accepts)
        val delays = mutableListOf<Long>()
        val queued = mutableListOf<Runnable>()
        val reported = mutableListOf<IOException>()
        bindTvLinkReceiver(
            { loopback }, 0, scheduler = SocketTestScheduler(), executor = Executor { queued.add(it) },
            adopt = { _, _, _ -> stubSocket },
            allowLoopbackForTest = true, serverFactory = { server },
            awaitAcceptRetry = { delays.add(it) },
            onAcceptFailure = {
                assertTrue(server.isClosed)
                assertTrue(raw.isClosed)
                reported.add(it)
            },
        ) {}.use { listener ->
            runBounded(listener::runListener)
            assertEquals(listOf(25L, 50L, 100L, 100L, 100L, 25L, 50L, 100L, 100L, 100L), delays)
            assertEquals(accepts.size, server.attempts)
            assertEquals(1, queued.size)
            assertEquals(1, reported.size)
            assertSame(errors.last(), reported.single())
        }
    }

    @Test
    fun receiver_closes_raw_socket_when_acquiring_start_timestamp_fails() {
        val raw = Socket()
        val server = ScriptedServer(listOf(raw))
        val failure = IllegalStateException("Clock failed")
        val scheduler = object : TransportDeadlineScheduler by SocketTestScheduler() {
            override fun nowNanos(): Long = throw failure
        }
        bindTvLinkReceiver(
            { loopback }, 0, scheduler = scheduler, executor = unusedExecutor,
            allowLoopbackForTest = true, serverFactory = { server },
        ) {}.use { listener ->
            assertSame(failure, assertThrows(IllegalStateException::class.java, listener::runListener))
            assertTrue(raw.isClosed)
        }
    }

    @Test
    fun receiver_rejects_loopback_and_non_site_local_selection_before_creating_socket() {
        val publicFixture = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        assertFalse(publicFixture.isSiteLocalAddress)
        for (address in listOf(loopback, publicFixture)) {
            assertThrows(IllegalArgumentException::class.java) {
                bindTvLinkReceiver(
                    { address }, 0, scheduler = SocketTestScheduler(), executor = unusedExecutor,
                    serverFactory = { throw AssertionError("Invalid address reached socket creation") },
                ) {}.close()
            }
        }
    }

    private fun runBounded(action: () -> Unit) {
        val thread = Executors.newSingleThreadExecutor()
        try {
            thread.submit(action).get(3, TimeUnit.SECONDS)
        } finally {
            thread.shutdownNow()
        }
    }

    private class ScriptedServer(private val script: List<Any>) : ServerSocket() {
        var attempts = 0
            private set

        override fun accept(): Socket {
            check(!isClosed)
            return when (val next = script.getOrNull(attempts++)) {
                is IOException -> throw next
                is Socket -> next
                else -> error("The listener exceeded its scripted retry budget")
            }
        }
    }

    private companion object {
        val unusedExecutor = Executor { throw AssertionError("No dispatch expected") }
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val stubSocket = object : TvLinkSocket {
            override fun close() = Unit
            override fun runReceiver() = error("No receiver expected")
            override fun take(): ByteArray? = error("No read expected")
            override fun send(payload: ByteArray) = error("No write expected")
            override fun completeHandshake() = error("No handshake expected")
            override fun cancel() = Unit
        }
    }
}
