package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingOutboundLaneTest {
    private class ManualExecutor : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    private class RecordingPort : ContinueWatchingTvPort {
        val events = ArrayList<String>()
        var blockFirst: CountDownLatch? = null
        var enteredFirst: CountDownLatch? = null
        val firstStarted = AtomicBoolean(false)
        override fun livePhones(): List<CwLivePhone> = emptyList()
        override fun profileFor(phone: CwLivePhone) = null
        override fun profileForSession(peerId: String, token: String, generation: Long) = null
        override fun sendRequest(phone: CwLivePhone, request: ContinueWatchingRequest): Boolean {
            if (firstStarted.compareAndSet(false, true)) {
                enteredFirst?.countDown()
                blockFirst?.await(3, TimeUnit.SECONDS)
            }
            events += "request:${request.requestId}"
            return true
        }
        override fun sendCancel(phone: CwLivePhone, cancel: ContinueWatchingCancel): Boolean {
            events += "cancel:${cancel.requestId}"
            return true
        }
    }

    private fun request(id: String) = ContinueWatchingRequest(
        requestId = id,
        apiName = "Provider",
        url = "https://media.example/watch/show",
        name = "Show",
        type = WireMediaType.TvSeries,
        parentId = 2001,
        episodeId = 3002,
        episode = 2,
        season = 1,
        positionMs = 0L,
        durationMs = 300_000L,
    )

    private fun phone() = CwLivePhone("peer-a", "token-a", 1L, "Phone A", 1L, true)
    private fun pending(id: String) = CwPending(id, 2001, 3002, 2, 1, phone(), null, 0L, 60_000L)

    @Test
    fun delayed_stale_request_is_skipped_and_cancel_for_old_id_still_sent_before_new_request() {
        val executor = ManualExecutor()
        val port = RecordingPort()
        val pendingSet = HashSet<String>()
        val logs = ArrayList<String>()
        val lane = ContinueWatchingOutboundLane(
            port = { port },
            isRequestPending = { it in pendingSet },
            log = { logs += it },
            executor = executor,
        )
        pendingSet += "cw-a"
        lane.sendRequest(phone(), request("cw-a"))
        // New click replaces A with B before the queued A task executes.
        pendingSet.remove("cw-a")
        pendingSet += "cw-b"
        lane.sendCancel(pending("cw-a"))
        lane.sendRequest(phone(), request("cw-b"))
        executor.runAll()
        assertEquals(listOf("cancel:cw-a", "request:cw-b"), port.events)
        assertTrue(logs.contains("cw-send skip=stale"))
    }

    @Test
    fun fifo_lane_keeps_in_progress_request_then_cancel_then_new_request_order() {
        val port = RecordingPort()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        port.enteredFirst = entered
        port.blockFirst = release
        val executor = Executors.newSingleThreadExecutor()
        val pendingSet = HashSet<String>().apply { add("cw-a") }
        val lane = ContinueWatchingOutboundLane(
            port = { port },
            isRequestPending = { it in pendingSet },
            executor = executor,
        )
        try {
            lane.sendRequest(phone(), request("cw-a"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            // Replace while A send is already in progress; tasks queue behind it in FIFO order.
            pendingSet.remove("cw-a")
            pendingSet += "cw-b"
            lane.sendCancel(pending("cw-a"))
            lane.sendRequest(phone(), request("cw-b"))
            release.countDown()
            val deadline = System.nanoTime() + 2_000_000_000L
            while (port.events.size < 3 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(listOf("request:cw-a", "cancel:cw-a", "request:cw-b"), port.events)
        } finally {
            executor.shutdownNow()
        }
    }
}
