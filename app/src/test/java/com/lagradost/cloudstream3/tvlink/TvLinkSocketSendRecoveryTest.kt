package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.TRANSPORT_HANDSHAKE_TIMEOUT_NANOS
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkSocketSendRecoveryTest {
    @Test
    fun tcp_partial_write_closes_binding_before_later_writes() {
        val socket = RecordingSocket(failWrite = true)
        adoptTvLinkSocket(socket, SocketTestScheduler(), 0).use { binding ->
            assertThrows(IOException::class.java) { binding.send(byteArrayOf(3, 5, 7)) }
            assertEquals(2, socket.wire.size())
            assertTrue(socket.isClosed)
            assertThrows(IOException::class.java) { binding.send(byteArrayOf(8, 9)) }
            assertEquals(1, socket.writes)
        }
    }

    @Test
    fun tcp_send_coalesces_each_small_frame_and_writes_before_returning() {
        val socket = RecordingSocket()
        adoptTvLinkSocket(socket, SocketTestScheduler(), 0).use { binding ->
            binding.send(byteArrayOf(3, 5, 7))
            assertArrayEquals(byteArrayOf(0, 0, 0, 3, 3, 5, 7), socket.wire.toByteArray())
            assertEquals(1, socket.writes)
            assertTrue(socket.flushes <= 1)

            binding.send(byteArrayOf(8, 9))
            assertArrayEquals(byteArrayOf(0, 0, 0, 3, 3, 5, 7, 0, 0, 0, 2, 8, 9), socket.wire.toByteArray())
            assertEquals(2, socket.writes)
            assertTrue(socket.flushes <= 2)
        }
    }

    @Test
    fun tcp_and_lanlink_share_handshake_budget() {
        val shared = TRANSPORT_HANDSHAKE_TIMEOUT_NANOS
        assertEquals(TimeUnit.SECONDS.toNanos(5), shared)
        val scheduler = SocketTestScheduler()
        adoptTvLinkSocket(RecordingSocket(), scheduler, startedAtNanos = 100).use {
            assertEquals(100 + shared, scheduler.alarm.deadline)
        }
        val binding = File("src/main/java/com/lagradost/cloudstream3/tvlink/TvLinkSocketBinding.kt").readText()
        val timed = File("../lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/transport/TimedInboundTransportImpl.kt")
            .readText()
        assertTrue(Regex("""\+\s*TRANSPORT_HANDSHAKE_TIMEOUT_NANOS\b""").containsMatchIn(binding))
        assertTrue(Regex("""\+\s*TRANSPORT_HANDSHAKE_TIMEOUT_NANOS\b""").containsMatchIn(timed))
    }

    private class RecordingSocket(private val failWrite: Boolean = false) : Socket() {
        val wire = ByteArrayOutputStream()
        var writes = 0
        var flushes = 0
        private val output = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                writes++
                if (failWrite) {
                    wire.write(bytes, offset, minOf(2, length))
                    throw IOException("Simulated partial output")
                }
                wire.write(bytes, offset, length)
            }

            override fun flush() { flushes++ }
        }

        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = output
        override fun setKeepAlive(on: Boolean) = Unit
    }
}
