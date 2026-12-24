package com.lagradost.cloudstream3.tvlink

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverPeerPresenceTest {
    @Test
    fun publish_runs_outside_mutation_lock_and_close_queues_latest_disconnected() {
        val events = CopyOnWriteArrayList<String>()
        val connectedEntered = CountDownLatch(1)
        val releaseConnected = CountDownLatch(1)
        val presence = ReceiverPeerPresence(
            onConnected = { peerId ->
                events += "Connected:$peerId"
                connectedEntered.countDown()
                assertTrue(releaseConnected.await(3, TimeUnit.SECONDS))
            },
            onDisconnected = { peerId -> events += "Disconnected:$peerId" },
        )
        val session = Any()
        presence.register(session, "phone-1")
        assertTrue("mutation must not invoke callbacks", events.isEmpty())
        val publisher = thread { presence.publishPending() }
        assertTrue(connectedEntered.await(3, TimeUnit.SECONDS))

        // While the connected callback is blocked, mutation and another publish attempt
        // must stay lock-free/non-blocking; the disconnect queues behind Connected.
        val mutationDone = CountDownLatch(1)
        val closer = thread {
            presence.unregister(session)
            mutationDone.countDown()
        }
        assertTrue("close mutation must not wait for callback", mutationDone.await(1, TimeUnit.SECONDS))
        assertFalse(presence.isRegistered(session))
        val secondPublishDone = CountDownLatch(1)
        val secondPublisher = thread {
            presence.publishPending()
            secondPublishDone.countDown()
        }
        assertTrue("second publisher must not wait for blocked callback", secondPublishDone.await(1, TimeUnit.SECONDS))
        assertEquals(listOf("Connected:phone-1"), events)

        releaseConnected.countDown()
        publisher.join(3_000)
        closer.join(3_000)
        secondPublisher.join(3_000)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (events.size < 2 && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(listOf("Connected:phone-1", "Disconnected:phone-1"), events)

        // Repeated close after the transition and publish are no-ops.
        presence.unregister(session)
        presence.publishPending()
        assertEquals(listOf("Connected:phone-1", "Disconnected:phone-1"), events)
    }

    @Test
    fun multiple_sessions_for_one_peer_publish_balanced_first_and_last_transitions() {
        val events = CopyOnWriteArrayList<String>()
        val presence = ReceiverPeerPresence(
            onConnected = { events += "Connected:$it" },
            onDisconnected = { events += "Disconnected:$it" },
        )
        val first = Any()
        val second = Any()
        presence.register(first, "phone-1")
        presence.register(second, "phone-1")
        presence.unregister(first)
        assertTrue(presence.isRegistered(second))
        presence.unregister(second)
        presence.unregister(second)
        presence.publishPending()
        assertEquals(listOf("Connected:phone-1", "Disconnected:phone-1"), events)
    }
}
