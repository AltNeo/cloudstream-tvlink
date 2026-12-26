package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireAudio
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireSub
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.tvlink.player.PlayerArtwork
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WirePlaybackMapperTest {
    private fun sample(): Handoff = Handoff(
        id = "handoff-1",
        leaseGen = 0,
        profile = ProfileBindingRef(2, 4, "0123456789abcdef0123456789abcdef"),
        header = WireHeader(
            apiName = "PlaceholderProvider",
            url = "https://media.example/watch",
            type = WireMediaType.TvSeries,
            name = "Placeholder Show",
            poster = "https://media.example/poster.jpg",
            id = 4242,
        ),
        episode = WireEpisode(
            headerName = "Pilot",
            name = "Episode 1",
            poster = null,
            episode = 2,
            seasonIndex = 0,
            season = 1,
            data = "placeholder-episode-data",
            apiName = "PlaceholderProvider",
            id = 1001,
            index = 3,
            position = 987L,
            duration = 4567L,
            isFiller = false,
            tvType = WireMediaType.TvSeries,
            parentId = 4242,
            videoWatchState = WireWatchState.Watched,
            totalEpisodeIndex = 4,
            airDate = 1234L,
            runTime = 24,
        ),
        links = listOf(
            WireLink.Direct(
                name = "Direct 720p",
                source = "PlaceholderProvider",
                quality = 720,
                headers = mapOf("X-Keep" to "value", "User-Agent" to "TestUA/1"),
                referer = "https://media.example/page",
                url = "https://media.example/video.mp4",
                type = WireLinkType.VIDEO,
                audio = listOf(
                    WireAudio("https://media.example/audio.mp3", mapOf("X-Audio" to "a")),
                ),
            ),
        ),
        subs = listOf(
            WireSub(
                url = "https://media.example/subs/en.vtt",
                originalName = "English",
                nameSuffix = "CC",
                mimeType = "text/vtt",
                languageCode = "en",
                headers = mapOf("X-Sub" to "s"),
            ),
        ),
        preferredLink = 0,
        startPositionMs = 500L,
    )

    @Test
    fun playback_mapper_preserves_ids_position_types_and_per_resource_headers() = runBlocking {
        val mapped = WirePlaybackMapper.map(sample())
        assertEquals("handoff-1", mapped.handoffId)
        assertEquals(1001, mapped.episode.id)
        assertEquals(3, mapped.episode.index)
        assertEquals(987L, mapped.episode.position)
        assertEquals(4567L, mapped.episode.duration)
        assertEquals(TvType.TvSeries, mapped.episode.tvType)
        assertEquals(VideoWatchState.Watched, mapped.episode.videoWatchState)
        assertNull(mapped.episode.score)
        assertNull(mapped.episode.description)
        assertEquals("https://media.example/poster.jpg", mapped.episode.poster)

        val link = mapped.links.single()
        assertEquals("PlaceholderProvider", link.source)
        assertEquals("Direct 720p", link.name)
        assertEquals("https://media.example/video.mp4", link.url)
        assertEquals("https://media.example/page", link.referer)
        assertEquals(mapOf("X-Keep" to "value", "User-Agent" to "TestUA/1"), link.headers)
        assertEquals(ExtractorLinkType.VIDEO, link.type)
        assertEquals("https://media.example/audio.mp3", link.audioTracks.single().url)
        assertEquals(mapOf("X-Audio" to "a"), link.audioTracks.single().headers)

        val sub = mapped.subtitles.single()
        assertEquals("English", sub.originalName)
        assertEquals("CC", sub.nameSuffix)
        assertEquals("https://media.example/subs/en.vtt", sub.url)
        assertEquals(SubtitleOrigin.URL, sub.origin)
        assertEquals("en", sub.languageCode)
        assertEquals(mapOf("X-Sub" to "s"), sub.headers)
        assertEquals(0, mapped.preferredLink)
        assertFalse(mapped.toString().contains("media.example"))
        assertFalse(mapped.toString().contains("X-Keep"))
    }

    @Test
    fun playback_mapper_rebuilds_tv_objects_with_redacted_headers_and_tostring() = runBlocking<Unit> {
        val original = sample()
        val wireLink = original.links.single() as WireLink.Direct
        val sensitive = original.copy(
            links = listOf(
                wireLink.copy(
                    headers = mapOf(
                        "Cookie" to "session=placeholder-cookie-secret",
                        "Authorization" to "Bearer placeholder-auth-secret",
                        "User-Agent" to "TestUA/1",
                    ),
                    referer = "https://media.example/private-referer",
                    audio = listOf(
                        WireAudio(
                            "https://media.example/private-audio.mp3",
                            mapOf("Cookie" to "audio=placeholder-audio-secret"),
                        ),
                    ),
                ),
            ),
            subs = listOf(
                original.subs.single().copy(
                    headers = mapOf(
                        "Authorization" to "Bearer placeholder-sub-secret",
                        "Referer" to "https://media.example/private-sub-referer",
                    ),
                ),
            ),
        )
        val mapped = WirePlaybackMapper.map(sensitive)
        val link = mapped.links.single()
        val audio = link.audioTracks.single()
        val sub = mapped.subtitles.single()
        // Map behavior and equality still work through the redacted wrapper.
        assertEquals(sensitive.links.single().let { (it as WireLink.Direct).headers }, link.headers)
        assertEquals(mapOf("Cookie" to "audio=placeholder-audio-secret"), audio.headers)
        assertEquals(sensitive.subs.single().headers, sub.headers)
        assertEquals("Headers(count=3)", link.headers.toString())
        assertEquals("Headers(count=1)", audio.headers.toString())
        assertEquals("Headers(count=2)", sub.headers.toString())

        // Link toString is fully redacted (no URL/referer/headers); audio/sub data-class URL fields
        // remain upstream fields, but their header maps never print names or values.
        val linkDiagnostics = link.toString()
        listOf(
            "media.example", "private-referer", "Cookie", "Authorization", "User-Agent",
            "placeholder-cookie-secret", "placeholder-auth-secret",
        ).forEach { secret ->
            assertFalse("TV link toString leaked $secret", linkDiagnostics.contains(secret))
        }
        val headerDiagnostics = listOf(
            link.headers.toString(),
            audio.headers.toString(),
            sub.headers.toString(),
            mapped.toString(),
        ).joinToString("\n")
        listOf(
            "media.example", "private-referer", "private-sub-referer", "Cookie", "Authorization",
            "User-Agent", "Referer", "placeholder-cookie-secret", "placeholder-auth-secret",
            "placeholder-audio-secret", "placeholder-sub-secret",
        ).forEach { secret ->
            assertFalse("TV reconstructed header diagnostics leaked $secret", headerDiagnostics.contains(secret))
        }
        val subDiagnostics = listOf(audio.toString(), sub.toString()).joinToString("\n")
        listOf(
            "private-sub-referer", "Cookie", "Authorization", "User-Agent", "Referer",
            "placeholder-cookie-secret", "placeholder-auth-secret", "placeholder-audio-secret",
            "placeholder-sub-secret",
        ).forEach { secret ->
            assertFalse("TV audio/subtitle toString leaked $secret", subDiagnostics.contains(secret))
        }
        assertTrue(link.toString().startsWith("ExtractorLink("))
        assertTrue(link is RedactedPlayerLink)
    }

    @Test
    fun playback_mapper_uses_handoff_header_poster_fallback_when_episode_poster_is_absent() = runBlocking {
        val original = sample()
        val mapped = WirePlaybackMapper.map(original)
        assertEquals(original.header.poster, mapped.episode.poster)
        assertEquals(original.header.poster, PlayerArtwork.metadata(mapped.episode, null)?.url)

        val episodePoster = "https://media.example/episode-poster.jpg"
        val episodeWins = WirePlaybackMapper.map(
            original.copy(episode = original.episode.copy(poster = episodePoster)),
        )
        assertEquals(episodePoster, episodeWins.episode.poster)

        val noHeaderPoster = WirePlaybackMapper.map(
            original.copy(header = original.header.copy(poster = null)),
        )
        assertNull(noHeaderPoster.episode.poster)
    }

    @Test
    fun playback_mapper_rejects_invalid_handoff_before_effects() {
        val invalid = sample().copy(
            links = listOf(
                (sample().links.single() as WireLink.Direct).copy(url = "http://localhost/video.mp4"),
            ),
        )
        assertThrows(WireFormatException::class.java) {
            runBlocking { WirePlaybackMapper.map(invalid) }
        }
    }

    @Test
    fun next_sibling_is_the_nearest_later_one_with_its_own_ids_and_absent_for_the_last_episode() = kotlinx.coroutines.runBlocking {
        val base = sample()
        fun sib(index: Int, ep: Int, id: Int) = base.episode.copy(index = index, episode = ep, id = id, data = "d$ep")
        val withSiblings = base.copy(
            episode = base.episode.copy(index = 1),
            siblings = listOf(sib(0, 1, 11), sib(2, 3, 33)),
        )
        val next = WirePlaybackMapper.map(withSiblings).nextSibling
        assertEquals(3, next?.episode)
        assertEquals(33, next?.id)
        assertEquals(base.episode.parentId, next?.parentId)
        assertEquals(base.episode.season, next?.season)
        val last = base.copy(episode = base.episode.copy(index = 1), siblings = listOf(sib(0, 1, 11)))
        assertNull(WirePlaybackMapper.map(last).nextSibling)
        assertNull(WirePlaybackMapper.map(base.copy(siblings = null)).nextSibling)
    }
}
