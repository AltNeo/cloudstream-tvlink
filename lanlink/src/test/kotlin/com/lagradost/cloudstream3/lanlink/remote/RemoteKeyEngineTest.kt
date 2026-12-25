package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.RemoteKey
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteKeyEngineTest {
    private class Clock : RemoteTimers {
        var now = 0L
        private class T(val at: Long, val run: () -> Unit) { var cancelled = false }
        private val tasks = ArrayList<T>()
        override fun nowMs() = now
        override fun schedule(delayMs: Long, action: () -> Unit): RemoteTimerHandle {
            val t = T(now + delayMs, action); tasks += t
            return RemoteTimerHandle { t.cancelled = true }
        }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = tasks.filter { !it.cancelled && it.at <= end }.minByOrNull { it.at } ?: break
                tasks.remove(next); now = next.at; next.run()
            }
            now = end
        }
    }

    private val clock = Clock()
    private val out = ArrayList<RemoteKeySpec>()
    private var ks = 0L
    private fun engine() = RemoteKeyEngine(clock, { out += it })
    private fun frame(key: RemoteKeyCode, phase: RemoteKeyPhase) = RemoteKey(++ks, key, phase)
    private fun RemoteKeyEngine.send(key: RemoteKeyCode, phase: RemoteKeyPhase) = onFrame(frame(key, phase))

    @Test fun tap_is_down_then_up_without_repeat() {
        val e = engine()
        e.send(RemoteKeyCode.ok, RemoteKeyPhase.down)
        clock.advance(200)
        e.send(RemoteKeyCode.ok, RemoteKeyPhase.up)
        clock.advance(2_000)
        assertEquals(listOf(RemoteKeySpec(true, RemoteKeyCode.ok, 0, false), RemoteKeySpec(false, RemoteKeyCode.ok, 0, false)), out)
    }

    @Test fun hold_repeats_after_long_press_timeout_with_flag_on_first_repeat_only() {
        val e = engine()
        e.send(RemoteKeyCode.right, RemoteKeyPhase.down)
        for (i in 1..7) { clock.advance(300); e.send(RemoteKeyCode.right, RemoteKeyPhase.hold) } // 2.1 s held
        val downs = out.filter { it.down }
        assertEquals(0, downs[0].repeatCount)
        assertEquals(1, downs[1].repeatCount); assertTrue(downs[1].longPress)
        assertTrue(downs.drop(2).none { it.longPress })
        assertEquals((0..downs.lastIndex).toList(), downs.map { it.repeatCount })
        assertTrue("about 16 repeats in 1.6 s after the long-press timeout: ${downs.size}", downs.size in 15..20)
        e.send(RemoteKeyCode.right, RemoteKeyPhase.up)
        assertFalse(out.last().down)
        val n = out.size; clock.advance(1_000); assertEquals(n, out.size)
    }

    @Test fun heartbeats_stopping_release_the_key() {
        val e = engine()
        e.send(RemoteKeyCode.down, RemoteKeyPhase.down)
        clock.advance(300); e.send(RemoteKeyCode.down, RemoteKeyPhase.hold)
        clock.advance(5_000) // phone vanished
        assertFalse(out.last().down)
        val n = out.size; clock.advance(5_000); assertEquals("no key fires after release", n, out.size)
    }

    @Test fun session_end_releases_and_nothing_replays_after_it() {
        val e = engine()
        e.send(RemoteKeyCode.left, RemoteKeyPhase.down)
        clock.advance(700)
        e.release()
        assertFalse(out.last().down)
        val n = out.size
        clock.advance(10_000); assertEquals(n, out.size)
        // A late hold/up for the old press is not a new press.
        assertFalse(e.send(RemoteKeyCode.left, RemoteKeyPhase.hold))
        assertFalse(e.send(RemoteKeyCode.left, RemoteKeyPhase.up))
        assertEquals(n, out.size)
    }

    @Test fun stale_duplicate_and_out_of_order_frames_are_dropped() {
        val e = engine()
        val down = RemoteKey(10, RemoteKeyCode.ok, RemoteKeyPhase.down)
        assertTrue(e.onFrame(down))
        assertFalse(e.onFrame(down)) // duplicate
        assertFalse(e.onFrame(RemoteKey(9, RemoteKeyCode.ok, RemoteKeyPhase.up))) // out of order
        assertEquals(1, out.size)
        assertTrue(e.onFrame(RemoteKey(11, RemoteKeyCode.ok, RemoteKeyPhase.up)))
        assertEquals(2, out.size)
    }

    @Test fun pressing_another_key_releases_the_previous_one_first() {
        val e = engine()
        e.send(RemoteKeyCode.up, RemoteKeyPhase.down)
        e.send(RemoteKeyCode.ok, RemoteKeyPhase.down)
        assertEquals(listOf(true, false, true), out.map { it.down })
        assertEquals(listOf(RemoteKeyCode.up, RemoteKeyCode.up, RemoteKeyCode.ok), out.map { it.key })
    }

    @Test fun flood_is_rate_bounded_but_release_always_works() {
        val e = engine()
        e.send(RemoteKeyCode.up, RemoteKeyPhase.down)
        var accepted = 0
        repeat(500) { if (e.send(RemoteKeyCode.up, RemoteKeyPhase.hold)) accepted++ } // same instant
        assertTrue("bounded: $accepted", accepted < 40)
        assertTrue(e.send(RemoteKeyCode.up, RemoteKeyPhase.up))
        assertFalse(out.last().down)
    }

    @Test fun non_navigation_keys_do_not_auto_repeat() {
        val e = engine()
        e.send(RemoteKeyCode.playPause, RemoteKeyPhase.down)
        for (i in 1..4) { clock.advance(400); e.send(RemoteKeyCode.playPause, RemoteKeyPhase.hold) }
        assertEquals(1, out.size)
    }
}
