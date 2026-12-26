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

@Suppress("DEPRECATION_ERROR", "DEPRECATION")
class ContinueWatchingAdjacentTest {
    private val target = TvLinkPhoneTarget("peer-tv", "Living Room TV", "token-tv", 2L)
    private val profile = ProfileSnapshot(2, "Phone Profile")

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun responseWith(episodes: List<Episode>): TvSeriesLoadResponse = TvSeriesLoadResponse(
        name = "Placeholder Show",
        url = "https://media.example/watch/show",
        apiName = "PlaceholderProvider",
        type = TvType.TvSeries,
        episodes = episodes,
        posterUrl = "https://media.example/poster.jpg",
    )

    private fun response(): TvSeriesLoadResponse = responseWith(
        listOf(
            Episode(data = "s1e1", name = "Episode 1", season = 1, episode = 1),
            Episode(data = "s1e2", name = "Episode 2", season = 1, episode = 2),
            Episode(data = "s2e1", name = "Episode 1", season = 2, episode = 1),
            Episode(data = "s2e2", name = "Episode 2", season = 2, episode = 2),
        ),
    )

    private fun requestFor(
        response: TvSeriesLoadResponse,
        season: Int?,
        episode: Int,
        direction: Int,
        neighborEpisodeId: Int? = null,
        id: String = "cw-dir",
    ): ContinueWatchingRequest {
        val mainId = response.getId()
        val episodeId = mainId + (season?.times(100_000) ?: 0) + episode + 1
        return ContinueWatchingRequest(
            requestId = id,
            apiName = response.apiName,
            url = response.url,
            name = response.name,
            type = WireMediaType.TvSeries,
            parentId = mainId,
            episodeId = episodeId,
            episode = episode,
            season = season,
            direction = direction,
            neighborEpisodeId = neighborEpisodeId,
        )
    }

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
    fun an_exact_request_sends_the_same_siblings_so_the_tv_has_next_and_the_resume_save_sees_it() {
        val r = response()
        for ((season, episode, expected) in listOf(
            Triple(1, 1, listOf("s1e2")),
            Triple(1, 2, listOf("s1e1", "s2e1")),
            Triple(2, 2, listOf("s2e1")),
        )) {
            val exact = request(r, season, episode, 1, "cw-exact").copy(direction = null)
            val sent = ArrayList<SendToTvRequest>()
            val resolver = ContinueWatchingPhoneResolver(
                sendResult = { _, _ -> true },
                sendHandoff = { _, req -> sent += req },
                currentTarget = { target },
                profileFor = { profile },
                hasExtension = { true },
                loadResponse = { _, _ -> r },
                resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
            )
            resolver.onRequest(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), target, exact)
            assertEquals("s$season e$episode", 1, sent.size)
            assertEquals("s$season e$episode", expected, sent.single().siblings.map { it.data })
            assertTrue(sent.single().siblings.all { it.position == 0L && it.duration == 0L })
        }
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
    @Test
    fun descending_provider_list_and_boundaries_use_shared_episode_order() {
        val r = responseWith(
            listOf(
                Episode(data = "s2e2", name = "Episode 2", season = 2, episode = 2),
                Episode(data = "s2e1", name = "Episode 1", season = 2, episode = 1),
                Episode(data = "s1e2", name = "Episode 2", season = 1, episode = 2),
                Episode(data = "s1e1", name = "Episode 1", season = 1, episode = 1),
            ),
        )
        val next1 = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 1, 1, 1), 1)
        assertEquals("s1e2", next1?.episode?.data)
        val next2 = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 1, 2, 1), 1)
        assertEquals("s2e1", next2?.episode?.data)
        val prev = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 2, 1, -1), -1)
        assertEquals("s1e2", prev?.episode?.data)
        assertNull(selectAdjacentContinueWatchingEpisode(r, requestFor(r, 1, 1, -1), -1))
        assertNull(selectAdjacentContinueWatchingEpisode(r, requestFor(r, 2, 2, 1), 1))
        // Synthetic wire indices remain usable around the target even for provider index 0.
        assertEquals(1, next1!!.episode.index)
        assertEquals(0, next1.siblings.first().index)
        assertEquals(2, next1.siblings.last().index)
    }

    @Test
    fun specials_go_after_regular_seasons_and_never_before_s1e1() {
        val r = responseWith(
            listOf(
                Episode(data = "s0e1", name = "Special 1", season = 0, episode = 1),
                Episode(data = "s1e1", name = "Episode 1", season = 1, episode = 1),
                Episode(data = "s1e2", name = "Episode 2", season = 1, episode = 2),
                Episode(data = "s2e1", name = "Episode 1", season = 2, episode = 1),
                Episode(data = "s0e2", name = "Special 2", season = 0, episode = 2),
            ),
        )
        assertNull("S1E1 previous must not be a special", selectAdjacentContinueWatchingEpisode(r, requestFor(r, 1, 1, -1), -1))
        val lastRegularNext = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 2, 1, 1), 1)
        assertEquals("s0e1", lastRegularNext?.episode?.data)
        val backFromSpecial = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 0, 1, -1), -1)
        assertEquals("s2e1", backFromSpecial?.episode?.data)
        val secondSpecial = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 0, 1, 1), 1)
        assertEquals("s0e2", secondSpecial?.episode?.data)
    }

    @Test
    fun null_seasons_order_by_episode_and_exact_neighbor_id_wins_when_present() {
        val nullResponse = responseWith(
            listOf(
                Episode(data = "null-e2", name = "Episode 2", season = null, episode = 2),
                Episode(data = "null-e1", name = "Episode 1", season = null, episode = 1),
            ),
        )
        val nullNext = selectAdjacentContinueWatchingEpisode(
            nullResponse,
            requestFor(nullResponse, null, 1, 1),
            1,
        )
        assertEquals("null-e2", nullNext?.episode?.data)
        val nullPrev = selectAdjacentContinueWatchingEpisode(
            nullResponse,
            requestFor(nullResponse, null, 2, -1),
            -1,
        )
        assertEquals("null-e1", nullPrev?.episode?.data)

        val r = response()
        val s1e1 = requestFor(r, 1, 1, 1)
        val s2e1Id = r.getId() + 2 * 100_000 + 1 + 1
        val exact = selectAdjacentContinueWatchingEpisode(
            r,
            s1e1.copy(neighborEpisodeId = s2e1Id),
            1,
        )
        assertEquals("s2e1", exact?.episode?.data)
        val unknown = selectAdjacentContinueWatchingEpisode(
            r,
            s1e1.copy(neighborEpisodeId = 123456789),
            1,
        )
        assertNull("known TV neighbor id must not silently fall back to another id", unknown)
    }

    @Test
    fun duplicate_episode_numbers_tie_break_by_provider_index() {
        val r = responseWith(
            listOf(
                Episode(data = "dup-a", name = "Episode 1", season = 1, episode = 1),
                Episode(data = "dup-b", name = "Episode 1", season = 1, episode = 1),
                Episode(data = "s1e2", name = "Episode 2", season = 1, episode = 2),
            ),
        )
        // Upstream de-duplicates identical generated ids; the shared comparator still defines a
        // deterministic order for maps/lists that carry duplicate episode numbers by provider index.
        val a = fakeEpisode(id = 11, season = 1, episode = 1, index = 0, data = "dup-a")
        val b = fakeEpisode(id = 12, season = 1, episode = 1, index = 1, data = "dup-b")
        assertTrue(com.lagradost.cloudstream3.tvlink.TvLinkEpisodeOrder.compare(a, b) < 0)
        assertTrue(com.lagradost.cloudstream3.tvlink.TvLinkEpisodeOrder.compare(b, a) > 0)
        // Upstream/phone candidates de-duplicate same-id duplicates like the TV episode map;
        // the shared comparator still orders surviving distinct episodes.
        val first = selectAdjacentContinueWatchingEpisode(r, requestFor(r, 1, 1, 1), 1)
        assertEquals("s1e2", first?.episode?.data)
    }

    private fun fakeEpisode(
        id: Int,
        season: Int?,
        episode: Int,
        index: Int,
        data: String,
    ) = com.lagradost.cloudstream3.ui.result.ResultEpisode(
        headerName = "Placeholder Show",
        name = "Episode $episode",
        poster = null,
        episode = episode,
        seasonIndex = season,
        season = season,
        data = data,
        apiName = "PlaceholderProvider",
        id = id,
        index = index,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = -1,
        videoWatchState = com.lagradost.cloudstream3.ui.result.VideoWatchState.None,
    )

}
