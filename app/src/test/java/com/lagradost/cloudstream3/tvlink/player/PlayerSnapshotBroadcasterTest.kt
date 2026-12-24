package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSnapshotBroadcasterTest {
    private class ManualExecutor : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private fun snapshot(seq: Long) = PlayerSnapshot(
        playerGen = "gen-1",
        seq = seq,
        active = true,
        playing = seq % 2L == 0L,
        positionMs = seq * 100L,
        durationMs = 300_000L,
        title = "The Salt Line",
        tvName = "Living Room TV",
        capabilities = listOf("playPause"),
    )

    @Test
    fun coalesces_to_latest_snapshot_per_session_and_skips_closed_ones() {
        val executor = ManualExecutor()
        val logs = ArrayList<String>()
        val broadcaster = PlayerSnapshotBroadcaster(executor = executor, log = { logs += it })
        val first = ArrayList<Long>()
        val second = ArrayList<Long>()
        broadcaster.register("phone-1") { first += it.seq; true }
        broadcaster.register("phone-2") { second += it.seq; true }

        broadcaster.publish(snapshot(1L))
        broadcaster.publish(snapshot(2L))
        broadcaster.publish(snapshot(3L))
        assertEquals(2, executor.tasks.size)
        executor.runAll()
        assertEquals(listOf(3L), first)
        assertEquals(listOf(3L), second)
        assertEquals(emptyList<String>(), logs)

        broadcaster.publish(snapshot(4L))
        broadcaster.unregister("phone-1")
        executor.runAll()
        assertEquals(listOf(3L), first)
        assertEquals(listOf(3L, 4L), second)

        broadcaster.register("phone-2") { false }
        broadcaster.publish(snapshot(5L))
        executor.runAll()
        assertEquals(listOf("player-snapshot send=failed"), logs)
    }

    @Test
    fun close_clears_pending_and_prevents_future_sends() {
        val executor = ManualExecutor()
        val broadcaster = PlayerSnapshotBroadcaster(executor = executor)
        val got = ArrayList<Long>()
        broadcaster.register("phone-1") { got += it.seq; true }
        broadcaster.publish(snapshot(1L))
        broadcaster.close()
        executor.runAll()
        assertEquals(emptyList<Long>(), got)

        broadcaster.publish(snapshot(2L))
        assertFalse(executor.tasks.isNotEmpty())
    }

    @Test
    fun live_target_count_gates_the_sampling_loop() {
        val broadcaster = PlayerSnapshotBroadcaster(executor = ManualExecutor())
        assertFalse(broadcaster.hasTargets())
        broadcaster.register("phone-1") { true }
        assertTrue(broadcaster.hasTargets())
        broadcaster.register("phone-2") { true }
        broadcaster.unregister("phone-1")
        assertTrue(broadcaster.hasTargets())
        broadcaster.unregister("phone-2")
        assertFalse(broadcaster.hasTargets())
        broadcaster.close()
        assertFalse(broadcaster.hasTargets())
    }

}
