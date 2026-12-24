package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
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
        remote.onSnapshot(session, snapshot(), 100L)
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
}
