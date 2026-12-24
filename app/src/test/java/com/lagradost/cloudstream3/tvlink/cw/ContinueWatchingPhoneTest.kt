package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingPhoneTest {
    private val target = TvLinkPhoneTarget("peer-tv", "Living Room TV", "token-tv", 2L)
    private val profile = ProfileSnapshot(2, "Phone Profile")
    private val profileChanged = ProfileSnapshot(3, "Other Profile")

    private fun mainId(): Int = seriesResponse().getId()

    private fun request(
        id: String = "cw-1",
        episode: Int = 2,
        parentId: Int = mainId(),
        episodeId: Int = mainId() + 100_001 + episode,
    ) = ContinueWatchingRequest(
        requestId = id,
        apiName = "PlaceholderProvider",
        url = "https://media.example/watch/show",
        name = "Placeholder Show",
        type = WireMediaType.TvSeries,
        parentId = parentId,
        episodeId = episodeId,
        episode = episode,
        season = 1,
        positionMs = 60_000L,
        durationMs = 300_000L,
    )

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun seriesResponse(): TvSeriesLoadResponse = TvSeriesLoadResponse(
        name = "Placeholder Show",
        url = "https://media.example/watch/show",
        apiName = "PlaceholderProvider",
        type = TvType.TvSeries,
        episodes = listOf(
            Episode(data = "episode-1-data", name = "Episode 1", season = 1, episode = 1),
            Episode(data = "episode-2-data", name = "Episode 2", season = 1, episode = 2),
        ),
        posterUrl = "https://media.example/poster.jpg",
    )

    @Test
    fun missing_extension_reports_exact_failure_without_loading_or_sending() {
        val results = ArrayList<ContinueWatchingResult>()
        val handoffs = ArrayList<SendToTvRequest>()
        var loadCalls = 0
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> handoffs += req },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { false },
            loadResponse = { _, _ -> loadCalls++; seriesResponse() },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
        )
        resolver.onRequest(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), target, request())
        assertEquals(listOf(ContinueWatchingResult("cw-1", ContinueWatchingResultCode.missing_extension)), results)
        assertEquals(0, loadCalls)
        assertTrue(handoffs.isEmpty())
    }

    @Test
    fun exact_episode_resolves_and_reuses_send_with_correlation_and_transient_header() {
        val results = ArrayList<ContinueWatchingResult>()
        val handoffs = ArrayList<SendToTvRequest>()
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> handoffs += req },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { true },
            loadResponse = { _, _ -> seriesResponse() },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
        )
        resolver.onRequest(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), target, request())
        assertTrue(results.isEmpty())
        val request = handoffs.single()
        assertEquals("cw-1", request.correlationId)
        assertNotNull(request.headerOverride)
        assertEquals(mainId(), request.headerOverride?.id)
        assertEquals("PlaceholderProvider", request.headerOverride?.apiName)
        assertEquals(mainId() + 100_001 + 2, request.episode.id)
        assertEquals(2, request.episode.episode)
        assertEquals("episode-2-data", request.episode.data)
        assertEquals(60_000L, request.episode.position)
    }

    @Test
    fun episode_not_found_never_falls_back_to_episode_one() {
        val results = ArrayList<ContinueWatchingResult>()
        val handoffs = ArrayList<SendToTvRequest>()
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> handoffs += req },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { true },
            loadResponse = { _, _ -> seriesResponse() },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
        )
        resolver.onRequest(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), target, request(episode = 9))
        assertEquals(
            listOf(ContinueWatchingResult("cw-1", ContinueWatchingResultCode.episode_not_found)),
            results,
        )
        assertTrue(handoffs.isEmpty())
    }

    @Test
    fun profile_changed_before_send_prevents_handoff_and_reports_failure() {
        var currentProfile = profile
        val gate = CompletableDeferred<LoadResponse?>()
        val results = ArrayList<ContinueWatchingResult>()
        val handoffs = ArrayList<SendToTvRequest>()
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> handoffs += req },
            currentTarget = { target },
            profileFor = { currentProfile },
            hasExtension = { true },
            loadResponse = { _, _ -> gate.await() },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
        )
        resolver.onRequest(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), target, request())
        currentProfile = profileChanged
        gate.complete(seriesResponse())
        assertTrue(handoffs.isEmpty())
        assertEquals(
            listOf(ContinueWatchingResult("cw-1", ContinueWatchingResultCode.resolve_failed)),
            results,
        )
    }

    @Test
    fun cancel_and_replacement_suppress_stale_phone_work() {
        val gate = CompletableDeferred<LoadResponse?>()
        val results = ArrayList<ContinueWatchingResult>()
        val handoffs = ArrayList<SendToTvRequest>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var calls = 0
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> handoffs += req },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { true },
            loadResponse = { _, _ ->
                calls += 1
                if (calls == 1) gate.await() else seriesResponse()
            },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
        )
        resolver.onRequest(scope, target, request(id = "cw-1"))
        resolver.onCancel(target, ContinueWatchingCancel("cw-1"))
        gate.complete(seriesResponse())
        assertTrue(handoffs.isEmpty())
        assertTrue(results.isEmpty())

        val gate2 = CompletableDeferred<LoadResponse?>()
        calls = 0
        val resolver2 = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> handoffs += req },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { true },
            loadResponse = { _, _ ->
                calls += 1
                if (calls == 1) gate2.await() else seriesResponse()
            },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
        )
        resolver2.onRequest(scope, target, request(id = "cw-old"))
        resolver2.onRequest(scope, target, request(id = "cw-new"))
        gate2.complete(seriesResponse())
        assertEquals(listOf("cw-new"), handoffs.map { it.correlationId })
        assertFalse(handoffs.any { it.correlationId == "cw-old" })
    }
    @Test
    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    fun raw_null_episode_numbers_match_upstream_numbering_rules() {
        val response = TvSeriesLoadResponse(
            name = "Placeholder Show",
            url = "https://media.example/watch/show",
            apiName = "PlaceholderProvider",
            type = TvType.TvSeries,
            episodes = listOf(
                Episode(data = "episode-1-data", name = "Episode 1", season = 1),
                Episode(data = "episode-2-data", name = "Episode 2", season = 1),
            ),
            posterUrl = "https://media.example/poster.jpg",
        )
        val mainId = response.getId()
        val req = ContinueWatchingRequest(
            requestId = "cw-null",
            apiName = "PlaceholderProvider",
            url = "https://media.example/watch/show",
            name = "Placeholder Show",
            type = WireMediaType.TvSeries,
            parentId = mainId,
            episodeId = mainId + 100_000 + 2 + 1,
            episode = 2,
            season = 1,
            positionMs = 60_000L,
            durationMs = 300_000L,
        )
        val selected = selectExactContinueWatchingEpisode(response, req)
        assertNotNull(selected)
        assertEquals("episode-2-data", selected!!.data)
        assertEquals(2, selected.episode)
        assertEquals(req.episodeId, selected.id)
    }

}
