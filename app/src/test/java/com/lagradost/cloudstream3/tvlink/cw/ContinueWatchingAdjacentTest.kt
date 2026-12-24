package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.ui.result.getId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingAdjacentTest {
    private val target = TvLinkPhoneTarget("peer-tv", "Living Room TV", "token-tv", 2L)
    private val profile = ProfileSnapshot(2, "Phone Profile")

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun response(): TvSeriesLoadResponse = TvSeriesLoadResponse(
        name = "Placeholder Show",
        url = "https://media.example/watch/show",
        apiName = "PlaceholderProvider",
        type = TvType.TvSeries,
        episodes = listOf(
            Episode(data = "s1e1", name = "Episode 1", season = 1, episode = 1),
            Episode(data = "s1e2", name = "Episode 2", season = 1, episode = 2),
            Episode(data = "s2e1", name = "Episode 1", season = 2, episode = 1),
            Episode(data = "s2e2", name = "Episode 2", season = 2, episode = 2),
        ),
        posterUrl = "https://media.example/poster.jpg",
    )

    private fun request(
        response: TvSeriesLoadResponse,
        season: Int,
        episode: Int,
        direction: Int,
        id: String = "cw-dir",
    ): ContinueWatchingRequest {
        val mainId = response.getId()
        return ContinueWatchingRequest(
            requestId = id,
            apiName = response.apiName,
            url = response.url,
            name = response.name,
            type = WireMediaType.TvSeries,
            parentId = mainId,
            episodeId = mainId + season * 100_000 + episode + 1,
            episode = episode,
            season = season,
            direction = direction,
        )
    }

    @Test
    fun adjacent_episode_crosses_seasons_and_respects_prev_and_last() {
        val r = response()
        val next = selectAdjacentContinueWatchingEpisode(r, request(r, 1, 2, 1), 1)
        assertNotNull(next)
        assertEquals(2, next!!.episode.season)
        assertEquals(1, next.episode.episode)
        assertEquals("s2e1", next.episode.data)
        assertTrue(next.siblings.any { it.data == "s1e2" })
        assertTrue(next.siblings.any { it.data == "s2e2" })

        val prev = selectAdjacentContinueWatchingEpisode(r, request(r, 2, 1, -1), -1)
        assertNotNull(prev)
        assertEquals(1, prev!!.episode.season)
        assertEquals(2, prev.episode.episode)

        assertNull(selectAdjacentContinueWatchingEpisode(r, request(r, 2, 2, 1), 1))
        assertNull(selectAdjacentContinueWatchingEpisode(r, request(r, 1, 1, -1), -1))
    }

    @Test
    fun adjacent_request_uses_direct_prefetch_handoff_without_normal_send() {
        val r = response()
        val sentHandoffs = ArrayList<SendToTvRequest>()
        val prefetched = ArrayList<Pair<ContinueWatchingRequest, SendToTvRequest>>()
        val results = ArrayList<ContinueWatchingResult>()
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, req -> sentHandoffs += req },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { true },
            loadResponse = { _, _ -> r },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
            prefetchHandoff = { _, req, send -> prefetched += req to send; true },
        )
        resolver.onRequest(
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            target,
            request(r, 1, 2, 1, "cw-next"),
        )
        assertTrue(sentHandoffs.isEmpty())
        assertTrue(results.isEmpty())
        assertEquals(1, prefetched.size)
        assertEquals(1, prefetched.single().first.direction)
        assertEquals("s2e1", prefetched.single().second.episode.data)
        assertEquals("cw-next", prefetched.single().second.correlationId)
        assertTrue(prefetched.single().second.siblings.isNotEmpty())
    }

    @Test
    fun failed_direct_prefetch_reports_resolve_failed() {
        val r = response()
        val results = ArrayList<ContinueWatchingResult>()
        val resolver = ContinueWatchingPhoneResolver(
            sendResult = { _, result -> results += result; true },
            sendHandoff = { _, _ -> },
            currentTarget = { target },
            profileFor = { profile },
            hasExtension = { true },
            loadResponse = { _, _ -> r },
            resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
            prefetchHandoff = { _, _, _ -> false },
        )
        resolver.onRequest(
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            target,
            request(r, 1, 2, 1, "cw-fail"),
        )
        assertEquals(
            listOf(ContinueWatchingResult("cw-fail", ContinueWatchingResultCode.resolve_failed)),
            results,
        )
        assertFalse(results.single().code.name == "missing_extension")
    }
}
