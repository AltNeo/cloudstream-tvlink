package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingValidationFixTest {
    private val qaUrl = "http://192.0.2.10:18080/qa/series"
    private val target = TvLinkPhoneTarget("peer-tv", "Living Room TV", "token-tv", 2L)
    private val profile = ProfileSnapshot(2, "Phone Profile")

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun seriesResponse(): LoadResponse = TvSeriesLoadResponse(
        name = "QA Sample Series",
        url = qaUrl,
        apiName = "TV Link QA Fixture",
        type = TvType.TvSeries,
        episodes = listOf(
            Episode(data = "qa-episode-data", name = "Episode 2", season = 1, episode = 2),
        ),
        posterUrl = null,
    )

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun movieResponse(): LoadResponse = MovieLoadResponse(
        name = "QA Sample Movie",
        url = qaUrl,
        apiName = "TV Link QA Fixture",
        type = TvType.Movie,
        dataUrl = "qa-movie-data",
        posterUrl = null,
    )

    private fun seriesMainId(): Int = seriesResponse().getId().also {
        // QA fixture URL hashes to a signed Int (Java String.hashCode).
        assertTrue("expected signed fixture hash", it < 0)
    }

    private fun seriesCard(
        url: String = qaUrl,
        name: String = "QA Sample Series",
        apiName: String = "TV Link QA Fixture",
        parentId: Int = seriesMainId(),
        episodeId: Int = parentId + 100_003,
        episode: Int? = 2,
        season: Int? = 1,
        watchPos: DataStoreHelper.PosDur? = DataStoreHelper.PosDur(60_000L, 300_000L),
        type: TvType = TvType.TvSeries,
    ): DataStoreHelper.ResumeWatchingResult = DataStoreHelper.ResumeWatchingResult(
        name = name,
        url = url,
        apiName = apiName,
        type = type,
        posterUrl = null,
        watchPos = watchPos,
        id = episodeId,
        parentId = parentId,
        episode = episode,
        season = season,
        isFromDownload = false,
    )

    private data class Case(
        val label: String,
        val card: DataStoreHelper.ResumeWatchingResult,
        val response: LoadResponse,
        val check: (ContinueWatchingRequest) -> Unit = {},
    )

    @Test
    fun real_provider_shapes_build_encode_decode_and_phone_handle_without_refusal() {
        val series = seriesResponse()
        val movie = movieResponse()
        val movieId = movie.getId()
        val longTitle = "影".repeat(400)
        val cases = listOf(
            Case("negative ids", seriesCard(parentId = seriesMainId(), episodeId = seriesMainId() + 100_003), series) {
                assertTrue(it.parentId < 0)
                assertTrue(it.episodeId < 0)
            },
            Case("json url", seriesCard(url = """{"id":1,"type":"tv"}"""), series) {
                assertEquals("""{"id":1,"type":"tv"}""", it.url)
            },
            Case("relative url", seriesCard(url = "/qa/series"), series) {
                assertEquals("/qa/series", it.url)
            },
            Case("url with spaces", seriesCard(url = "https://media.example/watch show"), series) {
                assertEquals("https://media.example/watch show", it.url)
            },
            Case("null season episode 0 movie", seriesCard(
                parentId = movieId,
                episodeId = movieId,
                episode = null,
                season = null,
                type = TvType.Movie,
                watchPos = null,
            ), movie) {
                assertEquals(0, it.episode)
                assertNull(it.season)
                assertEquals(0L, it.positionMs)
                assertEquals(0L, it.durationMs)
            },
            Case("400-char unicode title", seriesCard(name = longTitle), series) {
                assertTrue(it.name.isNotBlank())
                assertTrue(HandoffValidation.utf8Size(it.name) <= 256)
            },
            Case("domain title", seriesCard(name = "Movies.com: X"), series) {
                assertEquals("Movies.com: X", it.name)
            },
            Case("duration 0", seriesCard(watchPos = DataStoreHelper.PosDur(90_000L, 0L)), series) {
                assertEquals(0L, it.durationMs)
                assertEquals(90_000L, it.positionMs)
            },
            Case("position beyond duration", seriesCard(
                watchPos = DataStoreHelper.PosDur(999_999L, 300_000L),
            ), series) {
                assertEquals(300_000L, it.durationMs)
                assertEquals(300_000L, it.positionMs)
            },
        )

        for (case in cases) {
            val built = buildContinueWatchingRequest(case.card)
                ?: error("production builder refused ${case.label}")
            case.check(built)
            assertTrue(built.parentId != 0 && built.episodeId != 0)

            val encoded = WireCodec.encode(WireCodec.continueWatchingRequestEnvelope(built, 1L))
            val decoded = (WireCodec.decode(encoded) as WireMessage.Known).payload as ContinueWatchingRequest
            assertEquals(case.label, built, decoded)

            val handoffs = ArrayList<SendToTvRequest>()
            val results = ArrayList<ContinueWatchingResult>()
            val resolver = ContinueWatchingPhoneResolver(
                sendResult = { _, result -> results += result; true },
                sendHandoff = { _, request -> handoffs += request },
                currentTarget = { target },
                profileFor = { profile },
                hasExtension = { true },
                loadResponse = { _, _ -> case.response },
                resolvePlayback = { _, _ -> CwResolvedPlayback(emptyList(), emptyList()) },
            )
            resolver.onRequest(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), target, decoded)

            val handoff = handoffs.singleOrNull()
            assertTrue("${case.label}: phone results=$results", handoff != null)
            assertEquals(decoded.requestId, handoff!!.correlationId)
            assertEquals(decoded.parentId, handoff.episode.parentId)
            assertEquals(decoded.episodeId, handoff.episode.id)
            assertTrue(handoff.headerOverride?.url != null)
            assertTrue("${case.label}: unexpected phone failure $results", results.isEmpty())
        }
    }

    @Test
    fun actual_fixture_qaseries_signed_hash_encodes_through_receiver_transport() {
        val response = seriesResponse()
        val mainId = response.getId()
        assertTrue(mainId < 0)
        val built = buildContinueWatchingRequest(
            seriesCard(parentId = mainId, episodeId = mainId + 100_003),
        )!!
        assertTrue(built.parentId < 0)
        assertTrue(built.episodeId < 0)

        var captured: WireEnvelope? = null
        val transport = ReceiverSessionTransport(
            canonicalSession = Any(),
            authenticatedPeerId = "peer-tv",
            sessionToken = "token-tv",
            sessionGeneration = 1L,
            sendEnvelope = { envelope ->
                captured = envelope
                true
            },
            liveCheck = { true },
            authorizePlayCheck = { true },
        )
        assertTrue(transport.sendContinueWatchingRequest(built))
        val decoded = WireCodec.decode(WireCodec.encode(captured!!)) as WireMessage.Known
        assertEquals(built, decoded.payload)
    }
}
