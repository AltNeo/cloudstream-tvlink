package com.lagradost.cloudstream3.tvlink.lockscreen

import com.lagradost.cloudstream3.lanlink.remote.PhonePlayerRemote
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drives the REAL phone remote-state model (hide on TV close, hide ~10 s after link loss). */
class LockscreenRealStateTest {
    private val s1 = PlayerRemoteSession("tv", "t1", 1L, "Living Room TV")
    private val s2 = PlayerRemoteSession("tv", "t2", 2L, "Living Room TV")
    private val sec = 1_000L

    private fun snap(gen: String, seq: Long, active: Boolean = true) = PlayerSnapshot(
        playerGen = gen, seq = seq, active = active, playing = active, positionMs = 5_000L, durationMs = 60_000L,
        title = "Show", episodeLabel = "S1 E1", tvName = "Living Room TV", capabilities = listOf("playPause", "seek"),
    )

    private class Rig {
        var now = 0L
        val remote = PhonePlayerRemote()
        val policy = LockscreenPolicy()
        var linkReady = false
        fun eval(keep: Long = 0L) = policy.evaluate(remote.view, linkReady, now, keep)
        fun tick() { remote.tick(now) }
    }

    private fun playing(r: Rig) {
        r.linkReady = true
        r.remote.onSessionConnected(s1, r.now)
        r.remote.onSnapshot(s1, snap("g1", 1), r.now)
        r.eval() // the controller observes every published state
    }

    @Test fun tv_close_keeps_service_90s_waiting_then_stops() {
        val r = Rig(); playing(r)
        assertTrue(r.eval().wantService)
        r.now += 10 * sec
        r.remote.onSnapshot(s1, snap("g1", 2, active = false), r.now)
        assertFalse(r.remote.view.visible)
        val gap = r.eval()
        assertTrue(gap.wantService); assertTrue(gap.holdLink); assertTrue(gap.waiting)
        assertNotNull(gap.view)
        r.now += 89 * sec
        assertTrue(r.eval().holdLink)
        r.now += 2 * sec
        val gone = r.eval()
        assertFalse(gone.wantService); assertFalse(gone.holdLink)
    }

    @Test fun next_episode_arriving_in_the_gap_resumes_live_without_waiting() {
        val r = Rig(); playing(r)
        r.remote.onSnapshot(s1, snap("g1", 2, active = false), r.now)
        r.now += 30 * sec
        assertTrue(r.eval().waiting)
        r.remote.onSnapshot(s1, snap("g2", 1), r.now)
        val d = r.eval()
        assertTrue(d.wantService); assertFalse(d.waiting)
        assertEquals("g2", d.view?.playerGen)
    }

    @Test fun expecting_next_extends_gap_but_never_beyond_three_minutes() {
        val r = Rig(); playing(r)
        r.remote.onSnapshot(s1, snap("g1", 2, active = false), r.now)
        assertTrue(r.eval(keep = r.now + 10 * 60_000L).holdLink)   // closedSince = now
        r.now += 170 * sec
        assertTrue(r.eval(keep = 10 * 60_000L).holdLink)
        r.now += 11 * sec
        assertFalse(r.eval(keep = 10 * 60_000L).holdLink)
    }

    @Test fun link_loss_keeps_hold_after_view_hides_and_stops_after_five_minutes() {
        val r = Rig(); playing(r)
        assertTrue(r.eval().wantService)
        r.linkReady = false
        r.remote.onSessionDisconnected(s1, r.now)
        assertTrue(r.remote.view.reconnecting)
        assertTrue(r.eval().holdLink)
        r.now += 11 * sec
        r.tick()
        assertFalse("real model hides the view after ~10 s", r.remote.view.visible)
        val d = r.eval()
        assertTrue(d.holdLink); assertTrue(d.waiting)
        r.now += 4 * 60_000L
        assertTrue(r.eval().holdLink)
        r.now += 61 * sec
        assertFalse(r.eval().holdLink)
        assertFalse(r.eval().wantService)
    }

    @Test fun link_restored_before_five_minutes_resumes_on_fresh_snapshot() {
        val r = Rig(); playing(r)
        r.linkReady = false
        r.remote.onSessionDisconnected(s1, r.now)
        r.now += 120 * sec; r.tick()
        assertTrue(r.eval().holdLink)
        r.linkReady = true
        r.remote.onSessionConnected(s2, r.now)
        r.remote.onSnapshot(s2, snap("g1", 1), r.now)
        val d = r.eval()
        assertTrue(d.wantService); assertFalse(d.waiting)
        r.now += 10 * 60_000L
        assertTrue("timers reset after recovery", r.eval().holdLink)
    }

    @Test fun dismiss_during_gap_keeps_service_off_until_new_player() {
        val r = Rig(); playing(r)
        r.remote.onSnapshot(s1, snap("g1", 2, active = false), r.now)
        r.policy.dismiss(r.remote.view)
        assertFalse(r.eval().wantService)
        r.remote.onSnapshot(s1, snap("g2", 1), r.now)
        assertTrue(r.eval().wantService)
    }
}
