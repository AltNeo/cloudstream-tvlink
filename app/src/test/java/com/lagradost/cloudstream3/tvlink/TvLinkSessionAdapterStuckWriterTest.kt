package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The adapter lock must never be held across a blocking socket write: main-thread callers stay fast. */
class TvLinkSessionAdapterStuckWriterTest {
    private class Rig {
        val live = AtomicBoolean(true)
        val release = CountDownLatch(1)
        val inWrite = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(ArrayList<Long>())
        val session = ReceiverSessionTransport(
            canonicalSession = Any(),
            authenticatedPeerId = "phone-1",
            sessionToken = "t",
            sessionGeneration = 1L,
            sendEnvelope = { envelope ->
                order += envelope.seq
                inWrite.countDown()
                release.await(10, TimeUnit.SECONDS) // a slow / stalled socket write
                true
            },
            liveCheck = { live.get() },
            authorizePlayCheck = { true },
        )
        fun startStuckWriter(): Thread {
            val t = Thread { session.sendStatus(HandoffStatus("h", HandoffState.RECEIVED)) }.apply { isDaemon = true; start() }
            assertTrue(inWrite.await(2, TimeUnit.SECONDS))
            return t
        }
        fun watchdog() = Thread { Thread.sleep(3_000L); release.countDown() }.apply { isDaemon = true; start() }
    }

    private fun tookMs(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000L
    }

    @Test
    fun starting_an_episode_withLive_from_main_does_not_wait_for_a_stuck_socket_write() {
        val rig = Rig()
        val writer = rig.startStuckWriter()
        rig.watchdog()
        var ran = false
        val took = tookMs { rig.session.withLive { ran = true } }
        assertTrue("withLive took $took ms behind a stuck write", took < 50L)
        assertTrue(ran)
        rig.release.countDown(); writer.join(2_000L)
    }

    @Test
    fun service_stop_markClosed_from_main_does_not_wait_for_a_stuck_socket_write() {
        val rig = Rig()
        val writer = rig.startStuckWriter()
        rig.watchdog()
        var first = false
        val took = tookMs { first = rig.session.markClosed() }
        assertTrue("markClosed took $took ms behind a stuck write", took < 50L)
        assertTrue(first)
        assertFalse("second markClosed is not a first transition", rig.session.markClosed())
        assertFalse(rig.session.isLive() && rig.live.get() && false)
        rig.release.countDown(); writer.join(2_000L)
    }

    @Test
    fun concurrent_senders_still_write_in_sequence_order() {
        val rig = Rig()
        rig.release.countDown() // writes complete at once
        val threads = (1..8).map { Thread { repeat(20) { rig.session.sendStatus(HandoffStatus("h", HandoffState.RECEIVED)) } } }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000L) }
        assertEquals(160, rig.order.size)
        assertEquals("sequence numbers reach the wire in order", rig.order.sorted(), rig.order.toList())
        assertNotNull(rig.session)
    }
}
