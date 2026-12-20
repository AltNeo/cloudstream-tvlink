package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import com.lagradost.cloudstream3.lanlink.transport.FrameSink
import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.transport.MAX_FRAME
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkSocketSafetyTest {
    @Test
    fun tcp_binding_reuses_lanlink_codec_and_timed_transport() {
        val file = File("src/main/java/com/lagradost/cloudstream3/tvlink/TvLinkSocketBinding.kt")
        val source = file.readText()
        assertTrue(Regex("""\bFrameCodec\s*\.\s*write\s*\(""").containsMatchIn(source))
        assertTrue(Regex("""\btimedInboundTransport\s*\(""").containsMatchIn(source))
    }

    @Test
    fun tcp_rejects_invalid_headers_without_reading_a_body() {
        for (length in listOf(0, MAX_FRAME + 1, -1)) {
            withRawPeer { peer, socket ->
                adoptTvLinkSocket(socket, SocketTestScheduler(), 0).use { binding ->
                    peer.getOutputStream().write(header(length))
                    assertEquals(InboundEnd.FRAME_ERROR, receive(binding))
                    assertTrue(socket.isClosed)
                    assertEquals(4, socket.readBytes.get())
                    assertEquals(4, socket.furthestRequestedByte.get())
                }
            }
        }
    }

    @Test
    fun tcp_truncated_header_and_body_are_frame_errors() {
        val truncated = listOf(byteArrayOf(0, 0, 0), header(2) + byteArrayOf(7))
        for (prefix in truncated) {
            withRawPeer { peer, socket ->
                adoptTvLinkSocket(socket, SocketTestScheduler(), 0).use { binding ->
                    peer.getOutputStream().write(prefix)
                    peer.shutdownOutput()
                    assertEquals(InboundEnd.FRAME_ERROR, receive(binding))
                    assertTrue(socket.isClosed)
                }
            }
        }
    }

    @Test
    fun tcp_handshake_alarm_closes_a_blocked_socket() {
        assertTimeout(4_999_000_000, 5_000_000_000, InboundEnd.HANDSHAKE_TIMEOUT)
    }

    @Test
    fun tcp_idle_alarm_closes_a_blocked_socket_after_handshake() {
        assertTimeout(0, 45_000_000_000, InboundEnd.IDLE_TIMEOUT)
    }

    @Test
    fun tcp_close_cancels_alarm_and_rejects_send() {
        withRawPeer { _, socket ->
            val scheduler = SocketTestScheduler()
            adoptTvLinkSocket(socket, scheduler, 0).use { binding ->
                binding.close()
                assertTrue(scheduler.alarm.cancelled)
                bounded { assertThrows(IOException::class.java) { binding.send(byteArrayOf(1)) } }
            }
        }
    }

    @Test
    fun tcp_connect_is_bounded_on_calling_thread() {
        val scheduler = SocketTestScheduler(clock = System::nanoTime)
        val address = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val socket = ObservedSocket()
        val started = System.nanoTime()
        assertThrows(IOException::class.java) {
            connectTvLinkSocket(address, 46910, scheduler) { socket }.close()
        }
        assertTrue(System.nanoTime() - started <= TimeUnit.SECONDS.toNanos(6))
        assertEquals(Thread.currentThread(), socket.connectThread)
        assertTrue(socket.connectTimeoutMillis in 1..5_000)
        assertTrue(socket.isClosed)
    }

    @Test
    fun tcp_connect_sets_keepalive_before_reading_fragmented_maximum_frame() {
        ObservedServer().use { listener ->
            val socket = ObservedSocket()
            connectTvLinkSocket(loopback, listener.localPort, SocketTestScheduler()) { socket }.use { binding ->
                listener.accept().use { peer ->
                    val payload = ByteArray(MAX_FRAME) { it.toByte() }
                    val fragment = byteArrayOf(4, 8, 15, 16, 23, 42)
                    val output = peer.getOutputStream()
                    val writer = Executors.newSingleThreadExecutor()
                    val reader = Executors.newSingleThreadExecutor()
                    try {
                        val writing = writer.submit {
                            FrameCodec.write(FrameSink { bytes, offset, length ->
                                output.write(bytes[offset].toInt())
                                minOf(length, 1)
                            }, fragment)
                            FrameCodec.write(FrameSink { bytes, offset, length ->
                                output.write(bytes, offset, length)
                                length
                            }, payload)
                            peer.shutdownOutput()
                        }
                        val receiving = reader.submit<InboundEnd> { binding.runReceiver() }
                        assertArrayEquals(fragment, bounded { binding.take() })
                        assertArrayEquals(payload, bounded { binding.take() })
                        writing.get(10, TimeUnit.SECONDS)
                        assertEquals(InboundEnd.PEER_EOF, receiving.get(10, TimeUnit.SECONDS))
                        assertEquals(true, socket.keepAliveAtFirstRead)
                    } finally {
                        binding.close()
                        writer.shutdownNow()
                        reader.shutdownNow()
                    }
                }
            }
        }
    }

    @Test
    fun tcp_adoption_closes_socket_when_keepalive_setup_fails() {
        withRawPeer(failKeepAlive = true) { _, socket ->
            try {
                adoptTvLinkSocket(socket, SocketTestScheduler(), 0).use {
                    assertEquals(InboundEnd.SOCKET_ERROR, receive(it))
                    assertTrue(socket.isClosed)
                }
            } catch (_: IOException) {
                // Setup may throw synchronously, while still owning and closing the socket.
            }
            assertTrue(socket.isClosed)
        }
    }

    @Test
    fun tcp_concurrent_senders_preserve_complete_frames() {
        withRawPeer { peer, socket ->
            adoptTvLinkSocket(socket, SocketTestScheduler(), 0).use { binding ->
                val first = ByteArray(MAX_FRAME) { 31 }
                val second = ByteArray(MAX_FRAME) { 71 }
                val workers = Executors.newFixedThreadPool(2)
                val start = CountDownLatch(1)
                try {
                    val writes = listOf(first, second).map { bytes ->
                        workers.submit {
                            start.await()
                            binding.send(bytes)
                        }
                    }
                    start.countDown()
                    val source = peer.getInputStream()
                    val frames = List(2) { FrameCodec.read(source::read)!!.toList() }
                    writes.forEach { it.get(3, TimeUnit.SECONDS) }
                    assertEquals(setOf(first.toList(), second.toList()), frames.toSet())
                } finally {
                    binding.close()
                    workers.shutdownNow()
                }
            }
        }
    }

    private fun assertTimeout(now: Long, deadline: Long, expected: InboundEnd) {
        withRawPeer { _, socket ->
            val scheduler = SocketTestScheduler(now)
            adoptTvLinkSocket(socket, scheduler, 0).use { binding ->
                if (expected == InboundEnd.IDLE_TIMEOUT) binding.completeHandshake()
                val workers = Executors.newSingleThreadExecutor()
                try {
                    val result = workers.submit<InboundEnd> { binding.runReceiver() }
                    assertTrue(socket.readStarted.await(3, TimeUnit.SECONDS))
                    assertTrue(!result.isDone)
                    val alarm = scheduler.alarm
                    assertEquals(deadline, alarm.deadline)
                    scheduler.fire(deadline)
                    assertEquals(expected, result.get(3, TimeUnit.SECONDS))
                    assertTrue(socket.isClosed)
                    assertTrue(alarm.cancelled)
                } finally {
                    binding.close()
                    workers.shutdownNow()
                }
            }
        }
    }

    private fun receive(binding: TvLinkSocket): InboundEnd = bounded { binding.runReceiver() }

    private fun <T> bounded(action: () -> T): T {
        val worker = Executors.newSingleThreadExecutor()
        return try {
            worker.submit<T> { action() }.get(10, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
    }

    private fun withRawPeer(
        failKeepAlive: Boolean = false,
        action: (Socket, ObservedSocket) -> Unit,
    ) {
        ObservedServer().use { listener ->
            Socket(loopback, listener.localPort).use { peer ->
                peer.soTimeout = 3_000
                listener.acceptObserved(failKeepAlive).use { socket -> action(peer, socket) }
            }
        }
    }

    private class ObservedServer : ServerSocket(0, 1, loopback) {
        init { soTimeout = 3_000 }

        fun acceptObserved(failKeepAlive: Boolean): ObservedSocket =
            ObservedSocket(failKeepAlive).also(::implAccept)
    }

    private class ObservedSocket(private val failKeepAlive: Boolean = false) : Socket() {
        val readStarted = CountDownLatch(1)
        val readBytes = AtomicInteger()
        val furthestRequestedByte = AtomicInteger()
        var keepAliveAtFirstRead: Boolean? = null
        var connectThread: Thread? = null
        var connectTimeoutMillis = 0

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            connectThread = Thread.currentThread()
            connectTimeoutMillis = timeout
            super.connect(endpoint, timeout)
        }

        override fun setKeepAlive(on: Boolean) {
            if (failKeepAlive) throw SocketException("Keepalive setup failed")
            super.setKeepAlive(on)
        }

        override fun getInputStream() = object : FilterInputStream(super.getInputStream()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (keepAliveAtFirstRead == null) keepAliveAtFirstRead = keepAlive
                furthestRequestedByte.accumulateAndGet(readBytes.get() + length, ::maxOf)
                readStarted.countDown()
                val count = super.read(bytes, offset, length)
                if (count > 0) readBytes.addAndGet(count)
                return count
            }
        }
    }

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        fun header(length: Int): ByteArray = ByteBuffer.allocate(4).putInt(length).array()
    }
}

internal class SocketTestScheduler(
    private var now: Long = 0,
    private val clock: (() -> Long)? = null,
) : TransportDeadlineScheduler {
    lateinit var alarm: SocketTestAlarm
        private set

    override fun nowNanos(): Long = clock?.invoke() ?: now
    override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm =
        SocketTestAlarm(deadlineNanos, action).also { alarm = it }

    fun fire(at: Long) {
        now = at
        alarm.action()
    }
}

internal class SocketTestAlarm(val deadline: Long, val action: () -> Unit) : TransportAlarm {
    var cancelled = false
    override fun cancel() { cancelled = true }
}
