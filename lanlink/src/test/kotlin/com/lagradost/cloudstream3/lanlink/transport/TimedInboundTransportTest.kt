package com.lagradost.cloudstream3.lanlink.transport

import java.io.IOException
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimedInboundTransportTest {
    @Test(timeout = 15_000)
    fun transport_keepalive_and_deadlines() {
        assertHandshakeExpiry()
        assertExpiredBeforeConstruction()
        assertKeepAliveFailure()
        assertIdleExpiryAndStaleAlarm()
    }

    @Test(timeout = 15_000)
    fun transport_idle_expires_with_full_queue() {
        val clock = FakeScheduler()
        val source = ScriptedSocket()
        timedInboundTransport(source, clock, 0).use { transport ->
            transport.completeHandshake()
            val receiver = background { transport.runReceiver() }
            repeat(63) { source.offerFrame() }
            waitUntil { source.readCalls.get() >= 127 }
            clock.advanceTo(seconds(10))
            source.offerFrame()
            waitUntil { clock.hasAlarmAt(seconds(55)) }
            assertEquals("Wait for capacity before a new header read", 128, source.readCalls.get())

            clock.advanceTo(seconds(55) - 1)
            assertNull(transport.end)
            clock.advanceTo(seconds(55))
            assertEquals(InboundEnd.IDLE_TIMEOUT, receiver.get(2, TimeUnit.SECONDS))
            assertNull("Timeout discards queued frames", transport.take())
        }
    }

    private fun assertHandshakeExpiry() {
        val clock = FakeScheduler()
        val source = ScriptedSocket()
        timedInboundTransport(source, clock, -seconds(2)).use { transport ->
            val receiver = background { transport.runReceiver() }
            waitUntil { source.readCalls.get() > 0 }
            assertTrue("Keepalive is enabled before any handshake read", source.keepAliveBeforeFirstRead)
            clock.advanceTo(seconds(2))
            source.offerPartialHeader()
            waitUntil { source.readCalls.get() == 2 }

            clock.advanceTo(seconds(3) - 1)
            assertNull(transport.end)
            clock.advanceTo(seconds(3))
            transport.completeHandshake()
            assertEquals(InboundEnd.HANDSHAKE_TIMEOUT, receiver.get(2, TimeUnit.SECONDS))
            transport.cancel()
            assertEquals(InboundEnd.HANDSHAKE_TIMEOUT, transport.end)
        }
    }

    private fun assertExpiredBeforeConstruction() {
        val clock = FakeScheduler()
        val source = ScriptedSocket()
        clock.advanceTo(seconds(6))
        timedInboundTransport(source, clock, 0).use { transport ->
            transport.completeHandshake()
            assertEquals(InboundEnd.HANDSHAKE_TIMEOUT, transport.end)
            assertEquals(InboundEnd.HANDSHAKE_TIMEOUT, transport.runReceiver())
            assertEquals(0, source.readCalls.get())
        }
    }

    private fun assertKeepAliveFailure() {
        val source = ScriptedSocket(failKeepAlive = true)
        timedInboundTransport(source, FakeScheduler(), 0).use { transport ->
            assertEquals(InboundEnd.SOCKET_ERROR, transport.runReceiver())
            assertEquals(0, source.readCalls.get())
            assertEquals(1, source.closeCalls.get())
        }
    }

    private fun assertIdleExpiryAndStaleAlarm() {
        val clock = FakeScheduler()
        val source = ScriptedSocket()
        timedInboundTransport(source, clock, 0).use { transport ->
            val receiver = background { transport.runReceiver() }
            waitUntil { source.readCalls.get() == 1 }
            val oldHandshakeAlarm = clock.actionAt(seconds(5))
            clock.advanceTo(seconds(1))
            transport.completeHandshake()
            val oldIdleAlarm = clock.actionAt(seconds(46))
            clock.advanceTo(seconds(5))
            oldHandshakeAlarm()
            assertNull(transport.end)

            clock.advanceTo(seconds(20))
            transport.completeHandshake()
            assertTrue("Duplicate handshake completion keeps the original alarm", clock.hasAlarmAt(seconds(46)))
            assertTrue("Duplicate completion does not start a new alarm", !clock.hasAlarmAt(seconds(65)))

            clock.advanceTo(seconds(45))
            source.offerFrame()
            assertEquals(1.toByte(), transport.take()?.single())
            waitUntil { clock.hasAlarmAt(seconds(90)) }
            clock.advanceTo(seconds(46))
            oldIdleAlarm()
            assertNull(transport.end)

            clock.advanceTo(seconds(89))
            source.offerPartialHeader()
            waitUntil { source.readCalls.get() == 4 }
            clock.advanceTo(seconds(90) - 1)
            assertNull(transport.end)
            clock.advanceTo(seconds(90), runAlarms = false)
            source.offerFrame(header = byteArrayOf(0, 0, 1))
            assertEquals(InboundEnd.IDLE_TIMEOUT, receiver.get(2, TimeUnit.SECONDS))
            transport.close()
            assertEquals(InboundEnd.IDLE_TIMEOUT, transport.end)
        }
    }

    private class ScriptedSocket(private val failKeepAlive: Boolean = false) : TimedFrameSource {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        val readCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        @Volatile var keepAliveBeforeFirstRead = false
            private set
        @Volatile private var keepAlive = false

        override fun enableKeepAlive() {
            if (failKeepAlive) throw IOException("Simulated socket option failure")
            keepAlive = true
        }

        override fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (readCalls.get() == 0) keepAliveBeforeFirstRead = keepAlive
            readCalls.incrementAndGet()
            val bytes = checkNotNull(chunks.poll(5, TimeUnit.SECONDS)) { "Socket read did not unblock" }
            if (bytes.isEmpty()) return -1
            check(bytes.size <= length)
            bytes.copyInto(destination, offset)
            return bytes.size
        }

        fun offerPartialHeader() {
            chunks.add(byteArrayOf(0))
        }

        fun offerFrame(header: ByteArray = byteArrayOf(0, 0, 0, 1)) {
            chunks.add(header)
            chunks.add(byteArrayOf(1))
        }

        override fun close() {
            closeCalls.incrementAndGet()
            chunks.add(byteArrayOf())
        }
    }

    private class FakeScheduler : TransportDeadlineScheduler {
        private class Alarm(val at: Long, val action: () -> Unit)
        private val alarms = mutableListOf<Alarm>()
        @Volatile private var now = 0L

        override fun nowNanos(): Long = now

        override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm {
            val alarm = Alarm(deadlineNanos, action)
            synchronized(alarms) { alarms.add(alarm) }
            return TransportAlarm { synchronized(alarms) { alarms.remove(alarm) } }
        }

        fun hasAlarmAt(time: Long): Boolean = synchronized(alarms) { alarms.any { it.at == time } }

        fun actionAt(time: Long): () -> Unit = synchronized(alarms) {
            alarms.single { it.at == time }.action
        }

        fun advanceTo(time: Long, runAlarms: Boolean = true) {
            now = time
            if (!runAlarms) return
            while (true) {
                val due = synchronized(alarms) {
                    alarms.filter { it.at <= time }.minByOrNull { it.at }?.also { alarms.remove(it) }
                } ?: return
                due.action()
            }
        }
    }

    private fun <T> background(operation: () -> T): FutureTask<T> =
        FutureTask(operation).also { task ->
            Thread(task).apply { isDaemon = true }.start()
        }

    private fun waitUntil(condition: () -> Boolean) {
        val start = System.nanoTime()
        while (!condition()) {
            check(System.nanoTime() - start < seconds(2)) { "Expected transport event did not occur" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
    }

    private fun seconds(value: Long) = TimeUnit.SECONDS.toNanos(value)
}
