package com.lagradost.cloudstream3.tvlink.lockscreen

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockscreenPolicyTest {
    private val min = 60_000L
    private fun active(gen: String? = "g1", reconnecting: Boolean = false) =
        PlayerRemoteView(visible = true, active = true, playerGen = gen, reconnecting = reconnecting, playing = true)

    @Test fun inactive_player_means_no_service_no_hold() {
        val d = LockscreenPolicy().evaluate(PlayerRemoteView(), true, 0)
        assertFalse(d.wantService); assertFalse(d.holdLink)
    }

    @Test fun active_linked_player_wants_service_and_hold() {
        val d = LockscreenPolicy().evaluate(active(), true, 0)
        assertTrue(d.wantService); assertTrue(d.holdLink)
    }

    @Test fun never_started_stays_off_even_with_hidden_view_and_lost_link() {
        val d = LockscreenPolicy().evaluate(PlayerRemoteView(), false, 0)
        assertFalse(d.wantService); assertFalse(d.holdLink)
    }

    @Test fun dismiss_ends_this_player_only_and_new_player_restarts() {
        val p = LockscreenPolicy()
        p.evaluate(active("g1"), true, 0)
        p.dismiss(active("g1"))
        assertFalse(p.evaluate(active("g1"), true, 0).wantService)
        assertTrue(p.evaluate(active("g2"), true, 1).wantService)
    }

    @Test fun notification_ask_only_on_13_plus_when_missing_and_never_asked() {
        assertTrue(NotificationAskPolicy.shouldAsk(33, granted = false, alreadyAsked = false))
        assertFalse(NotificationAskPolicy.shouldAsk(32, false, false))
        assertFalse(NotificationAskPolicy.shouldAsk(36, true, false))
        assertFalse(NotificationAskPolicy.shouldAsk(36, false, true))
    }

    @Test fun playback_state_follows_tv_and_nav_hides_until_filled() {
        val v = PlayerRemoteView(
            visible = true, active = true, playing = true, positionMs = 5_000, canSeek = true, canPlayPause = true,
        )
        val none = LockscreenPlayback.from(v, NoEpisodeNav)
        assertEquals(LockscreenPlayback.STATE_PLAYING, none.state)
        assertEquals(1f, none.speed); assertEquals(5_000, none.positionMs)
        assertFalse(none.showPrevious); assertFalse(none.showNext)
        val nav = object : TvLinkEpisodeNav {
            override val version = kotlinx.coroutines.flow.MutableStateFlow(0)
            override fun hasPrevious() = false
            override fun hasNext() = true
            override fun previous() {}
            override fun next() {}
        }
        val with = LockscreenPlayback.from(v.copy(playing = false), nav)
        assertEquals(LockscreenPlayback.STATE_PAUSED, with.state)
        assertEquals(0f, with.speed); assertTrue(with.showNext); assertFalse(with.showPrevious)
        assertEquals(LockscreenPlayback.STATE_BUFFERING, LockscreenPlayback.from(v.copy(buffering = true), nav).state)
        val gone = LockscreenPlayback.from(v.copy(reconnecting = true), nav)
        assertFalse(gone.canSeek); assertFalse(gone.showNext)
        assertEquals(LockscreenPlayback.STATE_NONE, LockscreenPlayback.from(PlayerRemoteView(), nav).state)
    }

    @Test fun volume_mapping_handles_nonzero_min_and_clamps() {
        val v = PlayerVolume(min = 2, level = 7, max = 12)
        assertEquals(10, LockscreenVolume.maxSteps(v))
        assertEquals(5, LockscreenVolume.current(v))
        assertEquals(9, LockscreenVolume.toTvLevel(v, 7))
        assertEquals(12, LockscreenVolume.toTvLevel(v, 99))
        assertEquals(8, LockscreenVolume.adjusted(v, 1))
        assertEquals(6, LockscreenVolume.adjusted(v, -1))
        assertEquals(2, LockscreenVolume.adjusted(PlayerVolume(2, 2, 12), -1))
    }
}
