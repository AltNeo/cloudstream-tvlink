package com.lagradost.cloudstream3.tvlink.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerArtworkExecutorTest {
    @Test
    fun poster_executor_is_process_wide_shared_daemon() {
        val first = PlayerArtworkExecutor.executor
        val second = PlayerArtworkExecutor.executor
        assertSame("all player ports share one poster executor", first, second)
        val done = CountDownLatch(1)
        val threadName = AtomicReference<String>()
        val daemon = AtomicBoolean(false)
        first.execute {
            threadName.set(Thread.currentThread().name)
            daemon.set(Thread.currentThread().isDaemon)
            done.countDown()
        }
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertEquals("tvlink-poster", threadName.get())
        assertTrue(daemon.get())
    }
}
