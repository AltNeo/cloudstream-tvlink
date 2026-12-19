package com.lagradost.cloudstream3.lanlink.transport

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InboundTransportTest {
    @Test(timeout = 15_000)
    fun transport_queue_backpressure_and_close() {
        val source = ScriptedSource(66)
        inboundTransport(source).use { transport ->
            val receiver = Async { transport.runReceiver() }
            // Each scripted frame has one complete header read and one body read.
            receiver.awaitWaiting { source.readCalls.get() >= 128 }
            assertEquals("No read of frame 65 while the queue is full", 128, source.readCalls.get())

            assertEquals(0.toByte(), transport.take()?.single())
            receiver.awaitWaiting { source.readCalls.get() >= 130 }
            assertEquals("Only one more frame fits", 130, source.readCalls.get())

            assertEquals(1.toByte(), transport.take()?.single())
            receiver.awaitWaiting { source.readCalls.get() >= 132 }
            assertEquals(132, source.readCalls.get())

            transport.close()
            transport.close()
            assertEquals(InboundEnd.LOCAL_CLOSE, receiver.result())
            assertEquals(InboundEnd.LOCAL_CLOSE, transport.end)
            assertNull("Close discards previously queued frames", transport.take())
            assertEquals(1, source.closeCalls.get())
        }
    }

    @Test(timeout = 15_000)
    fun transport_cancel_wakes_waiters() {
        assertShutdownWakesWaiters(InboundEnd.CANCELLED, InboundTransport::cancel)
        assertShutdownWakesWaiters(InboundEnd.LOCAL_CLOSE, InboundTransport::close)
    }

    private fun assertShutdownWakesWaiters(
        expected: InboundEnd,
        shutdown: (InboundTransport) -> Unit,
    ) {
        val source = ScriptedSource(0)
        inboundTransport(source).use { transport ->
            val receiver = Async { transport.runReceiver() }
            assertTrue("Receiver entered the socket read", source.readBlocked.await(3, TimeUnit.SECONDS))
            val consumer = Async { transport.take() }
            consumer.awaitWaiting()

            shutdown(transport)
            assertEquals(expected, receiver.result())
            assertNull(consumer.result())
            assertEquals(expected, transport.end)
            assertEquals(1, source.closeCalls.get())
        }
    }

    private class ScriptedSource(private val frameCount: Int) : InboundFrameSource {
        val readCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val readBlocked = CountDownLatch(1)
        private val closed = CountDownLatch(1)

        override fun read(destination: ByteArray, offset: Int, length: Int): Int {
            val call = readCalls.getAndIncrement()
            if (call >= frameCount * 2) {
                readBlocked.countDown()
                check(closed.await(5, TimeUnit.SECONDS)) { "Test socket read did not unblock" }
                return -1
            }
            if (call % 2 == 0) {
                byteArrayOf(0, 0, 0, 1).copyInto(destination, offset, endIndex = length)
                return length
            }
            destination[offset] = (call / 2).toByte()
            return 1
        }

        override fun close() {
            closeCalls.incrementAndGet()
            closed.countDown()
        }
    }

    private class Async<T>(operation: () -> T) {
        private val future = FutureTask(operation)
        private val thread = Thread(future).apply {
            isDaemon = true
            start()
        }

        fun awaitWaiting(condition: () -> Boolean = { true }) {
            val start = System.nanoTime()
            while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3)) {
                val state = thread.state
                val isWaiting = state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING
                if (condition() && isWaiting) return
                if (future.isDone) error("Operation ended instead of waiting: ${result()}")
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
            }
            error("Operation did not block at the expected point")
        }

        fun result(): T = future.get(3, TimeUnit.SECONDS)
    }
}
