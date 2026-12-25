package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerEpisodeNavTest {
    private class Harness {
        var now = 0L
        var autoplay = true
        var sendOk = true
        var deferSendResult = false
        var seq = 0
        val sendResults = ArrayList<(Boolean) -> Unit>()
        val requests = ArrayList<ContinueWatchingRequest>()
        val cancels = ArrayList<ContinueWatchingCancel>()
        val launched = ArrayList<Handoff>()
        var nativePrev = 0
        var nativeNext = 0
        var launchResult = true
        val tracker = PlayerEpisodeTracker(
            nowMs = { now },
            autoplayEnabled = { autoplay },
            newRequestId = { "req-${++seq}" },
            sendRequest = { request, onResult ->
                requests += request
                if (deferSendResult) sendResults += onResult else onResult(sendOk)
            },
            sendCancel = { cancels += it },
            launchStaged = { handoff, _, done -> launched += handoff; done(launchResult) },
            nativePrevious = { nativePrev += 1 },
            nativeNext = { nativeNext += 1 },
        )
        val ui: EpisodeNavUi get() = tracker.ui.value
    }

    private fun header() = WireHeader(
        apiName = "PlaceholderProvider",
        url = "https://media.example/watch?opaque=1",
        type = WireMediaType.TvSeries,
        name = "Placeholder Show",
        poster = null,
        id = -202,
    )

    private fun wireEpisode(
        id: Int,
        index: Int,
        season: Int? = 2,
        episode: Int = 2,
        name: String? = null,
    ) = WireEpisode(
        headerName = "Placeholder Show",
        name = name,
        poster = null,
        episode = episode,
        seasonIndex = season,
        season = season,
        data = "opaque-data-$id",
        apiName = "PlaceholderProvider",
        id = id,
        index = index,
        position = 0L,
        duration = 300_000L,
        isFiller = null,
        tvType = WireMediaType.TvSeries,
        parentId = -202,
        videoWatchState = WireWatchState.None,
    )

    private fun handoff(
        current: WireEpisode = wireEpisode(-10, index = 10, season = 2, episode = 2),
        siblings: List<WireEpisode> = listOf(
            wireEpisode(-9, index = 9, season = 2, episode = 1),
            wireEpisode(-11, index = 11, season = 2, episode = 3),
        ),
        correlationId: String? = null,
        startPositionMs: Long = 0L,
    ): Handoff {
        val h = header()
        val ep = current.copy(headerName = epName(current))
        return Handoff(
            id = "handoff-${correlationId ?: "main"}",
            leaseGen = 0L,
            profile = ProfileBindingRef(0, 0, "b".repeat(32)),
            header = h,
            episode = ep,
            siblings = siblings,
            links = emptyList(),
            subs = emptyList(),
            preferredLink = null,
            startPositionMs = startPositionMs,
            correlationId = correlationId,
        )
    }

    private fun stagedHandoff(
        correlationId: String,
        startPositionMs: Long = 0L,
    ): Handoff = handoff(
        current = wireEpisode(-11, index = 11, season = 2, episode = 3),
        siblings = listOf(
            wireEpisode(-10, index = 10, season = 2, episode = 2),
            wireEpisode(-12, index = 12, season = 2, episode = 4),
        ),
        correlationId = correlationId,
        startPositionMs = startPositionMs,
    )

    private fun epName(ep: WireEpisode): String = ep.headerName.ifBlank { "Placeholder Show" }

    private fun handoffRef(current: WireEpisode): String =
        episodeNavKey(current.id, current.seasonIndex, current.season, current.episode)

    private fun Harness.launchMain(h: Handoff = handoff()) {
        tracker.onHandoffLaunched("peer-1", h)
        val current = h.episode
        tracker.onPlayerInfo(
            EpisodeNeighborInfo(
                isPhoneSent = true,
                currentKey = handoffRef(current),
                hasPrev = true,
                hasNext = true,
                sourceAttached = true,
            ),
            positionMs = 0L,
            durationMs = 300_000L,
            playing = true,
        )
    }

    @Test
    fun metadata_labels_use_episode_numbers_and_never_Snull() {
        val h = Harness()
        h.tracker.onHandoffLaunched(
            "peer-1",
            handoff(
                current = wireEpisode(-10, index = 10, season = null, episode = 2),
                siblings = listOf(
                    wireEpisode(-9, index = 9, season = null, episode = 1),
                    wireEpisode(-11, index = 11, season = null, episode = 3),
                ),
            ),
        )
        assertEquals("E3", h.ui.nextTitle)
        assertTrue(h.ui.hasPrev)
        assertTrue(h.ui.hasNext)
        assertFalse(h.ui.nextTitle.orEmpty().contains("null", ignoreCase = true))
        assertEquals("E3", episodeNavTitle(null, 3))
        assertEquals("S1:E3", episodeNavTitle(1, 3))
        assertEquals("E3", episodeNavTitle(null, 3, "ignored when episode exists"))
    }

    @Test
    fun prefetch_starts_at_ninety_seconds_once_and_keeps_going_on_seek_back() {
        val h = Harness()
        h.launchMain()
        assertEquals(0, h.requests.size)
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 209_000L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals(0, h.requests.size)
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals(1, h.requests.size)
        assertEquals(1, h.requests.single().direction)
        assertEquals(-202, h.requests.single().parentId)
        assertEquals(-10, h.requests.single().episodeId)
        val request = h.requests.single()
        val staged = stagedHandoff(correlationId = request.requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        // More samples before end must not send another request, and seeking back keeps it.
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 100_000L,
            durationMs = 300_000L,
            playing = true,
        )
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 250_000L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals(1, h.requests.size)
        assertTrue(h.launched.isEmpty())
    }

    @Test
    fun real_end_signal_starts_ten_second_countdown_and_ignores_position_only() {
        val h = Harness()
        h.launchMain()
        // Paused/position near duration is not ended: no countdown or prefetch unless 90s rule triggers.
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 299_500L,
            durationMs = 300_000L,
            playing = false,
            endedSignal = false,
        )
        // 90s prefetch may have happened from earlier position; use fresh track with no prefetch staged.
        val request = h.requests.singleOrNull()
        if (request != null) {
            h.tracker.onContinueWatchingResult(
                "peer-1",
                ContinueWatchingResult(request.requestId, ContinueWatchingResultCode.resolve_failed),
            )
        }
        assertNull(h.ui.countdownSeconds)
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        assertEquals(2, h.requests.size) // end retry after the failed 90s ask
        h.tracker.onContinueWatchingResult(
            "peer-1",
            ContinueWatchingResult(h.requests.last().requestId, ContinueWatchingResultCode.resolve_failed),
        )
        assertNull(h.ui.countdownSeconds)
        assertEquals(EPISODE_UNREACHABLE_TEXT, h.ui.episodeNotice)
    }

    @Test
    fun duration_too_short_too_long_or_unknown_still_ends_with_countdown_and_ask() {
        val cases = listOf(
            Triple(20_000L, 100_000L, "too short"),
            Triple(3_600_000L, 600_000L, "too long"),
            Triple(0L, 10_000L, "unknown zero"),
            Triple(-1L, 10_000L, "unknown negative"),
        )
        for ((duration, position, label) in cases) {
            val h = Harness()
            h.launchMain()
            h.tracker.onPlayerInfo(
                EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
                positionMs = position,
                durationMs = duration,
                playing = true,
            )
            assertEquals("$label must not infer end from position", 0, h.requests.size)
            assertNull("$label no countdown before ended signal", h.ui.countdownSeconds)
            assertTrue("$label ended signal accepted", h.tracker.onUpstreamEnded())
            assertEquals("$label countdown 10", 10, h.ui.countdownSeconds)
            assertEquals("$label end request", 1, h.requests.size)
            val req = h.requests.single()
            newRequestSuccess(h, req, label, position, duration)
        }
    }

    private fun newRequestSuccess(
        h: Harness,
        req: ContinueWatchingRequest,
        label: String,
        position: Long,
        duration: Long,
    ) {
        val staged = stagedHandoff(correlationId = req.requestId)
        assertTrue("$label staged", h.tracker.onHandoffReceipt("peer-1", staged))
        h.now += 10_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = position,
            durationMs = duration,
            playing = false,
        )
        assertEquals("$label launches at end", 1, h.launched.size)
    }

    @Test
    fun seek_back_during_countdown_cancels_countdown_but_keeps_staged_episode() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val req = h.requests.single()
        val staged = stagedHandoff(correlationId = req.requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        h.now = 1_000L
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        h.now = 3_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 100_000L,
            durationMs = 300_000L,
            playing = true,
        )
        assertNull("seeking back cancels countdown", h.ui.countdownSeconds)
        assertTrue("staged kept after seek back", h.launched.isEmpty())
        h.now = 5_000L
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        h.now += 10_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 300_000L,
            durationMs = 300_000L,
            playing = false,
        )
        assertEquals(1, h.launched.size)
        assertEquals(staged, h.launched.single())
        assertEquals("no new request needed", 1, h.requests.size)
    }

    @Test
    fun stale_prefetch_reasks_at_end_but_falls_back_to_old_on_failure() {
        val h = Harness()
        h.launchMain()
        h.now = 1_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val oldRequest = h.requests.single()
        val oldStaged = stagedHandoff(correlationId = oldRequest.requestId, startPositionMs = 0L)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", oldStaged))
        h.now = 1_000L + EPISODE_STAGED_STALE_MS + 1_000L
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(2, h.requests.size)
        val retry = h.requests.last()
        assertEquals(1, retry.direction)
        h.tracker.onContinueWatchingResult(
            "peer-1",
            ContinueWatchingResult(retry.requestId, ContinueWatchingResultCode.resolve_failed),
        )
        assertEquals("old fallback kept; no unreachable notice", null, h.ui.episodeNotice)
        assertEquals(10, h.ui.countdownSeconds)
        h.now += 10_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 300_000L,
            durationMs = 300_000L,
            playing = false,
        )
        assertEquals(listOf(oldStaged), h.launched)
    }

    @Test
    fun failed_ninety_second_ask_retries_once_at_end_then_shows_unreachable() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val first = h.requests.single()
        h.tracker.onContinueWatchingResult(
            "peer-1",
            ContinueWatchingResult(first.requestId, ContinueWatchingResultCode.resolve_failed),
        )
        assertNull("no notice yet at 90s failure", h.ui.episodeNotice)
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        assertEquals(2, h.requests.size)
        val retry = h.requests.last()
        h.tracker.onContinueWatchingResult(
            "peer-1",
            ContinueWatchingResult(retry.requestId, ContinueWatchingResultCode.resolve_failed),
        )
        assertEquals(EPISODE_UNREACHABLE_TEXT, h.ui.episodeNotice)
        assertNull(h.ui.countdownSeconds)
        h.now += 20_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 300_000L,
            durationMs = 300_000L,
            playing = false,
        )
        assertTrue(h.launched.isEmpty())
    }

    @Test
    fun unanswered_end_retry_shows_unreachable_at_countdown_deadline() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val first = h.requests.single()
        h.tracker.onContinueWatchingResult(
            "peer-1",
            ContinueWatchingResult(first.requestId, ContinueWatchingResultCode.resolve_failed),
        )
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(2, h.requests.size)
        h.now += 10_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals(EPISODE_UNREACHABLE_TEXT, h.ui.episodeNotice)
        assertNull(h.ui.countdownSeconds)
        assertTrue(h.launched.isEmpty())
    }

    @Test
    fun cancel_stays_ended_and_late_handoff_is_ignored() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val req = h.requests.single()
        assertTrue(h.tracker.onUpstreamEnded())
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        assertNull(h.ui.countdownSeconds)
        assertEquals(2, h.cancels.size)
        assertEquals(req.requestId, h.cancels.first().requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = req.requestId)))
        h.now += 20_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 300_000L,
            durationMs = 300_000L,
            playing = false,
        )
        assertTrue(h.launched.isEmpty())
    }

    @Test
    fun manual_next_before_prefetch_asks_once_shows_finding_and_launches_when_ready() {
        val h = Harness()
        h.launchMain()
        h.tracker.onCommand(PlayerEpisodeAction.next)
        h.tracker.onCommand(PlayerEpisodeAction.next) // double press = one request
        assertEquals(1, h.requests.size)
        assertEquals("Finding S2:E3...", h.ui.findingTitle)
        assertTrue("current episode keeps playing", h.launched.isEmpty())
        val staged = stagedHandoff(correlationId = h.requests.single().requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        assertEquals(listOf(staged), h.launched)
        assertNull(h.ui.findingTitle)
    }

    @Test
    fun link_drop_does_not_discard_staged_episode_but_profile_change_does() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val req = h.requests.single()
        val staged = stagedHandoff(correlationId = req.requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        // Session/link loss is not an invalidation signal: staged stays for countdown.
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        h.tracker.onProfileChanged()
        assertNull(h.ui.countdownSeconds)
        h.now += 10_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 300_000L,
            durationMs = 300_000L,
            playing = false,
        )
        assertTrue("profile change invalidates staged", h.launched.isEmpty())
    }

    @Test
    fun autoplay_off_disables_countdown_and_auto_prefetch_but_manual_next_still_works() {
        val h = Harness()
        h.autoplay = false
        h.launchMain()
        h.now = 1_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals(0, h.requests.size)
        assertTrue(h.tracker.onUpstreamEnded())
        assertNull(h.ui.countdownSeconds)
        assertEquals(0, h.requests.size)
        h.tracker.onCommand(PlayerEpisodeAction.next)
        assertEquals(1, h.requests.size)
    }

    @Test
    fun native_playback_only_exposes_neighbors_and_calls_upstream() {
        val h = Harness()
        val info = EpisodeNeighborInfo(
            isPhoneSent = false,
            currentKey = "native-2",
            hasPrev = true,
            hasNext = true,
            previousTitle = "S1:E1",
            nextTitle = "S1:E3",
        )
        h.tracker.onPlayerInfo(info, 10_000L, 300_000L, playing = true)
        assertTrue(h.ui.hasPrev)
        assertTrue(h.ui.hasNext)
        assertEquals("S1:E3", h.ui.nextTitle)
        assertFalse(h.tracker.onUpstreamEnded())
        assertNull(h.ui.countdownSeconds)
        assertEquals(0, h.requests.size)
        h.tracker.onCommand(PlayerEpisodeAction.previous)
        h.tracker.onCommand(PlayerEpisodeAction.next)
        assertEquals(1, h.nativePrev)
        assertEquals(1, h.nativeNext)
        h.tracker.onCommand(PlayerEpisodeAction.playNow)
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        assertTrue(h.launched.isEmpty())
        assertTrue(h.requests.isEmpty())
    }

    @Test
    fun last_episode_does_nothing_at_end() {
        val h = Harness()
        val current = wireEpisode(-1, index = 5, season = 1, episode = 5)
        val main = handoff(current = current, siblings = listOf(wireEpisode(-2, index = 4, season = 1, episode = 4)))
        h.tracker.onHandoffLaunched("peer-1", main)
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(current), hasPrev = true, hasNext = false),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(0, h.requests.size)
        assertNull(h.ui.countdownSeconds)
        assertNull(h.ui.episodeNotice)
        assertTrue(h.launched.isEmpty())
    }
    @Test
    fun wrong_neighbor_handoff_is_rejected_as_failure() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val req = h.requests.single()
        // An old phone ignores direction and returns the current episode for the next prefetch.
        assertTrue(h.tracker.onHandoffReceipt("peer-1", handoff(correlationId = req.requestId)))
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(2, h.requests.size)
        val retry = h.requests.last()
        assertEquals(1, retry.direction)
        h.tracker.onContinueWatchingResult(
            "peer-1",
            ContinueWatchingResult(retry.requestId, ContinueWatchingResultCode.resolve_failed),
        )
        assertNull(h.ui.countdownSeconds)
        assertEquals(EPISODE_UNREACHABLE_TEXT, h.ui.episodeNotice)
    }

    @Test
    fun launch_failure_keeps_staged_and_shows_notice_for_retry() {
        val h = Harness()
        h.launchResult = false
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val staged = stagedHandoff(correlationId = h.requests.single().requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        assertTrue(h.tracker.onUpstreamEnded())
        h.now += 10_000L
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals(1, h.launched.size)
        assertEquals(staged, h.launched.single())
        assertNull(h.ui.countdownSeconds)
        assertEquals(EPISODE_UNREACHABLE_TEXT, h.ui.episodeNotice)
        assertTrue("staged kept for manual retry", h.tracker.hasStagedHandoff())
        h.launchResult = true
        h.tracker.onCommand(PlayerEpisodeAction.playNow)
        assertEquals(2, h.launched.size)
    }

    @Test
    fun old_native_source_is_ignored_while_phone_handoff_is_pending() {
        val h = Harness()
        val main = handoff()
        h.tracker.onHandoffLaunched("peer-1", main)
        val nativeOld = EpisodeNeighborInfo(
            isPhoneSent = false,
            currentKey = "native-old",
            hasPrev = false,
            hasNext = true,
            nextTitle = "Old title next",
            sourceAttached = false,
        )
        h.tracker.onPlayerInfo(nativeOld, 10_000L, 300_000L, true)
        assertEquals("S2:E3", h.ui.nextTitle)
        assertTrue(h.ui.hasNext)
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(
                isPhoneSent = true,
                currentKey = handoffRef(main.episode),
                sourceAttached = true,
            ),
            0L,
            300_000L,
            true,
        )
        assertEquals("S2:E3", h.ui.nextTitle)
        // A newly attached real native source still replaces phone state.
        h.tracker.onPlayerInfo(nativeOld.copy(sourceAttached = true), 10_000L, 300_000L, true)
        assertEquals("Old title next", h.ui.nextTitle)
        assertFalse(h.ui.hasPrev)
    }

    @Test
    fun pending_prefetch_at_end_is_replaced_by_one_end_retry() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        val prefetch = h.requests.single()
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(2, h.requests.size)
        assertEquals(1, h.cancels.size)
        assertEquals(prefetch.requestId, h.cancels.single().requestId)
        assertEquals(10, h.ui.countdownSeconds)
    }

    @Test
    fun unknown_duration_seek_back_cancels_countdown_and_keeps_staged() {
        val h = Harness()
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 10_000L,
            durationMs = -1L,
            playing = true,
        )
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        val req = h.requests.single()
        val staged = stagedHandoff(correlationId = req.requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 1_000L,
            durationMs = -1L,
            playing = true,
        )
        assertNull(h.ui.countdownSeconds)
        assertTrue(h.launched.isEmpty())
        assertTrue(h.tracker.hasStagedHandoff())
    }

    @Test
    fun manual_tv_next_on_phone_sent_is_finding_not_countdown() {
        val h = Harness()
        h.launchMain()
        assertTrue(h.tracker.onUpstreamNext(ended = false))
        assertEquals(1, h.requests.size)
        assertEquals("Finding S2:E3...", h.ui.findingTitle)
        assertNull(h.ui.countdownSeconds)
        assertTrue(h.launched.isEmpty())
        assertTrue(h.tracker.onUpstreamPrev())
        // Still one request while the next request is pending (double press/one active request).
        assertEquals(1, h.requests.size)
    }

    @Test
    fun expecting_next_covers_prefetch_countdown_finding_and_cancel_clears_it() {
        val h = Harness()
        h.launchMain()
        val info = EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode))
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        assertTrue("prefetch pending", h.ui.expectingNext)
        val req = h.requests.single()
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = req.requestId)))
        assertTrue("prefetched staged until end", h.ui.expectingNext)
        assertTrue(h.tracker.onUpstreamEnded())
        assertTrue("countdown", h.ui.expectingNext)
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        assertFalse("cancel clears expecting", h.ui.expectingNext)

        val m = Harness()
        m.launchMain()
        m.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 10_000L,
            durationMs = 300_000L,
            playing = true,
        )
        m.tracker.onCommand(PlayerEpisodeAction.next)
        assertTrue("finding", m.ui.expectingNext)
    }

    @Test
    fun player_close_during_launch_keeps_new_handoff_but_user_close_clears() {
        val h = Harness()
        h.launchMain()
        val info = EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode))
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        val req = h.requests.single()
        val staged = stagedHandoff(correlationId = req.requestId)
        assertTrue(h.tracker.onHandoffReceipt("peer-1", staged))
        h.tracker.onCommand(PlayerEpisodeAction.playNow)
        assertEquals(1, h.launched.size)
        // Old player's view is destroyed after the new handoff metadata was set.
        h.tracker.onPlayerClosed()
        assertTrue("launched handoff survives swap close", h.ui.hasNext)
        assertEquals("S2:E4", h.ui.nextTitle)
        // Stale sampling from the old player also must not overwrite the launched handoff.
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 0L,
            durationMs = 300_000L,
            playing = true,
        )
        assertTrue(h.ui.hasNext)
        assertEquals("S2:E4", h.ui.nextTitle)
        // New player attaches.
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(
                isPhoneSent = true,
                currentKey = handoffRef(staged.episode),
                sourceAttached = true,
            ),
            positionMs = 0L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals("S2:E4", h.ui.nextTitle)
        // A later user close (no launch pending) clears everything.
        h.tracker.onPlayerClosed()
        assertFalse(h.ui.hasNext)
        assertFalse(h.ui.hasPrev)
        assertNull(h.ui.nextTitle)
    }

    @Test
    fun shared_episode_order_handles_descending_specials_nulls_and_duplicates() {
        val order = com.lagradost.cloudstream3.tvlink.TvLinkEpisodeOrder
        fun ep(id: Int, season: Int?, episode: Int, index: Int) =
            com.lagradost.cloudstream3.ui.result.ResultEpisode(
                headerName = "Placeholder Show",
                name = "Episode $episode",
                poster = null,
                episode = episode,
                seasonIndex = season,
                season = season,
                data = "data-$id",
                apiName = "PlaceholderProvider",
                id = id,
                index = index,
                position = 0L,
                duration = 0L,
                score = null,
                description = null,
                isFiller = null,
                tvType = com.lagradost.cloudstream3.TvType.TvSeries,
                parentId = -1,
                videoWatchState = com.lagradost.cloudstream3.ui.result.VideoWatchState.None,
            )
        val s1e1 = ep(1, 1, 1, index = 4)
        val s1e2 = ep(2, 1, 2, index = 3)
        val special1 = ep(3, 0, 1, index = 0)
        val special2 = ep(4, 0, 2, index = 1)
        val dupLate = ep(5, 1, 1, index = 9)
        val dupEarly = ep(6, 1, 1, index = 2)
        val nullE1 = ep(7, null, 1, index = 8)
        val nullE2 = ep(8, null, 2, index = 7)
        val itemIndexer = com.lagradost.cloudstream3.ui.result.ResultViewModel2.EpisodeIndexer(
            com.lagradost.cloudstream3.DubStatus.None, 1,
        )
        val regularMap = mapOf(itemIndexer to listOf(special2, s1e2, special1, s1e1))
        assertTrue("S1E1 has no special previous", tvLinkEpisodeSiblings(regularMap, itemIndexer, s1e1).map { it.id } == listOf(2))
        assertEquals("S1E2 neighbors are S1E1 and first special", listOf(1, 3), tvLinkEpisodeSiblings(regularMap, itemIndexer, s1e2).map { it.id })
        assertEquals("last special's previous is the first special", listOf(3), tvLinkEpisodeSiblings(regularMap, itemIndexer, special2).map { it.id })

        val duplicateMap = mapOf(itemIndexer to listOf(s1e2, dupLate, dupEarly))
        // Duplicate S1E1 tie-breaks by provider index; click dupEarly -> immediate next is dupLate.
        assertEquals(listOf(5), tvLinkEpisodeSiblings(duplicateMap, itemIndexer, dupEarly).map { it.id })
        val nullMap = mapOf(itemIndexer to listOf(nullE2, nullE1))
        assertEquals(listOf(8), tvLinkEpisodeSiblings(nullMap, itemIndexer, nullE1).map { it.id })
        assertTrue(order.compare(special1, s1e1) > 0)
        assertTrue(order.compare(nullE1, nullE2) < 0)
        assertTrue(order.compare(dupEarly, dupLate) < 0)
    }

    @Test
    fun async_send_result_applies_on_failure_but_stale_cancel_result_is_dropped() {
        val h = Harness()
        h.deferSendResult = true
        h.launchMain()
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 10_000L,
            durationMs = 300_000L,
            playing = true,
        )
        h.tracker.onCommand(PlayerEpisodeAction.next)
        val req = h.requests.single()
        assertTrue(h.tracker.isRequestPending(req.requestId))
        assertEquals("Finding S2:E3...", h.ui.findingTitle)
        h.tracker.onCommand(PlayerEpisodeAction.next) // double press while pending: one request
        assertEquals(1, h.requests.size)
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        assertFalse(h.tracker.isRequestPending(req.requestId))
        assertNull(h.ui.episodeNotice)
        h.sendResults.single()(false) // stale result dropped
        assertNull("stale failure must not show notice", h.ui.episodeNotice)

        val async = Harness()
        async.deferSendResult = true
        async.launchMain()
        async.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode)),
            positionMs = 10_000L,
            durationMs = 300_000L,
            playing = true,
        )
        async.tracker.onCommand(PlayerEpisodeAction.next)
        assertNotNull(async.ui.findingTitle)
        async.sendResults.single()(false)
        assertNull(async.ui.findingTitle)
        assertEquals(EPISODE_UNREACHABLE_TEXT, async.ui.episodeNotice)
    }

    @Test
    fun new_same_episode_launch_resets_cancel_and_old_player_close_keeps_it() {
        val h = Harness()
        val main = handoff()
        h.launchMain(main)
        val info = EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(main.episode))
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        val req = h.requests.single()
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = req.requestId)))
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        assertNull(h.ui.countdownSeconds)

        // Same handoff.id duplicate notification must not clear the canceled state.
        h.tracker.onHandoffLaunched("peer-1", main)
        assertNull("duplicate notification keeps state", h.ui.countdownSeconds)
        assertTrue(h.tracker.onUpstreamEnded())
        assertNull(h.ui.countdownSeconds)
        assertEquals(1, h.requests.size)

        // A new launch of the exact same episode starts clean; old player close must not wipe it.
        val relaunch = main.copy(id = "handoff-relaunch")
        h.tracker.onHandoffLaunched("peer-1", relaunch)
        h.tracker.onPlayerClosed() // old player closes after the new launch
        assertEquals("S2:E3", h.ui.nextTitle)
        assertTrue(h.ui.hasNext)
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(
                isPhoneSent = true,
                currentKey = handoffRef(main.episode),
                sourceAttached = true,
            ),
            positionMs = 0L,
            durationMs = 300_000L,
            playing = true,
        )
        h.tracker.onPlayerInfo(
            EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(main.episode)),
            positionMs = 210_001L,
            durationMs = 300_000L,
            playing = true,
        )
        assertEquals("relaunched player prefetches again", 2, h.requests.size)
        val secondReq = h.requests.last()
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = secondReq.requestId)))
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals("relaunched player counts down again", 10, h.ui.countdownSeconds)
    }

    @Test
    fun cancel_then_seek_or_replay_back_over_30s_rearms_prefetch_and_countdown() {
        val h = Harness()
        h.launchMain()
        val info = EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode))
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        assertNull(h.ui.countdownSeconds)
        assertTrue("cancel stays at end: nothing starts", h.launched.isEmpty())
        val requestsAfterCancel = h.requests.size
        // Staying at/near the end does not re-arm.
        h.tracker.onPlayerInfo(info, positionMs = 209_000L, durationMs = 300_000L, playing = true)
        h.tracker.onPlayerInfo(info, positionMs = 300_000L, durationMs = 300_000L, playing = false, endedSignal = true)
        assertNull(h.ui.countdownSeconds)
        assertEquals(requestsAfterCancel, h.requests.size)
        // Seeking back by <=30s does not re-arm.
        h.tracker.onPlayerInfo(info, positionMs = 185_000L, durationMs = 300_000L, playing = true)
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        assertNull(h.ui.countdownSeconds)
        assertEquals(requestsAfterCancel, h.requests.size)
        // More than 30s back re-arms: prefetch retries and next end counts down.
        h.tracker.onPlayerInfo(info, positionMs = 170_000L, durationMs = 300_000L, playing = true)
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        assertEquals("re-armed prefetch", requestsAfterCancel + 1, h.requests.size)
        val req = h.requests.last()
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = req.requestId)))
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
    }

    @Test
    fun failure_text_then_replay_back_rearms_prefetch_and_countdown_despite_prefetch_failed() {
        val h = Harness()
        h.sendOk = false // prefetch at 90s fails first
        h.launchMain()
        val info = EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode))
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        assertEquals(1, h.requests.size)
        assertTrue(h.tracker.onUpstreamEnded())
        // End retry also fails -> failure text.
        assertEquals(2, h.requests.size)
        assertNull(h.ui.countdownSeconds)
        assertEquals(EPISODE_UNREACHABLE_TEXT, h.ui.episodeNotice)
        // Replaying back >30s clears the failure and prefetchFailed.
        h.tracker.onPlayerInfo(info, positionMs = 120_001L, durationMs = 300_000L, playing = true)
        assertNull(h.ui.episodeNotice)
        h.sendOk = true
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        assertEquals("prefetchFailed must not block retry", 3, h.requests.size)
        val req = h.requests.last()
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = req.requestId)))
        assertTrue(h.tracker.onUpstreamEnded())
        assertEquals(10, h.ui.countdownSeconds)
    }

    @Test
    fun cancel_and_stay_at_end_never_starts_anything() {
        val h = Harness()
        h.launchMain()
        val info = EpisodeNeighborInfo(isPhoneSent = true, currentKey = handoffRef(handoff().episode))
        h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = true)
        val req = h.requests.single()
        assertTrue(h.tracker.onHandoffReceipt("peer-1", stagedHandoff(correlationId = req.requestId)))
        assertTrue(h.tracker.onUpstreamEnded())
        h.tracker.onCommand(PlayerEpisodeAction.cancel)
        for (i in 0 until 5) {
            h.now += 10_000L
            h.tracker.onPlayerInfo(info, positionMs = 210_001L, durationMs = 300_000L, playing = false)
            h.tracker.onUpstreamEnded()
        }
        assertNull(h.ui.countdownSeconds)
        assertTrue(h.launched.isEmpty())
        assertEquals(1, h.requests.size)
    }

}
