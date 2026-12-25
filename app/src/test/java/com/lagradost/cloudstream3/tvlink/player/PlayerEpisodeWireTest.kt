package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.PhonePlayerRemote
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteSession
import com.lagradost.cloudstream3.lanlink.remote.OutgoingPlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteText
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerEpisodeWireTest {
    private fun snapshot(
        gen: String = "gen-1",
        seq: Long = 1L,
        hasPrev: Boolean = true,
        hasNext: Boolean = true,
        nextTitle: String? = "S1:E3",
        countdown: Int? = 4,
        findingTitle: String? = "Finding S1:E3...",
        expectingNext: Boolean = false,
    ) = PlayerSnapshot(
        playerGen = gen,
        seq = seq,
        active = true,
        playing = true,
        positionMs = 10_000L,
        durationMs = 300_000L,
        title = "Placeholder Show",
        episodeLabel = "S1 E2",
        tvName = "Living Room TV",
        capabilities = listOf("playPause", "seek"),
        hasPrev = hasPrev,
        hasNext = hasNext,
        nextTitle = nextTitle,
        countdownSeconds = countdown,
        findingTitle = findingTitle,
        episodeNotice = null,
        expectingNext = expectingNext,
    )

    @Test
    fun episode_fields_round_trip_and_are_sanitized_and_bounded() {
        val original = snapshot()
        val encoded = WireCodec.encode(WireCodec.playerSnapshotEnvelope(original, 7L))
        val decoded = WireCodec.decode(encoded) as WireMessage.Known
        val payload = decoded.payload as PlayerSnapshot
        assertEquals(original, payload)
        assertEquals(PlayerEpisodeAction.next, PlayerEpisodeCommand("cmd-1", "gen-1", PlayerEpisodeAction.next).action)

        val cleaned = snapshot(nextTitle = "https://media.example/next", countdown = 99).normalized()
        assertNull("URL-like next title is dropped", cleaned.nextTitle)
        assertEquals(10, cleaned.countdownSeconds)

        var rejected = false
        try {
            WireCodec.playerSnapshotEnvelope(snapshot(countdown = 11), 1L)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("countdown over 10 rejected", rejected)
        assertNull(PlayerRemoteText.cleanLabel("https://media.example/x"))
    }

    @Test
    fun episode_command_and_cw_direction_validate_and_round_trip() {
        val command = PlayerEpisodeCommand("cmd-ep-1", "gen-1", PlayerEpisodeAction.playNow)
        val decoded = WireCodec.decode(WireCodec.encode(WireCodec.playerEpisodeCommandEnvelope(command, 1L)))
        assertTrue(decoded is WireMessage.Known)
        assertEquals(command, (decoded as WireMessage.Known).payload)

        val cw = ContinueWatchingRequest(
            requestId = "cw-next",
            apiName = "PlaceholderProvider",
            url = "https://media.example/watch",
            name = "Placeholder Show",
            type = WireMediaType.TvSeries,
            parentId = 1,
            episodeId = 2,
            episode = 2,
            season = 1,
            direction = 1,
        )
        val cwDecoded = WireCodec.decode(WireCodec.encode(WireCodec.continueWatchingRequestEnvelope(cw, 1L)))
        assertEquals(cw, (cwDecoded as WireMessage.Known).payload)
        var invalid = false
        try {
            WireCodec.continueWatchingRequestEnvelope(cw.copy(direction = 0), 1L)
        } catch (_: IllegalArgumentException) {
            invalid = true
        }
        assertTrue("direction 0 rejected", invalid)
    }

    @Test
    fun phone_remote_issues_one_pending_episode_command_and_times_out() {
        val remote = PhonePlayerRemote(newId = { "id-${System.nanoTime()}" })
        val session = PlayerRemoteSession("peer-1", "token-1", 1L, "Living Room TV")
        remote.onSessionConnected(session, 0L)
        assertTrue(remote.onSnapshot(session, snapshot(), 0L))
        assertTrue(remote.view.hasPrev)
        assertTrue(remote.view.hasNext)
        assertEquals("S1:E3", remote.view.nextTitle)
        assertEquals(4, remote.view.countdownSeconds)
        assertTrue(remote.view.expectingNext)

        val prefetchOnly = PhonePlayerRemote(newId = { "id-p" })
        prefetchOnly.onSessionConnected(session, 0L)
        prefetchOnly.onSnapshot(
            session,
            snapshot(countdown = null).copy(expectingNext = true),
            0L,
        )
        assertTrue("TV prefetch/countdown/finding signal survives without countdown", prefetchOnly.view.expectingNext)
        prefetchOnly.onSnapshot(
            session,
            snapshot(seq = 2L, countdown = null, nextTitle = null, findingTitle = null)
                .copy(expectingNext = false, hasNext = false, hasPrev = false),
            0L,
        )
        assertFalse(prefetchOnly.view.expectingNext)

        val outgoing = remote.issueEpisodeCommand(PlayerEpisodeAction.next, 100L)
        assertNotNull(outgoing)
        assertTrue(outgoing is OutgoingPlayerEpisodeCommand)
        assertEquals(PlayerEpisodeAction.next, remote.view.pendingEpisodeAction)
        assertNull("double press while pending issues no second command", remote.issueEpisodeCommand(PlayerEpisodeAction.next, 101L))
        assertTrue(remote.needsTicker())
        assertTrue(remote.tick(5_100L))
        assertNull(remote.view.pendingEpisodeAction)
        assertTrue(remote.view.failed)
    }

    @Test
    fun native_fixture_exposes_neighbors_title_without_any_phone_sent_countdown() {
        // Pure tracker emits native fields; fixture native integration is covered by PlayerEpisodeNavTest.
        val tracker = PlayerEpisodeTracker(
            nowMs = { 0L },
            autoplayEnabled = { true },
            sendRequest = { _, onResult -> onResult(false) },
            launchStaged = { _, _, done -> done(false) },
            nativePrevious = {},
            nativeNext = {},
        )
        tracker.onPlayerInfo(
            EpisodeNeighborInfo(
                isPhoneSent = false,
                currentKey = "native",
                hasPrev = true,
                hasNext = true,
                previousTitle = "S1 E1",
                nextTitle = "S1 E3",
            ),
            10_000L,
            300_000L,
            true,
        )
        assertEquals("S1 E3", tracker.ui.value.nextTitle)
        assertFalse(tracker.hasStagedHandoff())
        assertFalse(tracker.needsTick())
        assertFalse(tracker.onUpstreamEnded())
    }
}
