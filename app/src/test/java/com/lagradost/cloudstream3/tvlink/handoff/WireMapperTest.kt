package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PlayListItem
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireMapperTest {
    private fun lookup(vararg entries: Pair<String, ProviderCapabilities>): ProviderCapabilityLookup {
        val bySource = entries.toMap()
        return ProviderCapabilityLookup { source -> bySource[source] ?: ProviderCapabilities() }
    }

    private fun header(
        type: TvType = TvType.TvSeries,
        id: Int = 2001,
        apiName: String = "PlaceholderProvider",
        name: String = "Placeholder Show",
        url: String = "https://media.example/show",
        poster: String? = "https://media.example/poster.jpg",
    ): DownloadObjects.DownloadHeaderCached = DownloadObjects.DownloadHeaderCached(
        apiName = apiName,
        url = url,
        type = type,
        name = name,
        poster = poster,
        cacheTime = 123L,
        id = id,
    )

    private fun episode(
        id: Int = 6001,
        parentId: Int = 2001,
        tvType: TvType = TvType.TvSeries,
        index: Int = 1,
        episodeNumber: Int = 2,
        position: Long = 12_345L,
        duration: Long = 67_890L,
    ): ResultEpisode = ResultEpisode(
        headerName = "Placeholder Show",
        name = "Placeholder Episode",
        poster = "https://media.example/poster-episode.jpg",
        episode = episodeNumber,
        seasonIndex = 0,
        season = 1,
        data = "https://media.example/episode/data",
        apiName = "PlaceholderProvider",
        id = id,
        index = index,
        position = position,
        duration = duration,
        score = null,
        description = null,
        isFiller = true,
        tvType = tvType,
        parentId = parentId,
        videoWatchState = VideoWatchState.Watched,
        totalEpisodeIndex = 12,
        airDate = 1_700_000_000_000L,
        runTime = 24,
    )

    @Suppress("DEPRECATION")
    private fun directLink(
        source: String = "PlaceholderSource",
        name: String = "Placeholder Direct",
        url: String = "https://media.example/video.mp4",
        type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        referer: String = "https://media.example/watch",
        quality: Int = 720,
        headers: Map<String, String> = emptyMap(),
        extractorData: String? = null,
        audioTracks: List<AudioFile> = emptyList(),
    ): ExtractorLink = ExtractorLink(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        headers = headers,
        extractorData = extractorData,
        type = type,
        audioTracks = audioTracks,
    )

    @Suppress("DEPRECATION")
    private fun playlistLink(source: String): ExtractorLink = ExtractorLinkPlayList(
        source = source,
        name = "Placeholder Playlist",
        playlist = listOf(PlayListItem("https://media.example/part.mp4", 1_000_000L)),
        referer = "https://media.example/watch",
        quality = 720,
        headers = emptyMap(),
        extractorData = null,
        type = ExtractorLinkType.VIDEO,
    )

    private fun drmLink(source: String): ExtractorLink = runBlocking {
        newDrmExtractorLink(
            source = source,
            name = "Placeholder DRM",
            url = "https://media.example/drm.mpd",
            type = ExtractorLinkType.DASH,
            uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
        )
    }

    private fun audio(url: String, headers: Map<String, String> = emptyMap()): AudioFile =
        runBlocking {
            newAudioFile(url) { this.headers = headers }
        }

    private fun subtitle(
        url: String,
        originalName: String = "English",
        nameSuffix: String = "EN",
        headers: Map<String, String> = mapOf(
            "User-Agent" to "PlaceholderUA/1.0",
            "X-Sub" to "keep-sub-header",
        ),
        languageCode: String? = "en",
        origin: SubtitleOrigin = SubtitleOrigin.URL,
        mimeType: String = "text/vtt",
    ): SubtitleData = SubtitleData(
        originalName = originalName,
        nameSuffix = nameSuffix,
        url = url,
        origin = origin,
        mimeType = mimeType,
        headers = headers,
        languageCode = languageCode,
    )

    @Test
    fun mapper_maps_direct_m3u8_dash_and_url_subs_with_headers() {
        val linkHeaders = linkedMapOf(
            "User-Agent" to "PlaceholderUA/1.0",
            "X-Custom" to "keep-header",
        )
        val audioHeaders = linkedMapOf(
            "User-Agent" to "PlaceholderAudioUA/1.0",
            "X-Audio" to "keep-audio-header",
        )
        val video = directLink(
            name = "Direct",
            url = "https://media.example/video.mp4",
            type = ExtractorLinkType.VIDEO,
            quality = 1080,
            headers = linkHeaders,
            audioTracks = listOf(audio("https://media.example/audio.m4a", audioHeaders)),
        )
        val hls = directLink(
            name = "HLS",
            url = "https://media.example/index.m3u8",
            type = ExtractorLinkType.M3U8,
            headers = mapOf("User-Agent" to "PlaceholderUA/2.0"),
        )
        val dash = directLink(
            name = "DASH",
            url = "https://media.example/manifest.mpd",
            type = ExtractorLinkType.DASH,
            headers = mapOf("User-Agent" to "PlaceholderUA/3.0"),
            referer = "",
        )
        val urlSub = subtitle("https://media.example/subs/en.vtt")
        val embeddedSub = subtitle(
            "embedded-placeholder-id",
            origin = SubtitleOrigin.EMBEDDED_IN_VIDEO,
        )
        val downloadedSub = subtitle(
            "file:///placeholder/downloaded.vtt",
            origin = SubtitleOrigin.DOWNLOADED_FILE,
        )

        val mapped = WireMapper.map(
            header = header(),
            episode = episode(),
            links = listOf(video, hls, dash),
            capabilities = lookup(),
            subtitles = listOf(urlSub, embeddedSub, downloadedSub),
        )

        assertEquals(3, mapped.links.size)
        assertEquals(
            listOf(WireLinkType.VIDEO, WireLinkType.M3U8, WireLinkType.DASH),
            mapped.links.map { it.type },
        )
        assertEquals(
            listOf(
                "https://media.example/video.mp4",
                "https://media.example/index.m3u8",
                "https://media.example/manifest.mpd",
            ),
            mapped.links.map { it.url },
        )
        assertEquals(listOf(1080, 720, 720), mapped.links.map { it.quality })
        assertEquals(linkHeaders, mapped.links[0].headers)
        assertEquals("https://media.example/watch", mapped.links[0].referer)
        assertEquals(mapOf("User-Agent" to "PlaceholderUA/2.0"), mapped.links[1].headers)
        assertEquals(mapOf("User-Agent" to "PlaceholderUA/3.0"), mapped.links[2].headers)
        assertEquals("", mapped.links[2].referer)

        val mappedAudio = mapped.links[0].audio.single()
        assertEquals("https://media.example/audio.m4a", mappedAudio.url)
        assertEquals(audioHeaders, mappedAudio.headers)

        assertEquals(1, mapped.subs.size)
        val mappedSub = mapped.subs.single()
        assertEquals("https://media.example/subs/en.vtt", mappedSub.url)
        assertEquals("English", mappedSub.originalName)
        assertEquals("EN", mappedSub.nameSuffix)
        assertEquals("text/vtt", mappedSub.mimeType)
        assertEquals("en", mappedSub.languageCode)
        assertEquals(urlSub.headers, mappedSub.headers)

        assertEquals(0, mapped.preferredLink)
        assertEquals(0, mapped.droppedResourceCount)
        assertEquals(0, mapped.droppedSubs)
        assertEquals(0, mapped.droppedAudio)
        assertFalse(mapped.hasOverflow)
        assertTrue(mapped.droppedBySource.isEmpty())
    }

    @Test
    fun mapper_drops_only_credential_subtitles_and_sets_preferred_index() {
        val healthyFirst = directLink(
            name = "Healthy First",
            url = "https://media.example/first.mp4",
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
        )
        val credentialLink = directLink(
            source = "CredentialSource",
            url = "https://media.example/credential.mp4",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Authorization" to "Bearer placeholder-auth-secret",
            ),
        )
        val healthyPreferred = directLink(
            name = "Healthy Preferred",
            url = "https://media.example/preferred.m3u8",
            type = ExtractorLinkType.M3U8,
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
        )
        val healthySub = subtitle("https://media.example/subs/healthy.vtt")
        val credentialSub = subtitle(
            "https://media.example/subs/credential.vtt",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Cookie" to "session=placeholder-sub-cookie",
            ),
        )

        val mapped = WireMapper.map(
            header = header(),
            episode = episode(),
            links = listOf(healthyFirst, credentialLink, healthyPreferred),
            capabilities = lookup(),
            subtitles = listOf(healthySub, credentialSub),
            preferredLink = 2,
        )

        assertEquals(
            listOf("https://media.example/first.mp4", "https://media.example/preferred.m3u8"),
            mapped.links.map { it.url },
        )
        assertEquals(listOf("Healthy First", "Healthy Preferred"), mapped.links.map { it.name })
        assertEquals(1, mapped.preferredLink)
        assertEquals(1, mapped.subs.size)
        assertEquals("https://media.example/subs/healthy.vtt", mapped.subs.single().url)
        assertEquals(1, mapped.droppedSubs)
        assertEquals(1, mapped.droppedResourceCount)
        assertEquals(
            mapOf("CredentialSource" to WireMapperDropCounts(credential = 1)),
            mapped.droppedBySource,
        )
        assertFalse(mapped.hasOverflow)

        // Selecting the dropped link falls back to the first surviving link.
        val fallback = WireMapper.map(
            header = header(),
            episode = episode(),
            links = listOf(healthyFirst, credentialLink, healthyPreferred),
            capabilities = lookup(),
            preferredLink = 1,
        )
        assertEquals(0, fallback.preferredLink)
    }

    @Test
    fun mapper_round_trips_movie_and_episode_metadata() {
        val movieHeader = header(
            type = TvType.Movie,
            id = 9001,
            name = "Placeholder Movie",
            url = "https://media.example/movie",
            poster = "https://media.example/movie-poster.jpg",
        )
        val movieEpisode = episode(
            id = 9001,
            parentId = 9001,
            tvType = TvType.Movie,
            index = 0,
            episodeNumber = 0,
            position = 0L,
            duration = 0L,
        ).copy(
            headerName = "Placeholder Movie",
            name = "Placeholder Movie",
            data = "placeholder-movie-data",
            videoWatchState = VideoWatchState.None,
        )
        val movie = WireMapper.map(
            header = movieHeader,
            episode = movieEpisode,
            links = listOf(directLink()),
            capabilities = lookup(),
        )
        assertEquals(9001, movie.header.id)
        assertEquals(9001, movie.episode.id)
        assertEquals(9001, movie.episode.parentId)
        assertEquals(WireMediaType.Movie, movie.header.type)
        assertEquals(WireMediaType.Movie, movie.episode.tvType)
        assertEquals("Placeholder Movie", movie.header.name)
        assertEquals("https://media.example/movie", movie.header.url)
        assertEquals("https://media.example/movie-poster.jpg", movie.header.poster)
        assertEquals("placeholder-movie-data", movie.episode.data)
        assertEquals(WireWatchState.None, movie.episode.videoWatchState)

        val showHeader = header()
        val showEpisode = episode()
        val show = WireMapper.map(
            header = showHeader,
            episode = showEpisode,
            links = listOf(directLink()),
            capabilities = lookup(),
        )
        assertEquals(showHeader.apiName, show.header.apiName)
        assertEquals(showHeader.url, show.header.url)
        assertEquals(showHeader.name, show.header.name)
        assertEquals(showHeader.poster, show.header.poster)
        assertEquals(showHeader.id, show.header.id)
        assertEquals(WireMediaType.TvSeries, show.header.type)

        val mappedEpisode = show.episode
        assertEquals(showEpisode.headerName, mappedEpisode.headerName)
        assertEquals(showEpisode.name, mappedEpisode.name)
        assertEquals(showEpisode.poster, mappedEpisode.poster)
        assertEquals(showEpisode.episode, mappedEpisode.episode)
        assertEquals(showEpisode.seasonIndex, mappedEpisode.seasonIndex)
        assertEquals(showEpisode.season, mappedEpisode.season)
        assertEquals(showEpisode.data, mappedEpisode.data)
        assertEquals(showEpisode.apiName, mappedEpisode.apiName)
        assertEquals(showEpisode.id, mappedEpisode.id)
        assertEquals(showEpisode.index, mappedEpisode.index)
        assertEquals(showEpisode.position, mappedEpisode.position)
        assertEquals(showEpisode.duration, mappedEpisode.duration)
        assertEquals(showEpisode.isFiller, mappedEpisode.isFiller)
        assertEquals(WireMediaType.TvSeries, mappedEpisode.tvType)
        assertEquals(showEpisode.parentId, mappedEpisode.parentId)
        assertEquals(WireWatchState.Watched, mappedEpisode.videoWatchState)
        assertEquals(showEpisode.totalEpisodeIndex, mappedEpisode.totalEpisodeIndex)
        assertEquals(showEpisode.airDate, mappedEpisode.airDate)
        assertEquals(showEpisode.runTime, mappedEpisode.runTime)
        assertEquals(0, show.droppedResourceCount)
        assertFalse(show.hasOverflow)
    }

    @Test
    fun mapper_mixed_credentials_keep_healthy_and_report_source_counts() {
        val healthyWithMixedAudio = directLink(
            source = "MixedSource",
            name = "Mixed Healthy",
            url = "https://media.example/mixed.mp4",
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
            audioTracks = listOf(
                audio(
                    "https://media.example/audio-ok.m4a",
                    mapOf("User-Agent" to "PlaceholderAudioUA/1.0", "X-Audio" to "keep"),
                ),
                audio(
                    "https://media.example/audio-cookie.m4a",
                    mapOf("Cookie" to "session=placeholder-audio-cookie"),
                ),
            ),
        )
        val credentialLink = directLink(
            source = "CookieSource",
            url = "https://media.example/cookie.mp4",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Cookie" to "session=placeholder-cookie-secret",
            ),
        )
        val interceptorLink = directLink(
            source = "InterceptorSource",
            url = "https://media.example/interceptor.mp4",
        )
        val localLink = directLink(
            source = "LocalSource",
            url = "http://localhost/private.mp4",
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
        )
        val conflictRefererLink = directLink(
            source = "ConflictSource",
            url = "https://media.example/conflict.mp4",
            referer = "https://media.example/watch/field",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Referer" to "https://media.example/watch/header",
            ),
        )
        val headerRefererOnly = directLink(
            source = "HeaderRefererSource",
            name = "Header Referer",
            url = "https://media.example/header-referer.mp4",
            referer = "",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Referer" to "https://media.example/watch/header-only",
                "X-Keep" to "keep-value",
            ),
        )
        val drm = drmLink("DrmSource")
        val playlist = playlistLink("PlaylistSource")
        val torrent = directLink(
            source = "TorrentSource",
            url = "https://media.example/archive.torrent",
            type = ExtractorLinkType.TORRENT,
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
        )
        val capabilityLookup = lookup(
            "InterceptorSource" to ProviderCapabilities(overridesVideoInterceptor = true),
        )

        val (mapped, logs) = captureLogs {
            WireMapper.map(
                header = header(),
                episode = episode(),
                links = listOf(
                    healthyWithMixedAudio,
                    credentialLink,
                    interceptorLink,
                    localLink,
                    conflictRefererLink,
                    headerRefererOnly,
                    drm,
                    playlist,
                    torrent,
                ),
                capabilities = capabilityLookup,
                subtitles = listOf(
                    subtitle("https://media.example/subs/ok.vtt"),
                    subtitle(
                        "https://media.example/subs/bad-cookie.vtt",
                        headers = mapOf(
                            "User-Agent" to "PlaceholderUA/1.0",
                            "Authorization" to "Bearer placeholder-sub-secret",
                        ),
                    ),
                ),
                preferredLink = 5,
            )
        }

        assertEquals("", logs)
        assertEquals(
            listOf("https://media.example/mixed.mp4", "https://media.example/header-referer.mp4"),
            mapped.links.map { it.url },
        )
        val mixed = mapped.links[0]
        assertEquals(1, mixed.audio.size)
        assertEquals("https://media.example/audio-ok.m4a", mixed.audio.single().url)
        assertEquals(
            mapOf("User-Agent" to "PlaceholderAudioUA/1.0", "X-Audio" to "keep"),
            mixed.audio.single().headers,
        )
        val headerRef = mapped.links[1]
        assertEquals("https://media.example/watch/header-only", headerRef.referer)
        assertEquals(
            mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Referer" to "https://media.example/watch/header-only",
                "X-Keep" to "keep-value",
            ),
            headerRef.headers,
        )
        assertEquals(1, mapped.preferredLink)

        assertEquals(1, mapped.droppedSubs)
        assertEquals(1, mapped.subs.size)
        assertEquals(1, mapped.droppedAudio)
        assertFalse(mapped.hasOverflow)
        assertEquals(
            mapOf(
                "MixedSource" to WireMapperDropCounts(credential = 1),
                "CookieSource" to WireMapperDropCounts(credential = 1),
                "InterceptorSource" to WireMapperDropCounts(requiresPhone = 1),
                "LocalSource" to WireMapperDropCounts(requiresPhone = 1),
                "ConflictSource" to WireMapperDropCounts(requiresPhone = 1),
                "DrmSource" to WireMapperDropCounts(unsupported = 1),
                "PlaylistSource" to WireMapperDropCounts(unsupported = 1),
                "TorrentSource" to WireMapperDropCounts(unsupported = 1),
            ),
            mapped.droppedBySource,
        )
        assertEquals(8, mapped.droppedResourceCount)
    }

    @Test
    fun mapper_clamps_negative_metadata_and_drops_duplicate_headers() {
        val negativeEpisode = episode().copy(
            name = "",
            episode = -3,
            seasonIndex = -1,
            season = -2,
            index = -4,
            position = -5L,
            duration = -6L,
            totalEpisodeIndex = -7,
            airDate = -8L,
            runTime = -9,
        )
        val duplicateHeaderLink = directLink(
            source = "DuplicateSource",
            url = "https://media.example/duplicate.mp4",
            headers = linkedMapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "X-Test" to "one",
                "x-test" to "two",
            ),
        )
        val healthy = directLink(
            source = "HealthySource",
            name = "Healthy",
            url = "https://media.example/healthy.mp4",
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
        )
        val duplicateSub = subtitle(
            "https://media.example/subs/duplicate.vtt",
            headers = linkedMapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "X-Dup" to "one",
                "x-dup" to "two",
            ),
        )
        val healthySub = subtitle("https://media.example/subs/ok.vtt")

        val mapped = WireMapper.map(
            header = header(),
            episode = negativeEpisode,
            links = listOf(duplicateHeaderLink, healthy),
            capabilities = lookup(),
            subtitles = listOf(duplicateSub, healthySub),
        )

        assertNull(mapped.episode.name)
        assertEquals(0, mapped.episode.episode)
        assertNull(mapped.episode.seasonIndex)
        assertNull(mapped.episode.season)
        assertEquals(0, mapped.episode.index)
        assertEquals(0L, mapped.episode.position)
        assertEquals(0L, mapped.episode.duration)
        assertNull(mapped.episode.totalEpisodeIndex)
        assertNull(mapped.episode.airDate)
        assertNull(mapped.episode.runTime)
        assertFalse(mapped.hasOverflow)

        assertEquals(listOf("https://media.example/healthy.mp4"), mapped.links.map { it.url })
        assertEquals(1, mapped.subs.size)
        assertEquals("https://media.example/subs/ok.vtt", mapped.subs.single().url)
        assertEquals(1, mapped.droppedSubs)
        assertEquals(
            mapOf("DuplicateSource" to WireMapperDropCounts(requiresPhone = 1)),
            mapped.droppedBySource,
        )
    }

    @Test
    fun mapper_enforces_bounds_and_redacts_to_string_and_output() {
        val tokenUrl = "https://media.example/private-path?token=placeholder-secret-token"
        val secretHeader = "placeholder-header-secret"
        val overflowAudioLink = directLink(
            source = "AudioSource",
            name = "Many Audio",
            url = "https://media.example/many-audio.mp4",
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
            audioTracks = (0 until 17).map { index ->
                audio(
                    "https://media.example/audio-$index.m4a",
                    mapOf("User-Agent" to "PlaceholderAudioUA/1.0", "X-Audio" to "keep-$index"),
                )
            },
        )
        val healthyLinks = (0 until 65).map { index ->
            directLink(
                source = if (index % 2 == 0) "SourceA" else "SourceB",
                name = "Link $index",
                url = if (index == 0) tokenUrl else "https://media.example/link-$index.mp4",
                headers = linkedMapOf(
                    "User-Agent" to "PlaceholderUA/1.0",
                    "X-Custom" to "$secretHeader-$index",
                ),
            )
        }
        val overflowingSubs = (0 until 66).map { index ->
            subtitle(
                "https://media.example/subs/sub-$index.vtt",
                originalName = "Subtitle $index",
                nameSuffix = "S$index",
            )
        }

        val (mapped, logs) = captureLogs {
            WireMapper.map(
                header = header(),
                episode = episode(),
                links = listOf(overflowAudioLink) + healthyLinks,
                capabilities = lookup(),
                subtitles = overflowingSubs,
            )
        }

        assertEquals("", logs)
        assertEquals(64, mapped.links.size)
        assertEquals(64, mapped.subs.size)
        assertEquals(16, mapped.links.first().audio.size)
        assertEquals(1, mapped.droppedAudio)
        assertEquals(2, mapped.droppedSubs)
        assertEquals(WireMapperOverflow(links = 2, subs = 2, audio = 1), mapped.overflow)
        assertTrue(mapped.hasOverflow)
        assertEquals(3, mapped.droppedResourceCount)
        assertEquals(
            mapOf(
                "AudioSource" to WireMapperDropCounts(requiresPhone = 1),
                "SourceA" to WireMapperDropCounts(requiresPhone = 1),
                "SourceB" to WireMapperDropCounts(requiresPhone = 1),
            ),
            mapped.droppedBySource,
        )

        val rendered = listOf(
            mapped.toString(),
            mapped.overflow.toString(),
            mapped.droppedBySource.values.joinToString { it.toString() },
            mapped.header.toString(),
            mapped.episode.toString(),
            mapped.links.first().toString(),
            mapped.links[1].toString(),
            mapped.subs.first().toString(),
        ).joinToString("\n")
        listOf(
            tokenUrl,
            "placeholder-secret-token",
            "placeholder-header-secret",
            "media.example",
            "SourceA",
            "SourceB",
            "X-Custom",
            "User-Agent",
        ).forEach { forbidden ->
            assertFalse("leaked $forbidden", rendered.contains(forbidden))
        }
        assertTrue(mapped.toString().contains("linkCount=64"))
        assertTrue(mapped.toString().contains("droppedResources=3"))
    }

    private fun <T> captureLogs(block: () -> T): Pair<T, String> {
        val capturedOut = ByteArrayOutputStream()
        val capturedErr = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        return try {
            System.setOut(PrintStream(capturedOut))
            System.setErr(PrintStream(capturedErr))
            block() to (capturedOut.toByteArray() + capturedErr.toByteArray()).decodeToString()
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }
}
