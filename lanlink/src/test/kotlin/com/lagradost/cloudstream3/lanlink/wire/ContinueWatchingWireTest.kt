package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingWireTest {
    private val request = ContinueWatchingRequest(
        requestId = "cw-1",
        apiName = "PlaceholderProvider",
        url = "https://media.example/watch/show",
        name = "Placeholder Show",
        type = WireMediaType.TvSeries,
        parentId = 2001,
        episodeId = 3002,
        episode = 2,
        season = 1,
        positionMs = 60_000L,
        durationMs = 300_000L,
    )

    @Test
    fun cw_messages_round_trip_redacted_and_handoff_correlation_validates() {
        val reqDecoded = WireCodec.decode(WireCodec.encode(WireCodec.continueWatchingRequestEnvelope(request, 1L)))
        assertEquals(request, (reqDecoded as WireMessage.Known).payload)
        val reqText = request.toString()
        assertFalse(reqText.contains("media.example"))
        assertFalse(reqText.contains("PlaceholderProvider"))
        assertFalse(reqText.contains("Placeholder Show"))
        assertFalse(reqText.contains("2001"))
        assertFalse(reqText.contains("3002"))
        assertFalse(reqText.contains("episode=2"))
        assertFalse(reqText.contains("parentId=2001"))

        val cancel = ContinueWatchingCancel("cw-1")
        val cancelDecoded = WireCodec.decode(WireCodec.encode(WireCodec.continueWatchingCancelEnvelope(cancel, 2L)))
        assertEquals(cancel, (cancelDecoded as WireMessage.Known).payload)

        val result = ContinueWatchingResult("cw-1", ContinueWatchingResultCode.missing_extension)
        val resultDecoded = WireCodec.decode(WireCodec.encode(WireCodec.continueWatchingResultEnvelope(result, 3L)))
        assertEquals(result, (resultDecoded as WireMessage.Known).payload)

        val handoff = Handoff(
            id = "h-1",
            leaseGen = 0L,
            profile = ProfileBindingRef(1, 2, "0123456789abcdef0123456789abcdef"),
            header = WireHeader("PlaceholderProvider", "https://media.example/watch/show", WireMediaType.TvSeries, "Placeholder Show", null, 2001),
            episode = WireEpisode("Placeholder Show", null, null, 2, 1, 1, "ep-data", "PlaceholderProvider", 3002, 1, 0, 300_000, null, WireMediaType.TvSeries, 2001, WireWatchState.None),
            links = emptyList(),
            subs = emptyList(),
            correlationId = "cw-1",
        )
        val encoded = WireCodec.encode(WireCodec.handoffEnvelope(handoff, 4L))
        val decoded = WireCodec.decode(encoded) as WireMessage.Known
        assertEquals(handoff, decoded.payload)
        assertTrue(handoff.toString().contains("hasCorrelation=true"))
        assertFalse(handoff.toString().contains("cw-1"))
    }

    @Test
    fun cw_requests_reject_urls_bounds_and_unknown_future_types_ignored() {
        for (bad in listOf(
            request.copy(requestId = "bad id"),
            request.copy(url = "not-a-url"),
            request.copy(name = "   "),
            request.copy(apiName = "https://media.example/api"),
            request.copy(parentId = -1),
            request.copy(episodeId = -1),
            request.copy(episode = -1),
            request.copy(season = -1),
            request.copy(positionMs = -1L),
            request.copy(durationMs = PlayerRemoteLimits.MAX_POSITION_MS + 1L),
            request.copy(name = "x".repeat(257)),
        )) {
            assertThrowsWireFormat { WireCodec.continueWatchingRequestEnvelope(bad, 1L) }
        }
        assertThrowsWireFormat {
            WireCodec.handoffEnvelope(
                Handoff(
                    id = "h-1",
                    leaseGen = 0L,
                    profile = ProfileBindingRef(1, 2, "0123456789abcdef0123456789abcdef"),
                    header = WireHeader("P", "https://media.example/watch", WireMediaType.Movie, "T", null, 1),
                    episode = WireEpisode("T", null, null, 0, null, null, "d", "P", 1, 0, 0, 1, null, WireMediaType.Movie, 1, WireWatchState.None),
                    links = emptyList(),
                    subs = emptyList(),
                    correlationId = "bad correlation",
                ),
                1L,
            )
        }
        val future = WireEnvelope(1, 1, t = "ContinueWatchingFuture", body = JsonObject(emptyMap()))
        assertEquals(WireMessage.Ignore, WireCodec.decode(WireCodec.encode(future)))
    }

    private fun assertThrowsWireFormat(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected malformed CW wire data to be rejected")
        } catch (_: IllegalArgumentException) {
            assertTrue(true)
        }
    }
}
