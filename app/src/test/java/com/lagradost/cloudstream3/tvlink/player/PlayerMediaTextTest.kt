package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerMediaTextTest {
    @Test
    fun status_words_cover_playing_paused_reconnecting_failed_and_buffering() {
        val base = PlayerRemoteView(visible = true, tvName = "Living Room TV")
        assertEquals("Playing on Living Room TV", PlayerMediaText.status(base.copy(playing = true)))
        assertEquals("Paused on Living Room TV", PlayerMediaText.status(base))
        assertEquals(
            "Reconnecting to Living Room TV...",
            PlayerMediaText.status(base.copy(reconnecting = true, playing = true)),
        )
        assertEquals("TV didn't respond", PlayerMediaText.status(base.copy(failed = true)))
        assertEquals("TV is buffering…", PlayerMediaText.status(base.copy(buffering = true)))
        assertEquals("Playing on TV", PlayerMediaText.status(PlayerRemoteView(visible = true, playing = true)))
    }

    @Test
    fun progress_fraction_is_clamped_and_zero_without_duration() {
        val base = PlayerRemoteView(visible = true, durationMs = 200_000L)
        assertEquals(0f, PlayerMediaText.progressFraction(base), 0.0001f)
        assertEquals(0.5f, PlayerMediaText.progressFraction(base.copy(positionMs = 100_000L)), 0.0001f)
        assertEquals(1f, PlayerMediaText.progressFraction(base.copy(positionMs = 500_000L)), 0.0001f)
        assertEquals(0f, PlayerMediaText.progressFraction(PlayerRemoteView(visible = true, positionMs = 50_000L, durationMs = 0L)), 0.0001f)
    }
    @Test
    fun seek_targets_and_controls_are_pure_and_bounded() {
        val base = PlayerRemoteView(
            visible = true,
            active = true,
            playing = true,
            positionMs = 10_000L,
            durationMs = 60_000L,
            canPlayPause = true,
            canSeek = true,
        )
        assertTrue(PlayerMediaText.canPlayPause(base))
        assertTrue(PlayerMediaText.canSeek(base))
        assertFalse(PlayerMediaText.canPlayPause(base.copy(pendingAction = PlayerAction.pause)))
        assertFalse(PlayerMediaText.canSeek(base.copy(reconnecting = true)))
        assertEquals(20_000L, PlayerMediaText.seekTargetBy(base, 10_000L))
        assertEquals(0L, PlayerMediaText.seekTargetBy(base, -20_000L))
        assertEquals(60_000L, PlayerMediaText.seekTargetBy(base, 100_000L))
        assertEquals(45_000L, PlayerMediaText.seekTargetFromSlider(base, 45_000L))
        assertEquals(60_000L, PlayerMediaText.seekTargetFromSlider(base, 90_000L))
        assertNull(PlayerMediaText.seekTargetFromSlider(base, -1L))
    }

    @Test
    fun time_format_and_sheet_labels_are_stable() {
        assertEquals("00:00", PlayerMediaText.formatTime(0L))
        assertEquals("01:05", PlayerMediaText.formatTime(65_000L))
        assertEquals("1:01:05", PlayerMediaText.formatTime(3_665_000L))
        assertEquals("-10 s", PlayerMediaText.SEEK_BACK_10)
        assertEquals("+10 s", PlayerMediaText.SEEK_FORWARD_10)
        assertEquals("TV didn't respond", PlayerMediaText.NOT_RESPONDING)
    }

    @Test
    fun option_labels_and_disabled_state_are_pure() {
        val base = PlayerRemoteView(visible = true, active = true)
        val enabled = PlayerOption(1L, "English", null)
        val disabled = PlayerOption(2L, "Hidden", "Hidden by profile")
        assertTrue(PlayerMediaText.canSelectOption(base, enabled))
        assertFalse(PlayerMediaText.canSelectOption(base, disabled))
        assertFalse(PlayerMediaText.canSelectOption(base.copy(reconnecting = true), enabled))
        assertFalse(PlayerMediaText.canSelectOption(base.copy(pendingAction = PlayerAction.play), enabled))
        assertEquals("✓ English", PlayerMediaText.optionLabel(enabled, selected = true))
        assertEquals("Hidden", PlayerMediaText.optionLabel(disabled, selected = false))
        assertEquals("Off", PlayerOption(3L, "Off").label)
    }


    @Test
    fun volume_labels_fallback_gate_and_nonzero_min_slider_are_pure() {
        val volume = PlayerVolume(min = 2, level = 8, max = 15)
        val base = PlayerRemoteView(visible = true, active = true, volume = volume)
        assertTrue(PlayerMediaText.canSetVolume(base))
        assertFalse(PlayerMediaText.canSetVolume(base.copy(volume = null)))
        assertFalse(PlayerMediaText.canSetVolume(base.copy(reconnecting = true)))
        assertFalse(PlayerMediaText.canSetVolume(base.copy(pendingVolumeLevel = 10)))
        assertFalse(PlayerMediaText.canSetVolume(base.copy(pendingAction = PlayerAction.pause)))
        assertFalse(PlayerMediaText.canSetVolume(base.copy(visible = false)))
        assertEquals("Volume", PlayerMediaText.VOLUME)
        assertEquals("TV volume", PlayerMediaText.VOLUME_SLIDER_LABEL)
        assertEquals("Use the TV remote for volume", PlayerMediaText.USE_TV_REMOTE_VOLUME)
        assertEquals(2, PlayerMediaText.volumeTargetFromSlider(volume, 1.0f))
        assertEquals(2, PlayerMediaText.volumeTargetFromSlider(volume, 2.4f))
        assertEquals(3, PlayerMediaText.volumeTargetFromSlider(volume, 2.6f))
        assertEquals(15, PlayerMediaText.volumeTargetFromSlider(volume, 99f))
        assertNull(PlayerMediaText.volumeTargetFromSlider(volume, Float.NaN))
        assertEquals(12, PlayerMediaText.volumeSteps(volume))
        assertEquals(0, PlayerMediaText.volumeSteps(PlayerVolume(0, 0, 1)))
        assertEquals(0, PlayerMediaText.volumeSteps(PlayerVolume(0, 0, 255)))
    }

}
