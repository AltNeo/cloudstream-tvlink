package com.lagradost.cloudstream3.lanlink.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressSyncWireTest {
    private fun assertRejects(block: () -> Unit) {
        var rejected = false
        try {
            block()
        } catch (_: WireFormatException) {
            rejected = true
        }
        assertTrue("expected WireFormatException", rejected)
    }

    @Test
    fun progress_messages_round_trip_and_redact_to_string() {
        val clock = ProgressClock(123_456L)
        val clockDecoded = WireCodec.decode(WireCodec.encode(WireCodec.progressClockEnvelope(clock, 1L)))
        assertEquals(clock, (clockDecoded as WireMessage.Known).payload)

        val summary = ProgressSummaryPage(
            syncId = "sync-1",
            page = 0,
            more = true,
            items = listOf(ProgressSummaryItemWire(42L, 1_000L), ProgressSummaryItemWire(43L, -1L)),
        )
        val summaryDecoded = WireCodec.decode(WireCodec.encode(WireCodec.progressSummaryPageEnvelope(summary, 2L)))
        assertEquals(summary, (summaryDecoded as WireMessage.Known).payload)

        val request = ProgressRequestPage("sync-1", 0, false, listOf(42L, 43L))
        val requestDecoded = WireCodec.decode(WireCodec.encode(WireCodec.progressRequestPageEnvelope(request, 3L)))
        assertEquals(request, (requestDecoded as WireMessage.Known).payload)

        val card = ProgressCardWire(
            apiName = "SecretProvider",
            url = "https://media.example/secret-title",
            dubKey = "Subbed",
            parentId = -202,
            episodeId = -1001,
            episode = 4,
            season = 1,
            timeMs = 1_000L,
            meta = ProgressCardMetaWire(
                type = WireMediaType.TvSeries,
                name = "Private Show Name",
                poster = "https://media.example/poster.jpg",
                cacheTimeMs = 900L,
            ),
        )
        val pos = ProgressPositionWire(
            apiName = "SecretProvider",
            url = "https://media.example/secret-title",
            dubKey = "Subbed",
            parentId = -202,
            episodeId = -1001,
            episode = 4,
            season = 1,
            positionMs = 50_000L,
            durationMs = 300_000L,
            timeMs = 1_000L,
        )
        val page = ProgressEntryPage("sync-1", 0, false, listOf(card), listOf(pos))
        val pageDecoded = WireCodec.decode(WireCodec.encode(WireCodec.progressEntryPageEnvelope(page, 4L)))
        assertEquals(page, (pageDecoded as WireMessage.Known).payload)

        val rendered = listOf(clock, summary, request, card, card.meta, pos, page).joinToString("|") { it.toString() }
        listOf("SecretProvider", "media.example", "Private Show Name", "-202", "-1001").forEach {
            assertFalse("toString must not leak $it", rendered.contains(it))
        }
    }

    @Test
    fun validation_rejects_bad_fields_and_bounds() {
        assertRejects {
            WireCodec.progressClockEnvelope(ProgressClock(-1L), 1L)
        }
        assertRejects {
            WireCodec.progressSummaryPageEnvelope(
                ProgressSummaryPage("", 0, false, emptyList()),
                1L,
            )
        }
        assertRejects {
            WireCodec.progressSummaryPageEnvelope(
                ProgressSummaryPage(
                    "s", 0, false,
                    List(ProgressSyncLimits.MAX_SUMMARY_ITEMS + 1) { ProgressSummaryItemWire(it.toLong(), 0L) },
                ),
                1L,
            )
        }
        assertRejects {
            WireCodec.progressEntryPageEnvelope(
                ProgressEntryPage(
                    "s", 0, false,
                    cards = listOf(
                        ProgressCardWire("P", "https://media.example/x", null, 1, null, 1, 1, 1L),
                    ),
                ),
                1L,
            )
        }
        assertRejects {
            WireCodec.progressEntryPageEnvelope(
                ProgressEntryPage(
                    "s", 0, false,
                    positions = listOf(
                        ProgressPositionWire("P", "https://media.example/x", null, null, 1, 1, 1, 1L, 1L, 1L, dated = false),
                    ),
                ),
                1L,
            )
        }
        // Finished removal has no episodeId and is valid.
        val removed = ProgressEntryPage(
            "s", 0, false,
            cards = listOf(
                ProgressCardWire("P", "https://media.example/x", null, 1, null, null, null, 1L, finishedRemoved = true),
            ),
        )
        WireCodec.encode(WireCodec.progressEntryPageEnvelope(removed, 1L))
    }

    @Test
    fun paging_keeps_every_page_within_existing_body_budget_and_round_trips() {
        val longUrl = "https://media.example/" + "a".repeat(7_500)
        val cards = (0 until 40).map { i ->
            ProgressCardWire(
                apiName = "Provider$i",
                url = longUrl,
                parentId = i,
                episodeId = i + 1000,
                episode = i + 1,
                season = 1,
                timeMs = i.toLong(),
                meta = ProgressCardMetaWire(WireMediaType.TvSeries, "Show $i", null, i.toLong()),
            )
        }
        val positions = (0 until 80).map { i ->
            ProgressPositionWire(
                apiName = "Provider$i",
                url = longUrl,
                parentId = i,
                episodeId = i + 1000,
                episode = i + 1,
                season = 1,
                positionMs = 10_000L,
                durationMs = 300_000L,
                timeMs = i.toLong(),
            )
        }
        val entryPages = ProgressWirePager.entryPages("sync-page", cards, positions)
        var seenCards = 0
        var seenPositions = 0
        entryPages.forEachIndexed { index, page ->
            assertEquals(index, page.page)
            assertEquals(index < entryPages.lastIndex, page.more)
            WireCodec.encode(WireCodec.progressEntryPageEnvelope(page, index.toLong()))
            seenCards += page.cards.size
            seenPositions += page.positions.size
        }
        assertEquals(cards.size, seenCards)
        assertEquals(positions.size, seenPositions)

        val summaryItems = (0 until 200).map { ProgressSummaryItemWire(it.toLong(), it.toLong()) }
        val summaryPages = ProgressWirePager.summaryPages("sync-summary", summaryItems)
        assertEquals(200, summaryPages.sumOf { it.items.size })
        summaryPages.forEachIndexed { i, page ->
            assertEquals(i, page.page)
            assertEquals(i < summaryPages.lastIndex, page.more)
            WireCodec.encode(WireCodec.progressSummaryPageEnvelope(page, i.toLong()))
        }
        val requestPages = ProgressWirePager.requestPages("sync-req", (0 until 300).map { it.toLong() }.toSet())
        assertEquals(300, requestPages.sumOf { it.keyHashes.size })
        requestPages.forEachIndexed { i, page ->
            assertEquals(i, page.page)
            assertEquals(i < requestPages.lastIndex, page.more)
            WireCodec.encode(WireCodec.progressRequestPageEnvelope(page, i.toLong()))
        }
    }
}
