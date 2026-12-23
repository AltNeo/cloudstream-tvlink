package com.lagradost.cloudstream3.tvlink.handoff

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Direct actor-core invariants: mailbox independence and session/operation effect leases. */
class HandoffActorCoreTest {
    private val origin = ActorOrigin(1L, "peer-A")

    private fun await(latch: CountDownLatch, millis: Long = 3_000L): Boolean =
        latch.await(millis, TimeUnit.MILLISECONDS)

    @Test
    fun mailbox_stays_responsive_while_irreversible_io_is_blocked_and_drops_invalidated_completion() {
        val core = HandoffActorCore("test")
        try {
            val active = CountDownLatch(1)
            core.post {
                core.update(origin, 7L, true)
                active.countDown()
            }
            assertTrue(await(active))

            val ioEntered = CountDownLatch(1)
            val releaseIo = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val operationRunning = AtomicBoolean(false)
            core.effect(
                origin = origin,
                operation = 7L,
                block = { lease ->
                    ioEntered.countDown()
                    assertTrue(releaseIo.await(3, TimeUnit.SECONDS))
                    core.irreversible(lease) { operationRunning.set(true) }
                },
                completed = { completed.countDown() },
                failed = { },
            )
            assertTrue("IO effect entered", await(ioEntered))

            // Mailbox must stay independent while the single I/O lane is blocked.
            val mailboxMarker = CountDownLatch(1)
            assertTrue(core.post { mailboxMarker.countDown() })
            assertTrue("mailbox remains responsive during blocked I/O", await(mailboxMarker))

            // Invalidate the operation before the queued irreversible block runs.
            val invalidated = CountDownLatch(1)
            core.post {
                core.update(origin, 8L, true)
                invalidated.countDown()
            }
            assertTrue(await(invalidated))
            releaseIo.countDown()
            Thread.sleep(150)
            assertFalse("completion from invalidated operation must be dropped", completed.await(50, TimeUnit.MILLISECONDS))
            assertFalse(
                "irreversible action must re-check lease after update invalidation",
                operationRunning.get(),
            )
        } finally {
            core.close()
        }
    }

    @Test
    fun close_session_prevents_queued_irreversible_action_from_running() {
        val core = HandoffActorCore("test")
        try {
            val active = CountDownLatch(1)
            core.post {
                core.update(origin, 9L, true)
                active.countDown()
            }
            assertTrue(await(active))

            val blockerEntered = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            core.effect(
                origin = origin,
                operation = 9L,
                block = {
                    blockerEntered.countDown()
                    assertTrue(releaseBlocker.await(3, TimeUnit.SECONDS))
                },
                completed = { },
                failed = { },
            )
            assertTrue(await(blockerEntered))

            val authorized = CountDownLatch(1)
            val actionRan = AtomicBoolean(false)
            val completions = AtomicInteger(0)
            core.effect(
                origin = origin,
                operation = 9L,
                guard = { authorized.countDown(); true },
                block = { lease -> core.irreversible(lease) { actionRan.set(true) } },
                completed = { completions.incrementAndGet() },
                failed = { },
            )
            assertTrue("second effect authorized/queued", await(authorized))

            val closed = CountDownLatch(1)
            core.post {
                core.closeSession(origin)
                closed.countDown()
            }
            assertTrue(await(closed))
            releaseBlocker.countDown()
            Thread.sleep(200)
            assertFalse("irreversible action must not run after closeSession", actionRan.get())
            assertEquals(0, completions.get())
        } finally {
            core.close()
        }
    }
    @Test
    fun bounded_effect_queue_rejection_is_reported_and_never_hangs() {
        val core = HandoffActorCore("test")
        try {
            val blockerEntered = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val blockerCompleted = CountDownLatch(1)
            core.prepare(
                block = {
                    blockerEntered.countDown()
                    assertTrue(releaseBlocker.await(3, TimeUnit.SECONDS))
                    "blocker"
                },
                completed = { blockerCompleted.countDown() },
                failed = { },
            )
            assertTrue(await(blockerEntered))

            val failed = CountDownLatch(1)
            val completions = AtomicInteger(0)
            repeat(48) {
                core.prepare(
                    block = { "overflow" },
                    completed = { completions.incrementAndGet() },
                    failed = { failed.countDown() },
                )
            }
            // Queue is bounded; overflow must surface as a failure callback (never block the mailbox).
            assertTrue("queue overflow reported as failed effect", await(failed, 2_000L))
            releaseBlocker.countDown()
            assertTrue(await(blockerCompleted, 2_000L))
            Thread.sleep(100)
            assertTrue(completions.get() >= 0)
        } finally {
            core.close()
        }
    }

}
