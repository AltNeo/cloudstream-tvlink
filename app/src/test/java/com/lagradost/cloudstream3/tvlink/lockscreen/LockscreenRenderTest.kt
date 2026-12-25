package com.lagradost.cloudstream3.tvlink.lockscreen

import android.view.KeyEvent
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockscreenRenderTest {
    private val key = RenderKey("T", "S1 E1", 1, 60_000, 3, true, true, false, false, false, null, false, "TV", true)

    @Test fun position_ticks_do_not_rebuild_or_update_playback_state() {
        val g = LockscreenRenderGate()
        assertTrue(g.decide(key, 0, 1f, 0).rebuildNotification)
        var rebuilds = 0; var updates = 0
        for (i in 1..40) { // 10 s at 4 Hz, position advancing in real time
            val d = g.decide(key, i * 250L, 1f, i * 250L)
            if (d.rebuildNotification) rebuilds++
            if (d.updatePlaybackState) updates++
        }
        assertEquals(0, rebuilds); assertEquals(0, updates)
    }

    @Test fun seek_drift_and_key_changes_update() {
        val g = LockscreenRenderGate()
        g.decide(key, 0, 1f, 0)
        assertTrue(g.decide(key, 30_000, 1f, 1_000).updatePlaybackState)       // seek
        assertFalse(g.decide(key, 31_500, 1f, 2_500).updatePlaybackState)      // on track
        assertTrue(g.decide(key, 31_600, 1f, 20_000).updatePlaybackState)      // stalled: drift > 2 s
        val paused = g.decide(key.copy(state = 2), 40_000, 0f, 21_000)
        assertTrue(paused.rebuildNotification); assertTrue(paused.updatePlaybackState)
        assertTrue(g.decide(key.copy(state = 2, showNext = true), 40_000, 0f, 22_000).rebuildNotification)
        assertTrue(g.decide(key.copy(state = 2, showNext = true, hasSession = false), 40_000, 0f, 23_000).rebuildNotification)
    }

    @Test fun finding_to_starting_and_small_seeks_refresh() {
        val g = LockscreenRenderGate()
        val finding = key.copy(starting = "TV", finding = true, waiting = true)
        g.decide(finding, 0, 0f, 0)
        assertTrue("Finding -> Starting rebuilds", g.decide(finding.copy(finding = false), 0, 0f, 1).rebuildNotification)
        // paused: a 1 s seek must show
        g.decide(key.copy(state = 2), 10_000, 0f, 100)
        assertTrue(g.decide(key.copy(state = 2), 11_000, 0f, 200).updatePlaybackState)
        assertFalse(g.decide(key.copy(state = 2), 11_000, 0f, 300).updatePlaybackState)
        // playing: our own small seek is forced through
        g.decide(key, 20_000, 1f, 1_000)
        g.noteSeek()
        assertTrue(g.decide(key, 21_500, 1f, 1_000).updatePlaybackState)
        assertFalse(g.decide(key, 21_750, 1f, 1_250).updatePlaybackState)
    }

    @Test fun five_rapid_presses_step_from_pending_not_confirmed_and_settle() {
        var t = 0L
        val tr = LockscreenVolumeTracker(settleMs = 1_500, nowMs = { t })
        val v = PlayerVolume(0, 5, 15) // confirmed level never updates during the burst
        val sent = (1..5).map { t += 100; tr.press(v, 1) }
        assertEquals(listOf(6, 7, 8, 9, 10), sent)
        assertEquals(10, tr.displayLevel(v))
        t += 2_000
        assertEquals(5, tr.displayLevel(v)) // settles on the confirmed level
    }

    @Test fun presses_clamp_and_work_with_nonzero_min() {
        var t = 0L
        val tr = LockscreenVolumeTracker(nowMs = { t })
        val v = PlayerVolume(2, 3, 4)
        assertEquals(4, tr.press(v, 1)); assertEquals(4, tr.press(v, 1))
        assertEquals(2, tr.displayLevel(v))
        assertEquals(3, tr.press(v, -1)); assertEquals(2, tr.press(v, -1)); assertEquals(2, tr.press(v, -1))
        assertEquals(2, tr.setTo(v, 0))
    }

    @Test fun ask_once_marks_only_after_real_request() {
        var marked = 0
        assertFalse(askNotificationOnce(33, false, false, { false }, { marked++ }))
        assertEquals(0, marked)
        assertTrue(askNotificationOnce(33, false, false, { true }, { marked++ }))
        assertEquals(1, marked)
        assertTrue(askNotificationOnce(33, false, true, { error("no") }, { marked++ }))
        assertTrue(askNotificationOnce(30, false, false, { error("no") }, { marked++ }))
        assertEquals(1, marked)
    }
    @Test
    fun local_player_open_releases_media_session_remote_volume_and_second_card() {
        val local = LockscreenMediaPolicy.mode(
            localPlayerOpen = true,
            localMusicActive = false,
            castActive = false,
        )
        assertFalse(local.sessionActive)
        assertFalse(local.remoteVolume)
        assertFalse(local.mediaCardVisible)

        // Paused/muted local player still blocks (flag, not audio activity).
        assertTrue(LockscreenMediaPolicy.blocked(true, false, false))
        assertTrue(LockscreenMediaPolicy.blocked(false, true, false))
        assertTrue(LockscreenMediaPolicy.blocked(false, false, true))

        val tv = LockscreenMediaPolicy.mode(false, false, false)
        assertTrue(tv.sessionActive)
        assertTrue(tv.remoteVolume)
        assertTrue(tv.mediaCardVisible)
    }

    @Test
    fun media_button_keys_map_to_the_existing_session_actions() {
        assertEquals(
            TvLinkPhoneService.ACTION_PLAY,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 0, playing = false),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_PAUSE,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 0, playing = true),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_PLAY,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 0, playing = false),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_PAUSE,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.ACTION_DOWN, 0, playing = true),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_PLAY,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_DOWN, 0, playing = false),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_PAUSE,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_DOWN, 0, playing = true),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_NEXT,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0, playing = true),
        )
        assertEquals(
            TvLinkPhoneService.ACTION_PREV,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_DOWN, 0, playing = true),
        )
        // Key-up, repeat and unknown keys are ignored (never double-toggle).
        assertEquals(
            null,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_UP, 0, playing = false),
        )
        assertEquals(
            null,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.ACTION_DOWN, 1, playing = false),
        )
        assertEquals(
            null,
            MediaButtonPolicy.actionFor(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 0, playing = false),
        )
    }

}
