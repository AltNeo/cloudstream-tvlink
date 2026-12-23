package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteLinkGeneratorTest {
    private fun episode(id: Int = 1001, index: Int = 0): ResultEpisode = ResultEpisode(
        headerName = "Placeholder Show",
        name = "Placeholder Episode",
        poster = null,
        episode = 1,
        seasonIndex = null,
        season = null,
        data = "placeholder-episode-data",
        apiName = "PlaceholderProvider",
        id = id,
        index = index,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.Movie,
        parentId = 2001,
        videoWatchState = VideoWatchState.None,
    )

    @Suppress("DEPRECATION")
    private fun link(
        name: String,
        url: String,
        type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        headers: Map<String, String> = emptyMap(),
    ): ExtractorLink = ExtractorLink(
        source = "PlaceholderProvider",
        name = name,
        url = url,
        referer = "https://media.example/watch",
        quality = 720,
        headers = headers,
        type = type,
    )

    private fun subtitle(
        name: String,
        url: String,
        origin: SubtitleOrigin = SubtitleOrigin.URL,
        headers: Map<String, String> = emptyMap(),
    ): SubtitleData = SubtitleData(
        originalName = name,
        nameSuffix = "",
        url = url,
        origin = origin,
        mimeType = "text/vtt",
        headers = headers,
        languageCode = "en",
    )

    @Test
    fun remote_generator_emits_preferred_and_forced_initial_link_once() {
        val clicked = episode()
        val first = link("First", "https://media.example/first.mp4")
        val preferred = link(
            "Preferred",
            "https://media.example/preferred.m3u8",
            ExtractorLinkType.M3U8,
        )
        val third = link(
            "Third",
            "https://media.example/third.mpd",
            ExtractorLinkType.DASH,
        )
        val generator = RemoteLinkGenerator(
            episodes = listOf(clicked),
            links = listOf(first, preferred, third),
            preferredLink = 1,
        )

        val forced = PlayerRemotePort.takeForcedInitialLink(generator)
        assertSame(preferred, forced?.first)
        assertNull(forced?.second)
        assertNull(PlayerRemotePort.takeForcedInitialLink(generator))

        val emitted = mutableListOf<VideoLink>()
        val emittedSubs = mutableListOf<SubtitleData>()
        val result = runBlocking {
            generator.generateLinks(
                clearCache = false,
                sourceTypes = LOADTYPE_INAPP,
                callback = { emitted += it },
                subtitleCallback = { emittedSubs += it },
                offset = 0,
                isCasting = false,
            )
        }

        assertTrue(result)
        assertEquals(3, emitted.size)
        assertSame(preferred, emitted[0].first)
        assertSame(first, emitted[1].first)
        assertSame(third, emitted[2].first)
        emitted.forEach { assertNull(it.second) }
        assertEquals(ExtractorLinkType.M3U8, emitted[0].first?.type)
        assertTrue(emittedSubs.isEmpty())

        // A second replay still emits in memory, without re-arming the one-shot forced link.
        emitted.clear()
        assertTrue(
            runBlocking {
                generator.generateLinks(
                    clearCache = false,
                    sourceTypes = LOADTYPE_INAPP,
                    callback = { emitted += it },
                    subtitleCallback = {},
                    offset = 0,
                    isCasting = false,
                )
            }
        )
        assertEquals(3, emitted.size)
        assertSame(preferred, emitted[0].first)
        assertNull(PlayerRemotePort.takeForcedInitialLink(generator))
    }

    @Test
    fun remote_generator_has_cache_false_and_url_subs_only() {
        val clicked = episode()
        val validSub = subtitle(
            "English",
            "https://media.example/subs/en.vtt",
            headers = mapOf("X-Custom" to "placeholder-header-value"),
        )
        val validSecond = subtitle(
            "Spanish",
            "http://media.example/subs/es.vtt",
        )
        val embedded = subtitle(
            "Embedded",
            "embedded-placeholder-id",
            SubtitleOrigin.EMBEDDED_IN_VIDEO,
        )
        val downloaded = subtitle(
            "Downloaded",
            "file:///placeholder/downloaded.vtt",
            SubtitleOrigin.DOWNLOADED_FILE,
        )
        val unsupportedUrl = subtitle(
            "Unsupported",
            "ftp://media.example/subs/bad.vtt",
            SubtitleOrigin.URL,
        )
        val blankUrl = subtitle("Blank", "", SubtitleOrigin.URL)
        val generator = RemoteLinkGenerator(
            episodes = listOf(clicked),
            links = listOf(link("Only", "https://media.example/only.mp4")),
            subtitles = listOf(
                validSub,
                embedded,
                downloaded,
                validSecond,
                unsupportedUrl,
                blankUrl,
            ),
        )

        assertFalse(generator.hasCache)
        assertFalse(generator.canSkipLoading)
        assertEquals(clicked.id, generator.getId(0))
        assertNull(generator.getId(1))

        val emittedSubs = mutableListOf<SubtitleData>()
        val result = runBlocking {
            generator.generateLinks(
                clearCache = false,
                sourceTypes = LOADTYPE_INAPP,
                callback = {},
                subtitleCallback = { emittedSubs += it },
                offset = 0,
                isCasting = false,
            )
        }

        assertTrue(result)
        assertEquals(listOf(validSub, validSecond), emittedSubs)
        assertSame(validSub, emittedSubs[0])
        assertSame(validSecond, emittedSubs[1])
        emittedSubs.forEach { assertEquals(SubtitleOrigin.URL, it.origin) }
        assertEquals(validSub.headers, emittedSubs[0].headers)

        val rendered = generator.toString()
        assertEquals(
            "RemoteLinkGenerator(episodes=1, links=1, subs=2, hasPreferred=false)",
            rendered,
        )
        listOf(
            "media.example",
            "placeholder-header-value",
            "PlaceholderProvider",
            "English",
            "X-Custom",
        ).forEach { forbidden ->
            assertFalse(forbidden, rendered.contains(forbidden))
        }
    }

    @Test
    fun remote_generator_ignores_siblings_and_resolve_in_p1() {
        val clicked = episode(id = 1001, index = 0)
        val sibling = episode(id = 1002, index = 1)
        val only = link("Only", "https://media.example/only.mp4")
        val generator = RemoteLinkGenerator(
            episodes = listOf(clicked, sibling),
            links = listOf(only),
            preferredLink = 0,
        )

        assertEquals(listOf(clicked), generator.videos)
        assertEquals(clicked.id, generator.getId(0))
        assertNull(generator.getId(1))
        assertFalse(generator.hasNext(0))
        assertFalse(generator.hasPrev(0))
        assertSame(only, PlayerRemotePort.takeForcedInitialLink(generator)?.first)

        var callbackCount = 0
        var subtitleCount = 0
        val siblingResult = runBlocking {
            generator.generateLinks(
                clearCache = true,
                sourceTypes = LOADTYPE_INAPP,
                callback = { callbackCount += 1 },
                subtitleCallback = { subtitleCount += 1 },
                offset = 1,
                isCasting = false,
            )
        }
        assertFalse(siblingResult)
        assertEquals(0, callbackCount)
        assertEquals(0, subtitleCount)

        val emitted = mutableListOf<Pair<ExtractorLink?, ExtractorUri?>>()
        val refreshResult = runBlocking {
            generator.generateLinks(
                clearCache = true,
                sourceTypes = LOADTYPE_INAPP,
                callback = { emitted += it },
                subtitleCallback = {},
                offset = 0,
                isCasting = true,
            )
        }
        assertTrue(refreshResult)
        assertEquals(1, emitted.size)
        assertSame(only, emitted.single().first)
        assertNull(PlayerRemotePort.takeForcedInitialLink(generator))
    }
}
