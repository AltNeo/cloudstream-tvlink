package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import com.lagradost.cloudstream3.lanlink.transport.FrameSink
import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.transport.TimedFrameSource
import com.lagradost.cloudstream3.lanlink.transport.TimedInboundTransport
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.transport.timedInboundTransport
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Production timed transport + production 15 s keepalive pump on a virtual clock: ten idle
 * minutes keep the same transport sessions open, a silent dead peer still hits the unchanged
 * 45 s idle timeout, and closing the keepalive cancels its timer.
 */
class TvLinkKeepAliveTransportTest {
    @Test
    fun ten_idle_minutes_keep_same_production_transport_session_alive() {
        val scheduler = VirtualScheduler()
        val phone = Endpoint("phone", scheduler)
        val tv = Endpoint("tv", scheduler)
        phone.peer = tv
        tv.peer = phone
        phone.start()
        tv.start()
        val phoneTransport = phone.transport
        val tvTransport = tv.transport
        val phoneSequence = AtomicLong(0L)
        val tvSequence = AtomicLong(0L)
        val phoneKeepAlive = TvLinkSessionKeepAlive(scheduler) {
            phone.send(
                WireCodec.encode(WireCodec.keepAliveEnvelope(phoneSequence.incrementAndGet()))
                    .encodeToByteArray(),
            )
        }
        val tvKeepAlive = TvLinkSessionKeepAlive(scheduler) {
            tv.send(
                WireCodec.encode(WireCodec.keepAliveEnvelope(tvSequence.incrementAndGet()))
                    .encodeToByteArray(),
            )
        }
        try {
            phoneKeepAlive.start()
            tvKeepAlive.start()
            scheduler.advanceTo(TimeUnit.MINUTES.toNanos(600))

            assertNull("phone transport must stay open for 10 idle minutes", phone.transport.end)
            assertNull("TV transport must stay open for 10 idle minutes", tv.transport.end)
            assertSame("same phone session/transport after 10 idle minutes", phoneTransport, phone.transport)
            assertSame("same TV session/transport after 10 idle minutes", tvTransport, tv.transport)
            assertTrue("phone received 15 s keepalives", phone.receivedCount >= 39)
            assertTrue("TV received 15 s keepalives", tv.receivedCount >= 39)
            assertEquals(
                "KeepAlive is an unknown envelope type ignored by both old and new receivers",
                WireMessage.Ignore,
                WireCodec.decode(String(phone.payloads.first(), Charsets.UTF_8)),
            )
        } finally {
            phoneKeepAlive.close()
            tvKeepAlive.close()
            phone.close()
            tv.close()
        }
    }

    @Test
    fun dead_peer_is_still_dropped_at_45_seconds() {
        val scheduler = VirtualScheduler()
        val a = Endpoint("dead-a", scheduler)
        val b = Endpoint("dead-b", scheduler)
        a.peer = b
        b.peer = a
        a.start()
        b.start()
        try {
            scheduler.advanceTo(TimeUnit.SECONDS.toNanos(45) - 1)
            assertNull(a.transport.end)
            assertNull(b.transport.end)
            scheduler.advanceTo(TimeUnit.SECONDS.toNanos(45))
            assertEquals(InboundEnd.IDLE_TIMEOUT, a.transport.end)
            assertEquals(InboundEnd.IDLE_TIMEOUT, b.transport.end)
        } finally {
            a.close()
            b.close()
        }
    }

    @Test
    fun keepalive_timer_stops_on_close() {
        val scheduler = VirtualScheduler()
        val sendTimes = ArrayList<Long>()
        val keepAlive = TvLinkSessionKeepAlive(scheduler) {
            sendTimes += scheduler.nowNanos()
            true
        }
        keepAlive.start()
        scheduler.advanceTo(TimeUnit.SECONDS.toNanos(45))
        assertEquals(
            listOf(
                TimeUnit.SECONDS.toNanos(15),
                TimeUnit.SECONDS.toNanos(30),
                TimeUnit.SECONDS.toNanos(45),
            ),
            sendTimes,
        )
        keepAlive.close()
        scheduler.advanceTo(TimeUnit.MINUTES.toNanos(10))
        assertEquals("closed keepalive must not fire again", 3, sendTimes.size)
        assertEquals("closed keepalive owns no scheduler alarm", 0, scheduler.alarmCount())
    }

    private class Endpoint(
        val name: String,
        private val scheduler: VirtualScheduler,
    ) {
        lateinit var peer: Endpoint
        val source = PipeSource()
        lateinit var transport: TimedInboundTransport
        val contextLock = ReentrantLock()
        val receivedCondition = contextLock.newCondition()
        var receivedCount: Int = 0
            private set
        val payloads = ArrayList<ByteArray>()
        private var receiverThread: Thread? = null
        private var drainThread: Thread? = null

        fun start() {
            transport = timedInboundTransport(source, scheduler, 0L)
            transport.completeHandshake()
            receiverThread = Thread({
                try {
                    transport.runReceiver()
                } catch (_: Throwable) {
                }
            }, "keepalive-test-$name-receiver").apply {
                isDaemon = true
                start()
            }
            drainThread = Thread({
                while (true) {
                    val frame = transport.take() ?: break
                    contextLock.withLock {
                        receivedCount += 1
                        payloads += frame
                        receivedCondition.signalAll()
                    }
                }
            }, "keepalive-test-$name-drain").apply {
                isDaemon = true
                start()
            }
        }

        fun send(payload: ByteArray): Boolean {
            val target = peer
            val expected: Int
            contextLock.withLock {
                expected = target.receivedCount + 1
            }
            if (!target.source.feed(payload)) return false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            target.contextLock.withLock {
                while (target.receivedCount < expected) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L) return false
                    target.receivedCondition.awaitNanos(remaining)
                }
            }
            return true
        }

        fun close() {
            try {
                transport.close()
            } catch (_: Throwable) {
            }
            source.close()
            receiverThread?.join(1_000)
            drainThread?.join(1_000)
        }
    }

    private class PipeSource : TimedFrameSource {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        @Volatile
        private var closed = false

        override fun read(destination: ByteArray, offset: Int, length: Int): Int {
            val chunk = chunks.take()
            if (chunk.isEmpty()) return -1
            check(chunk.size <= length)
            chunk.copyInto(destination, offset)
            return chunk.size
        }

        fun feed(payload: ByteArray): Boolean {
            if (closed) return false
            val framed = ByteArrayOutputStream()
            try {
                FrameCodec.write(FrameSink { bytes, offset, length ->
                    framed.write(bytes, offset, length)
                    length
                }, payload)
            } catch (_: Throwable) {
                return false
            }
            val bytes = framed.toByteArray()
            if (bytes.size < 5) return false
            chunks.add(bytes.copyOfRange(0, 4))
            chunks.add(bytes.copyOfRange(4, bytes.size))
            return true
        }

        override fun enableKeepAlive() {}
        override fun close() {
            closed = true
            chunks.add(ByteArray(0))
        }
    }

    private class VirtualScheduler : TransportDeadlineScheduler {
        private class Entry(val at: Long, val id: Long, val action: () -> Unit) {
            var cancelled = false
        }

        private val lock = Any()
        private val entries = ArrayList<Entry>()
        private var sequence = 0L
        @Volatile
        private var now = 0L

        override fun nowNanos(): Long = now

        override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm {
            val entry = synchronized(lock) {
                Entry(deadlineNanos, ++sequence, action).also { entries += it }
            }
            return TransportAlarm {
                synchronized(lock) {
                    entry.cancelled = true
                    entries.remove(entry)
                }
            }
        }

        fun alarmCount(): Int = synchronized(lock) { entries.count { !it.cancelled } }

        fun advanceTo(target: Long) {
            while (true) {
                val next = synchronized(lock) {
                    val entry = entries
                        .filter { !it.cancelled && it.at <= target }
                        .minWithOrNull(compareBy<Entry> { it.at }.thenBy { it.id })
                    if (entry == null) {
                        now = target
                        null
                    } else {
                        entries.remove(entry)
                        now = entry.at
                        entry
                    }
                } ?: return
                next.action()
            }
        }
    }
}
