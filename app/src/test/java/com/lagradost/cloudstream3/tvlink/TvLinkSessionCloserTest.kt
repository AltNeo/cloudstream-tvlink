package com.lagradost.cloudstream3.tvlink

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkSessionCloserTest {
    @Test
    fun closing_from_the_main_thread_never_waits_for_a_writer_stuck_in_a_socket_write() {
        val lock = Any()
        val socketClosed = CountDownLatch(1)
        val writerInside = CountDownLatch(1)
        val transportReleased = CountDownLatch(1)
        val transportClosedCount = AtomicInteger(0)
        val transportClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val transportUsedAfterClose = java.util.concurrent.atomic.AtomicBoolean(false)
        val writer = Thread {
            synchronized(lock) {
                writerInside.countDown()
                // The socket write only returns once the raw socket is closed (what a real blocked write does).
                socketClosed.await(10, TimeUnit.SECONDS)
                if (transportClosed.get()) transportUsedAfterClose.set(true) // use-after-free would show here
            }
        }.apply { isDaemon = true; start() }
        assertTrue(writerInside.await(2, TimeUnit.SECONDS))
        val closer = TvLinkSessionCloser(
            lock = lock,
            closeSocket = { socketClosed.countDown() },
            closeTransport = {
                transportClosed.set(true)
                transportClosedCount.incrementAndGet()
                transportReleased.countDown()
            },
        )
        val started = System.nanoTime()
        closer.release() // the "designated main thread" is this test thread
        closer.release() // a second close is a no-op
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("close must return within 50 ms, took $tookMs", tookMs < 50L)
        assertTrue("transport is released once the writer has left", transportReleased.await(5, TimeUnit.SECONDS))
        writer.join(2_000L)
        assertEquals("transport released exactly once", 1, transportClosedCount.get())
        assertFalse("the writer never used the transport after it was freed", transportUsedAfterClose.get())
    }

    @Test
    fun abort_io_closes_only_the_socket_and_never_touches_the_lock() {
        val lock = Any()
        var socketClosed = 0
        var transportClosed = 0
        val closer = TvLinkSessionCloser(lock, { socketClosed++ }, { transportClosed++ }, runOnWorker = { it() })
        val holder = CountDownLatch(1)
        val done = CountDownLatch(1)
        Thread { synchronized(lock) { holder.countDown(); done.await(5, TimeUnit.SECONDS) } }.apply { isDaemon = true; start() }
        assertTrue(holder.await(2, TimeUnit.SECONDS))
        val started = System.nanoTime()
        closer.abortIo()
        closer.abortIo()
        assertTrue((System.nanoTime() - started) / 1_000_000L < 50L)
        assertEquals(1, socketClosed)
        assertEquals(0, transportClosed)
        done.countDown()
    }
}
