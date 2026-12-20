package com.lagradost.cloudstream3.tvlink

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverDispatchConcurrencyTest {
    @Test
    fun receiver_dispatch_cannot_run_after_completed_cross_thread_fence() {
        val checkingPin = CountDownLatch(1)
        val releasePin = CountDownLatch(1)
        val fencing = CountDownLatch(1)
        val fenced = CountDownLatch(1)
        val actionAfterFence = AtomicBoolean()
        val pause = AtomicBoolean()
        val gate = receiverDispatchAuthorization {
            if (pause.get()) {
                checkingPin.countDown()
                require(releasePin.await(3, TimeUnit.SECONDS))
            }
            true
        }
        val authorization = gate.startAuthorization()
        val session = Any()
        gate.registerAuthenticatedSession(authorization, session, "tv-1")
        pause.set(true)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val dispatch = pool.submit {
                gate.dispatch(session) { actionAfterFence.set(fenced.count == 0L) }
            }
            assertTrue(checkingPin.await(3, TimeUnit.SECONDS))
            val fence = pool.submit {
                fencing.countDown()
                gate.fenceAuthorization()
                fenced.countDown()
            }
            assertTrue(fencing.await(3, TimeUnit.SECONDS))
            fenced.await(200, TimeUnit.MILLISECONDS)
            releasePin.countDown()
            dispatch.get(3, TimeUnit.SECONDS)
            fence.get(3, TimeUnit.SECONDS)
            assertFalse("TVLINK-RED:receiver_dispatch_cannot_run_after_completed_cross_thread_fence", actionAfterFence.get())
            assertFalse(gate.dispatch(session) { error("Post-fence action") })
        } finally {
            releasePin.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun receiver_registration_after_racing_fence_retains_no_session() {
        val checkingPin = CountDownLatch(1)
        val releasePin = CountDownLatch(1)
        val fencing = CountDownLatch(1)
        val fenced = CountDownLatch(1)
        val gate = receiverDispatchAuthorization {
            checkingPin.countDown()
            require(releasePin.await(3, TimeUnit.SECONDS))
            true
        }
        val authorization = gate.startAuthorization()
        val session = Any()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val registration = pool.submit { gate.registerAuthenticatedSession(authorization, session, "tv-1") }
            assertTrue(checkingPin.await(3, TimeUnit.SECONDS))
            val fence = pool.submit {
                fencing.countDown()
                gate.fenceAuthorization()
                fenced.countDown()
            }
            assertTrue(fencing.await(3, TimeUnit.SECONDS))
            fenced.await(200, TimeUnit.MILLISECONDS)
            releasePin.countDown()
            registration.get(3, TimeUnit.SECONDS)
            fence.get(3, TimeUnit.SECONDS)
            assertEquals("TVLINK-RED:receiver_registration_after_racing_fence_retains_no_session", 0, gate.retainedSessionCountForTest())
            assertFalse(gate.dispatch(session) { error("Late registration dispatched") })
        } finally {
            releasePin.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun receiver_closed_session_metadata_stays_bounded() {
        val gate = receiverDispatchAuthorization { true }
        val authorization = gate.startAuthorization()
        repeat(512) {
            val session = Any()
            gate.registerAuthenticatedSession(authorization, session, "tv-1")
            assertTrue(gate.dispatch(session) {})
            gate.closeSession(session)
            assertFalse(gate.dispatch(session) { error("Closed session dispatched") })
        }
        assertTrue("TVLINK-RED:receiver_closed_session_metadata_stays_bounded", gate.retainedSessionCountForTest() <= 1)
    }
}
