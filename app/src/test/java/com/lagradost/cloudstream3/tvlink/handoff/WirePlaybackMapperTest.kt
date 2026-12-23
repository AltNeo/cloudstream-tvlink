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
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WirePlaybackMapperTest {
    private fun sample(): Handoff = Handoff(
        id = "handoff-1",
        leaseGen = 0,
        profile = ProfileBindingRef("phone-1", 2, 4, "0123456789abcdef0123456789abcdef"),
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
}
