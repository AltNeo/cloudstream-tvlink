package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePlayerRemoteTest {
    private val session = PlayerRemoteSession("tv-1", "token-1", 1L, "Living Room TV")
    private val secondSession = PlayerRemoteSession("tv-1", "token-2", 2L, "Living Room TV")

    private fun snapshot(
        gen: String = "gen-1",
        seq: Long = 1L,
        active: Boolean = true,
        playing: Boolean = true,
        positionMs: Long = 10_000L,
        durationMs: Long = 300_000L,
    ) = PlayerSnapshot(
        playerGen = gen,
        seq = seq,
        active = active,
        playing = playing,
        positionMs = positionMs,
        durationMs = durationMs,
        title = "The Salt Line",
        episodeLabel = "S1 E4",
        tvName = "Living Room TV",
        capabilities = listOf("playPause", "seek"),
    )

    @Test
    fun pause_tap_issues_explicit_command_on_exact_session_then_next_snapshot_shows_paused() {
        val remote = PhonePlayerRemote(newId = { "cmd-1" })
        remote.onSessionConnected(session, 0L)
        assertTrue(remote.onSnapshot(session, snapshot(), 100L))
        assertTrue(remote.view.visible)
        assertTrue(remote.view.playing)
        assertEquals("Living Room TV", remote.view.tvName)

        val outgoing = remote.issueCommand(PlayerAction.pause, null, 200L)
        assertNotNull(outgoing)
        assertEquals(PlayerAction.pause, outgoing!!.command.action)
        assertEquals("gen-1", outgoing.command.playerGen)
        assertEquals("cmd-1", outgoing.command.id)
        assertEquals("tv-1", outgoing.peerId)
        assertEquals("token-1", outgoing.sessionToken)
        assertEquals(1L, outgoing.sessionGeneration)
        assertTrue(remote.view.pending)
        assertTrue("no optimistic pause", remote.view.playing)

        // A newer snapshot for the same generation confirms paused and clears pending.
        val paused = snapshot(seq = 2L, playing = false, positionMs = 10_000L)
        assertTrue(remote.onSnapshot(session, paused, 300L))
        assertFalse(remote.view.playing)
        assertFalse(remote.view.pending)
        assertFalse(remote.view.failed)
        assertEquals("Living Room TV", remote.view.tvName)
    }

    @Test
    fun stale_seq_and_late_old_session_are_ignored() {
        val remote = PhonePlayerRemote()
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(seq = 5L, playing = true), 100L)
        assertFalse(remote.onSnapshot(session, snapshot(seq = 5L, playing = false), 200L))
        assertFalse(remote.onSnapshot(session, snapshot(seq = 4L, playing = false), 200L))
        assertTrue(remote.view.playing)

        // Reconnect gets a new exact session; snapshots from the old one must not restore anything.
        remote.onSessionDisconnected(session, 300L)
        remote.onSessionConnected(secondSession, 400L)
        assertFalse(remote.onSnapshot(session, snapshot(gen = "gen-2", seq = 1L), 500L))
        assertTrue(remote.onSnapshot(secondSession, snapshot(gen = "gen-1", seq = 6L), 500L))
        assertTrue(remote.onSnapshot(secondSession, snapshot(gen = "gen-2", seq = 1L), 600L))
        assertEquals("gen-2", remote.view.playerGen)
        // A delayed snapshot from the retired generation must not replace the new one.
        assertFalse(remote.onSnapshot(secondSession, snapshot(gen = "gen-1", seq = 99L), 700L))
        assertEquals("gen-2", remote.view.playerGen)
    }

    @Test
    fun new_generation_clears_pending_and_inactive_snapshot_hides_bar() {
        val remote = PhonePlayerRemote(newId = { "cmd-1" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(), 100L)
        remote.issueCommand(PlayerAction.pause, null, 200L)
        assertTrue(remote.view.pending)

        assertTrue(remote.onSnapshot(session, snapshot(gen = "gen-2", seq = 1L, playing = true), 300L))
        assertFalse(remote.view.pending)
        assertEquals("gen-2", remote.view.playerGen)

        assertTrue(remote.onSnapshot(session, snapshot(gen = "gen-2", seq = 2L, active = false), 400L))
        assertFalse(remote.view.visible)
    }

    @Test
    fun pending_times_out_after_five_seconds_and_failure_clears_on_next_snapshot() {
        val remote = PhonePlayerRemote(newId = { "cmd-1" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(playing = false), 100L)
        assertNotNull(remote.issueCommand(PlayerAction.pause, null, 1_000L))
        assertFalse(remote.tick(5_999L))
        assertTrue(remote.view.pending)
        assertTrue(remote.tick(6_000L))
        assertFalse(remote.view.pending)
        assertTrue(remote.view.failed)
        assertTrue(remote.onSnapshot(session, snapshot(seq = 2L, playing = false), 7_000L))
        assertFalse(remote.view.failed)
        assertFalse(remote.view.playing)
    }

    @Test
    fun disconnect_retains_reconnecting_bar_for_ten_seconds_then_hides() {
        val remote = PhonePlayerRemote()
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(), 100L)
        remote.onSessionDisconnected(session, 1_000L)
        assertTrue(remote.view.visible)
        assertTrue(remote.view.reconnecting)
        assertEquals("Living Room TV", remote.view.tvName)
        assertFalse(remote.tick(10_999L))
        assertTrue(remote.view.visible)
        assertTrue(remote.tick(11_000L))
        assertFalse(remote.view.visible)
        assertFalse(remote.view.reconnecting)
    }

    @Test
    fun reconnect_within_retention_uses_fresh_snapshot_and_clears_reconnecting() {
        val remote = PhonePlayerRemote()
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(), 100L)
        remote.onSessionDisconnected(session, 1_000L)
        remote.onSessionConnected(secondSession, 2_000L)
        assertTrue(remote.view.reconnecting)
        assertTrue(remote.onSnapshot(secondSession, snapshot(gen = "gen-2", seq = 1L, playing = false), 3_000L))
        assertFalse(remote.view.reconnecting)
        assertFalse(remote.view.playing)
        assertFalse(remote.view.visible.not())
    }



    @Test
    fun option_selection_pending_validation_and_timeout() {
        val remote = PhonePlayerRemote(newId = { "opt-cmd" })
        val withOptions = snapshot(gen = "gen-opt", seq = 1L, playing = false).copy(
            sourceOptions = listOf(
                PlayerOption(11L, "Source A"),
                PlayerOption(12L, "Hidden", "Hidden by profile"),
                PlayerOption(13L, "Source B"),
            ),
            selectedSourceId = 11L,
            subtitleOptions = listOf(PlayerOption(21L, "Off"), PlayerOption(22L, "Embedded")),
            selectedSubtitleId = 22L,
        )
        remote.onSessionConnected(session, 0L)
        assertTrue(remote.onSnapshot(session, withOptions, 100L))
        assertNull("selected option is a no-op", remote.issueOptionCommand(PlayerOptionGroup.source, 11L, 200L))
        assertNull("disabled option rejected", remote.issueOptionCommand(PlayerOptionGroup.source, 12L, 200L))

        val outgoing = remote.issueOptionCommand(PlayerOptionGroup.source, 13L, 200L)
        assertNotNull(outgoing)
        assertEquals(PlayerOptionGroup.source, outgoing!!.command.group)
        assertEquals(13L, outgoing.command.optionId)
        assertEquals("gen-opt", outgoing.command.playerGen)
        assertEquals("opt-cmd", outgoing.command.id)
        assertEquals(PlayerOptionGroup.source, remote.view.pendingOptionGroup)
        assertTrue(remote.view.pending)
        assertNull("play/pause blocked while option pending", remote.issueCommand(PlayerAction.pause, null, 250L))
        assertNull("second option blocked while pending", remote.issueOptionCommand(PlayerOptionGroup.subtitles, 21L, 250L))

        val updated = withOptions.copy(seq = 2L, selectedSourceId = 13L)
        assertTrue(remote.onSnapshot(session, updated, 300L))
        assertFalse(remote.view.pending)
        assertNull(remote.view.pendingOptionGroup)
        assertEquals(13L, remote.view.selectedSourceId)

        val pendingAgain = remote.issueOptionCommand(PlayerOptionGroup.subtitles, 21L, 1_000L)
        assertNotNull(pendingAgain)
        assertTrue(remote.tick(5_999L).not())
        assertTrue(remote.tick(6_000L))
        assertFalse(remote.view.pending)
        assertTrue(remote.view.failed)
        assertNull(remote.view.pendingOptionGroup)
    }

    @Test
    fun commands_stay_disabled_while_reconnecting_until_fresh_session_snapshot() {
        val remote = PhonePlayerRemote(newId = { "cmd-new" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(gen = "gen-old", seq = 3L), 100L)
        assertNotNull(remote.issueCommand(PlayerAction.pause, null, 150L))
        remote.onSessionDisconnected(session, 200L)
        assertNull("no command while disconnected", remote.issueCommand(PlayerAction.pause, null, 250L))

        remote.onSessionConnected(secondSession, 300L)
        assertTrue(remote.view.reconnecting)
        assertNull("no command before fresh session snapshot", remote.issueCommand(PlayerAction.pause, null, 350L))
        assertTrue(remote.onSnapshot(secondSession, snapshot(gen = "gen-old", seq = 1L), 400L))
        assertFalse(remote.view.reconnecting)
        val outgoing = remote.issueCommand(PlayerAction.pause, null, 450L)
        assertNotNull(outgoing)
        assertEquals("token-2", outgoing!!.sessionToken)
        assertEquals(2L, outgoing.sessionGeneration)
        assertEquals("gen-old", outgoing.command.playerGen)
    }


    @Test
    fun latency_confirmation_waits_for_matching_post_click_snapshot_and_ignores_retired_gen() {
        val remote = PhonePlayerRemote(newId = { "cmd-latency" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(gen = "gen-1", seq = 1L, playing = true), 100L)
        assertNotNull(remote.issueCommand(PlayerAction.pause, null, 1_000L))

        // Old periodic snapshot with a newer seq but pre-action state must not fake confirmation.
        assertTrue(remote.onSnapshot(session, snapshot(gen = "gen-1", seq = 2L, playing = true), 1_100L))
        assertNull(remote.takeConfirmation())

        // Matching post-click snapshot confirms with bounded monotonic duration.
        assertTrue(remote.onSnapshot(session, snapshot(gen = "gen-1", seq = 3L, playing = false), 1_200L))
        val confirmation = remote.takeConfirmation()
        assertNotNull(confirmation)
        assertEquals(PlayerAction.pause, confirmation!!.action)
        assertEquals(200L, confirmation.elapsedMs)
        assertNull(remote.takeConfirmation())

        // A later command whose snapshot is replaced by a new generation never confirms on old gen.
        assertNotNull(remote.issueCommand(PlayerAction.play, null, 2_000L))
        assertTrue(remote.onSnapshot(session, snapshot(gen = "gen-2", seq = 1L, playing = true), 2_100L))
        assertNull(remote.takeConfirmation())
        assertFalse(remote.onSnapshot(session, snapshot(gen = "gen-1", seq = 4L, playing = true), 2_200L))
        assertNull(remote.takeConfirmation())
    }

    @Test
    fun latency_confirmation_skips_when_baseline_already_matches_and_clamps_seek() {
        val remote = PhonePlayerRemote(newId = { "cmd-seek" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(seq = 1L, playing = false, positionMs = 10_000L), 100L)

        // Pause while already paused: no fake confirmation even on newer state-matching snapshot.
        assertNotNull(remote.issueCommand(PlayerAction.pause, null, 500L))
        assertTrue(remote.onSnapshot(session, snapshot(seq = 2L, playing = false, positionMs = 10_000L), 600L))
        assertNull(remote.takeConfirmation())
        assertEquals(PlayerAction.pause, remote.takeSkippedConfirmation())
        assertNull(remote.takeSkippedConfirmation())

        // Seek near current position is baseline-matched: report skipped, never success latency.
        assertNotNull(remote.issueCommand(PlayerAction.seekTo, 10_500L, 700L))
        assertTrue(remote.onSnapshot(session, snapshot(seq = 3L, playing = false, positionMs = 10_500L), 800L))
        assertNull(remote.takeConfirmation())
        assertEquals(PlayerAction.seekTo, remote.takeSkippedConfirmation())
        assertNull(remote.takeSkippedConfirmation())

        // Seek beyond duration confirms against the clamped target.
        assertNotNull(remote.issueCommand(PlayerAction.seekTo, 400_000L, 900L))
        assertTrue(remote.onSnapshot(session, snapshot(seq = 4L, playing = false, positionMs = 300_000L), 1_050L))
        val confirmation = remote.takeConfirmation()
        assertNotNull(confirmation)
        assertEquals(PlayerAction.seekTo, confirmation!!.action)
        assertEquals(150L, confirmation.elapsedMs)
    }

    @Test
    fun baseline_matched_skip_is_not_reported_until_post_click_matching_snapshot() {
        val remote = PhonePlayerRemote(newId = { "cmd-near" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(seq = 1L, playing = false, positionMs = 10_000L), 100L)
        assertNotNull(remote.issueCommand(PlayerAction.seekTo, 10_500L, 200L))

        // A newer snapshot that does not match the seek target must not emit skip yet.
        assertTrue(remote.onSnapshot(session, snapshot(seq = 2L, playing = false, positionMs = 20_000L), 300L))
        assertNull(remote.takeConfirmation())
        assertNull(remote.takeSkippedConfirmation())

        // Matching post-click snapshot reports skip once, without success latency.
        assertTrue(remote.onSnapshot(session, snapshot(seq = 3L, playing = false, positionMs = 10_500L), 400L))
        assertNull(remote.takeConfirmation())
        assertEquals(PlayerAction.seekTo, remote.takeSkippedConfirmation())
        assertNull(remote.takeSkippedConfirmation())
    }

    @Test
    fun seek_command_requires_capability_and_bounds() {
        val remote = PhonePlayerRemote(newId = { "cmd-seek" })
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, snapshot(positionMs = 20_000L), 100L)
        val outgoing = remote.issueCommand(PlayerAction.seekTo, 30_000L, 200L)
        assertNotNull(outgoing)
        assertEquals(PlayerAction.seekTo, outgoing!!.command.action)
        assertEquals(30_000L, outgoing.command.arg)
        // Pending blocks a second command until the next snapshot.
        assertNull(remote.issueCommand(PlayerAction.seekTo, 40_000L, 250L))
    }

    @Test
    fun reconnect_while_option_pending_clears_pending_option_and_view_for_immediate_commands() {
        val remote = PhonePlayerRemote()
        val withOptions = snapshot(gen = "gen-opt", seq = 1L, playing = false).copy(
            sourceOptions = listOf(
                PlayerOption(11L, "Source A"),
                PlayerOption(13L, "Source B"),
            ),
            selectedSourceId = 11L,
            subtitleOptions = listOf(PlayerOption(21L, "Off"), PlayerOption(22L, "Embedded")),
            selectedSubtitleId = 21L,
        )
        remote.onSessionConnected(session, 0L)
        assertTrue(remote.onSnapshot(session, withOptions, 100L))
        assertNotNull(remote.issueOptionCommand(PlayerOptionGroup.source, 13L, 200L))
        assertNotNull(remote.view.pendingOptionGroup)

        remote.onSessionDisconnected(session, 300L)
        assertFalse(remote.view.pending)
        assertNull(remote.view.pendingOptionGroup)
        remote.onSessionConnected(secondSession, 400L)
        assertTrue(remote.view.reconnecting)
        assertFalse(remote.view.pending)
        assertNull(remote.view.pendingOptionGroup)
        assertNull(remote.view.pendingOptionId)
        assertNull("no command before fresh reconnect snapshot", remote.issueCommand(PlayerAction.pause, null, 450L))

        val fresh = withOptions.copy(playerGen = "gen-new", seq = 1L, selectedSourceId = 11L)
        assertTrue(remote.onSnapshot(secondSession, fresh, 500L))
        assertFalse(remote.view.reconnecting)
        assertNotNull(
            "play command must not wait for old option timeout after reconnect",
            remote.issueCommand(PlayerAction.pause, null, 550L),
        )
        assertTrue(remote.onSnapshot(secondSession, fresh.copy(seq = 2L), 600L))

        // Same reconnect path for issuing a fresh option command immediately.
        assertNotNull(remote.issueOptionCommand(PlayerOptionGroup.source, 13L, 650L))
        remote.onSessionDisconnected(secondSession, 700L)
        val thirdSession = PlayerRemoteSession("tv-1", "token-3", 3L, "Living Room TV")
        remote.onSessionConnected(thirdSession, 800L)
        assertNull(remote.view.pendingOptionGroup)
        assertTrue(remote.onSnapshot(thirdSession, fresh.copy(playerGen = "gen-new-3", seq = 1L), 900L))
        assertNotNull(
            "option command must not wait for old option timeout after reconnect",
            remote.issueOptionCommand(PlayerOptionGroup.source, 13L, 950L),
        )
    }


    @Test
    fun volume_snapshot_is_truth_pending_is_exclusive_and_tv_remote_changes_update() {
        val remote = PhonePlayerRemote(newId = { "vol-cmd" })
        val withVolume = snapshot(gen = "gen-vol", seq = 1L, playing = false).copy(
            volume = PlayerVolume(min = 2, level = 8, max = 15),
        )
        remote.onSessionConnected(session, 0L)
        assertTrue(remote.onSnapshot(session, withVolume, 100L))
        assertEquals(PlayerVolume(2, 8, 15), remote.view.volume)
        assertNull("same level is a no-op", remote.issueVolumeCommand(8, 150L))
        assertNull("below min rejected", remote.issueVolumeCommand(1, 150L))
        assertNull("above max rejected", remote.issueVolumeCommand(16, 150L))

        val outgoing = remote.issueVolumeCommand(10, 200L)
        assertNotNull(outgoing)
        assertEquals(10, outgoing!!.command.level)
        assertEquals("gen-vol", outgoing.command.playerGen)
        assertEquals("vol-cmd", outgoing.command.id)
        assertEquals(10, remote.view.pendingVolumeLevel)
        assertTrue(remote.view.pending)
        assertEquals("no optimistic level", 8, remote.view.volume?.level)
        assertNull("conflicts with play/pause", remote.issueCommand(PlayerAction.pause, null, 250L))
        assertNull("conflicts with options", remote.issueOptionCommand(PlayerOptionGroup.source, 11L, 250L))
        assertNull("conflicts with another volume", remote.issueVolumeCommand(11, 250L))

        val confirmed = withVolume.copy(seq = 2L, volume = PlayerVolume(2, 10, 15))
        assertTrue(remote.onSnapshot(session, confirmed, 300L))
        assertNull(remote.view.pendingVolumeLevel)
        assertFalse(remote.view.pending)
        assertEquals(10, remote.view.volume?.level)

        // TV-remote volume changes arrive as snapshot truth without any phone command.
        val tvRemote = confirmed.copy(seq = 3L, volume = PlayerVolume(2, 5, 15))
        assertTrue(remote.onSnapshot(session, tvRemote, 400L))
        assertEquals(5, remote.view.volume?.level)

        assertTrue(remote.onSnapshot(session, tvRemote.copy(seq = 4L, volume = null), 500L))
        assertNull(remote.view.volume)
        assertNull("unavailable volume cannot issue", remote.issueVolumeCommand(6, 550L))
    }

    @Test
    fun volume_pending_times_out_and_clears_on_reconnect_before_fresh_commands() {
        val remote = PhonePlayerRemote(newId = { "vol-id" })
        val withVolume = snapshot(gen = "gen-vol", seq = 1L, playing = false).copy(
            volume = PlayerVolume(min = 0, level = 8, max = 15),
            sourceOptions = listOf(PlayerOption(11L, "A"), PlayerOption(13L, "B")),
            selectedSourceId = 11L,
        )
        remote.onSessionConnected(session, 0L)
        remote.onSnapshot(session, withVolume, 100L)
        val first = remote.issueVolumeCommand(10, 1_000L)
        assertNotNull(first)
        assertFalse(remote.tick(5_999L))
        assertTrue(remote.tick(6_000L))
        assertNull(remote.view.pendingVolumeLevel)
        assertTrue(remote.view.failed)
        assertTrue(remote.onSnapshot(session, withVolume.copy(seq = 2L), 7_000L))
        assertFalse(remote.view.failed)

        assertNotNull(remote.issueVolumeCommand(10, 7_100L))
        remote.onSessionDisconnected(session, 7_200L)
        assertNull(remote.view.pendingVolumeLevel)
        remote.onSessionConnected(secondSession, 7_300L)
        assertNull(remote.view.pendingVolumeLevel)
        assertNull(remote.issueCommand(PlayerAction.pause, null, 7_350L))
        assertTrue(remote.onSnapshot(secondSession, withVolume.copy(playerGen = "gen-new", seq = 1L), 7_400L))
        assertFalse(remote.view.reconnecting)
        assertNotNull("fresh snapshot allows immediate volume command", remote.issueVolumeCommand(9, 7_450L))
        assertTrue(remote.onSnapshot(secondSession, withVolume.copy(playerGen = "gen-new", seq = 2L), 7_500L))
        assertNotNull("fresh snapshot allows immediate play command", remote.issueCommand(PlayerAction.pause, null, 7_550L))
    }


    @Test
    fun phone_position_extrapolates_while_playing_caps_and_corrects_from_next_snapshot() {
        val remote = PhonePlayerRemote()
        remote.onSessionConnected(session, 0L)
        val playing = snapshot(seq = 1L, playing = true, positionMs = 10_000L, durationMs = 12_000L)
        assertTrue(remote.onSnapshot(session, playing, 1_000L))
        assertTrue(remote.needsTicker())
        assertTrue(remote.tick(1_500L))
        assertEquals(10_500L, remote.view.positionMs)
        assertTrue(remote.tick(5_000L))
        assertEquals(12_000L, remote.view.positionMs)
        assertFalse(remote.tick(6_000L))
        assertEquals(12_000L, remote.view.positionMs)

        // Next snapshot corrects the extrapolated clock and becomes the new base.
        val corrected = playing.copy(seq = 2L, positionMs = 4_000L)
        assertTrue(remote.onSnapshot(session, corrected, 7_000L))
        assertEquals(4_000L, remote.view.positionMs)
        assertTrue(remote.tick(8_500L))
        assertEquals(5_500L, remote.view.positionMs)

        // Paused snapshot freezes and stops the ticker demand.
        val paused = corrected.copy(seq = 3L, playing = false, positionMs = 6_000L)
        assertTrue(remote.onSnapshot(session, paused, 9_000L))
        assertFalse(remote.needsTicker())
        assertFalse(remote.tick(20_000L))
        assertEquals(6_000L, remote.view.positionMs)
    }

    @Test
    fun ticker_is_needed_only_for_deadlines_or_visible_playing_bar() {
        val remote = PhonePlayerRemote()
        remote.onSessionConnected(session, 0L)
        assertFalse(remote.needsTicker())
        remote.onSnapshot(session, snapshot(seq = 1L, playing = false), 100L)
        assertFalse(remote.needsTicker())
        remote.onSessionDisconnected(session, 1_000L)
        assertTrue("reconnect retention deadline needs ticker", remote.needsTicker())
        assertFalse(remote.tick(10_999L))
        assertTrue(remote.tick(11_000L))
        assertFalse("hidden bar stops ticker", remote.needsTicker())
        remote.onSessionConnected(secondSession, 12_000L)
        remote.onSnapshot(secondSession, snapshot(gen = "gen-2", seq = 1L, playing = true), 12_100L)
        assertTrue("visible playing bar needs ticker", remote.needsTicker())
        assertNotNull(remote.issueCommand(PlayerAction.pause, null, 12_200L))
        assertTrue("pending command needs ticker", remote.needsTicker())
    }

}
