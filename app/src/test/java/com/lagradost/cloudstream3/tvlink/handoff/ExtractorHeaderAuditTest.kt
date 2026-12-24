package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Survey-driven table of every header/referer shape emitted by library extractors. Each link goes
 * through real WireMapper -> Handoff wire encode/decode -> TV HandoffValidation/WirePlaybackMapper.
 */
class ExtractorHeaderAuditTest {
    private data class ExtractorPattern(
        val label: String,
        val url: String = "https://media.example/video.mp4",
        val type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        val quality: Int = 720,
        val source: String = "FixtureExtension",
        val name: String = "Fixture Link",
        val fieldReferer: String = "https://media.example/field",
        val headers: Map<String, String> = emptyMap(),
        val expectedReferer: String,
        val expectedHeaders: Map<String, String>,
    )

    private fun fixtureHeader() = DownloadObjects.DownloadHeaderCached(
        apiName = "PlaceholderProvider",
        url = "https://media.example/show",
        type = TvType.Movie,
        name = "Placeholder Show",
        poster = "https://media.example/poster.jpg",
        cacheTime = 1L,
        id = 2001,
    )

    private fun fixtureEpisode() = ResultEpisode(
        headerName = "Placeholder Show",
        name = "Placeholder Episode",
        poster = null,
        episode = 1,
        seasonIndex = null,
        season = null,
        data = "placeholder-episode-data",
        apiName = "PlaceholderProvider",
        id = 1001,
        index = 0,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.Movie,
        parentId = 2001,
        videoWatchState = VideoWatchState.None,
    )

    private fun handoff(mapped: MappedHandoff): Handoff = Handoff(
        id = UUID.randomUUID().toString().replace("-", ""),
        leaseGen = 1L,
        profile = ProfileBindingRef(2, 4, "0".repeat(32)),
        header = mapped.header,
        episode = mapped.episode,
        siblings = null,
        links = mapped.links,
        subs = mapped.subs,
        preferredLink = mapped.preferredLink,
        startPositionMs = 0L,
    )

    private fun withDefaultUa(vararg entries: Pair<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        entries.forEach { out[it.first] = it.second }
        if (out.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            out["User-Agent"] = USER_AGENT
        }
        return out
    }

    private fun patterns(): List<ExtractorPattern> {
        val mainUrl = "https://streamhls.to"
        val streamHlsHeaders = linkedMapOf(
            "Accept" to "*/*",
            "Connection" to "keep-alive",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Referer" to "$mainUrl/",
            "Origin" to "$mainUrl/",
            "User-Agent" to "PlaceholderUA/1.0",
        )
        val streamHlsExpected = linkedMapOf(
            "Accept" to "*/*",
            "Connection" to "keep-alive",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Origin" to "$mainUrl/",
            "User-Agent" to "PlaceholderUA/1.0",
        )
        val allObservedHeaders = linkedMapOf(
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.5",
            "Connection" to "keep-alive",
            "Content-Type" to "application/x-www-form-urlencoded",
            "Origin" to "https://media.example",
            "Pragma" to "no-cache",
            "Cache-Control" to "no-cache",
            "Priority" to "u=0, i",
            "Range" to "bytes=0-",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "cross-site",
            "Sec-Fetch-User" to "?1",
            "Sec-GPC" to "1",
            "Upgrade-Insecure-Requests" to "1",
            "User-Agent" to "PlaceholderUA/1.0",
            "watchsb" to "sbstream",
            "X-Website-Token" to "placeholder-wt",
            "X-Requested-With" to "XMLHttpRequest",
            "x-embed-parent" to "https://media.example",
            "Cookie" to "session=placeholder-cookie",
            "Authorization" to "Bearer placeholder-auth",
            "Proxy-Authorization" to "Basic placeholder-proxy",
            "Set-Cookie" to "sid=placeholder-set-cookie",
        )
        return listOf(
            ExtractorPattern(
                label = "streamhls_streamwish_referer_header_wins_mismatched_field",
                url = "https://media.example/index.m3u8",
                type = ExtractorLinkType.M3U8,
                fieldReferer = mainUrl,
                headers = streamHlsHeaders,
                expectedReferer = "$mainUrl/",
                expectedHeaders = streamHlsExpected,
            ),
            ExtractorPattern(
                label = "streamhls_with_cookie_authorization_forwarded",
                url = "https://media.example/index.m3u8",
                type = ExtractorLinkType.M3U8,
                fieldReferer = mainUrl,
                headers = LinkedHashMap(streamHlsHeaders).apply {
                    put("Cookie", "session=streamhls-cookie")
                    put("Authorization", "Bearer streamhls-token")
                },
                expectedReferer = "$mainUrl/",
                expectedHeaders = LinkedHashMap(streamHlsExpected).apply {
                    put("Cookie", "session=streamhls-cookie")
                    put("Authorization", "Bearer streamhls-token")
                },
            ),
            ExtractorPattern(
                label = "byse_uppercase_referer_header_wins_field",
                fieldReferer = "https://byse.sx/embed/placeholder",
                headers = mapOf("Referer" to "https://byse.sx"),
                expectedReferer = "https://byse.sx",
                expectedHeaders = withDefaultUa(),
            ),
            ExtractorPattern(
                label = "filemoon_referer_header_and_browser_headers",
                fieldReferer = "https://filemoon.to",
                headers = linkedMapOf(
                    "Referer" to "https://filemoon.to/e/placeholder",
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site",
                    "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64; rv:137.0) Gecko/20100101 Firefox/137.0",
                ),
                expectedReferer = "https://filemoon.to/e/placeholder",
                expectedHeaders = linkedMapOf(
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site",
                    "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64; rv:137.0) Gecko/20100101 Firefox/137.0",
                ),
            ),
            ExtractorPattern(
                label = "vk_referer_header_matches_field_with_ua",
                fieldReferer = "https://vkvideo.ru/",
                headers = linkedMapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:144.0) Gecko/20100101 Firefox/144.0",
                    "Accept" to "*/*",
                    "Accept-Language" to "en-US,en;q=0.5",
                    "Referer" to "https://vkvideo.ru/",
                ),
                expectedReferer = "https://vkvideo.ru/",
                expectedHeaders = linkedMapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:144.0) Gecko/20100101 Firefox/144.0",
                    "Accept" to "*/*",
                    "Accept-Language" to "en-US,en;q=0.5",
                ),
            ),
            ExtractorPattern(
                label = "streamsilk_origin_and_referer_header",
                fieldReferer = "https://streamsilk.example/",
                headers = linkedMapOf(
                    "Origin" to "https://streamsilk.example",
                    "Referer" to "https://streamsilk.example/",
                    "User-Agent" to "PlaceholderUA/1.0",
                ),
                expectedReferer = "https://streamsilk.example/",
                expectedHeaders = linkedMapOf(
                    "Origin" to "https://streamsilk.example",
                    "User-Agent" to "PlaceholderUA/1.0",
                ),
            ),
            ExtractorPattern(
                label = "zplayer_lowercase_referer_key_via_maxstream",
                url = "https://media.example/index.m3u8",
                fieldReferer = "https://maxstream.example",
                headers = mapOf("referer" to "https://maxstream.example"),
                expectedReferer = "https://maxstream.example",
                expectedHeaders = withDefaultUa(),
            ),
            ExtractorPattern(
                label = "voe_origin_header_with_field_referer",
                fieldReferer = "https://voe.example/",
                headers = mapOf("Origin" to "https://voe.example/"),
                expectedReferer = "https://voe.example/",
                expectedHeaders = withDefaultUa("Origin" to "https://voe.example/"),
            ),
            ExtractorPattern(
                label = "upstream_extractor_origin_only",
                fieldReferer = "https://upstream.example/",
                headers = mapOf("Origin" to "https://upstream.example"),
                expectedReferer = "https://upstream.example/",
                expectedHeaders = withDefaultUa("Origin" to "https://upstream.example"),
            ),
            ExtractorPattern(
                label = "gdriveplayer_range_header_with_field_referer",
                fieldReferer = "https://gdriveplayer.example",
                headers = mapOf("Range" to "bytes=0-"),
                expectedReferer = "https://gdriveplayer.example",
                expectedHeaders = withDefaultUa("Range" to "bytes=0-"),
            ),
            ExtractorPattern(
                label = "mailru_cookie_header_with_field_referer",
                fieldReferer = "https://mailru.example/video/placeholder",
                headers = mapOf("Cookie" to "video_key=placeholder-video-key"),
                expectedReferer = "https://mailru.example/video/placeholder",
                expectedHeaders = withDefaultUa("Cookie" to "video_key=placeholder-video-key"),
            ),
            ExtractorPattern(
                label = "gofile_cookie_header_without_field_referer",
                fieldReferer = "",
                headers = mapOf("Cookie" to "accountToken=placeholder-account-token"),
                expectedReferer = "",
                expectedHeaders = withDefaultUa("Cookie" to "accountToken=placeholder-account-token"),
            ),
            ExtractorPattern(
                label = "generic_response_headers_options_credentials_and_illegal_individual",
                url = "https://media.example/master.m3u8",
                type = ExtractorLinkType.M3U8,
                fieldReferer = "https://media.example/watch",
                headers = linkedMapOf(
                    "Content-Type" to "application/vnd.apple.mpegurl",
                    "Set-Cookie" to "sid=placeholder-response-cookie",
                    "Range" to "bytes=0-",
                    "X-Keep" to "keep-value",
                    "X-Bad" to "bad\r\nInjected: yes",
                    "X-Nul" to "bad\u0000value",
                    "Bad Name" to "value",
                    "X-Too-Long" to "v".repeat(4097),
                ),
                expectedReferer = "https://media.example/watch",
                expectedHeaders = withDefaultUa(
                    "Content-Type" to "application/vnd.apple.mpegurl",
                    "Set-Cookie" to "sid=placeholder-response-cookie",
                    "Range" to "bytes=0-",
                    "X-Keep" to "keep-value",
                ),
            ),
            ExtractorPattern(
                label = "all_observed_extractor_header_names",
                fieldReferer = "https://media.example/page",
                headers = allObservedHeaders,
                expectedReferer = "https://media.example/page",
                expectedHeaders = allObservedHeaders,
            ),
            ExtractorPattern(
                label = "case_duplicate_headers_keep_last_effective_winner",
                fieldReferer = "https://media.example/field",
                headers = linkedMapOf(
                    "User-Agent" to "PlaceholderFirstUA/1.0",
                    "user-agent" to "PlaceholderSecondUA/2.0",
                    "X-Test" to "one",
                    "x-test" to "two",
                    "Referer" to "https://media.example/first",
                    "referer" to "https://media.example/second",
                    "Origin" to "https://media.example/origin-one",
                    "origin" to "https://media.example/origin-two",
                ),
                expectedReferer = "https://media.example/second",
                expectedHeaders = linkedMapOf(
                    "user-agent" to "PlaceholderSecondUA/2.0",
                    "x-test" to "two",
                    "origin" to "https://media.example/origin-two",
                ),
            ),
            ExtractorPattern(
                label = "invalid_referer_header_dropped_and_field_fallback_kept",
                fieldReferer = "https://media.example/field-valid",
                headers = linkedMapOf(
                    "Referer" to "https://user:placeholder-pass@media.example/page",
                    "Origin" to "https://user:placeholder-pass@media.example/page",
                    "X-Keep" to "keep",
                ),
                expectedReferer = "https://media.example/field-valid",
                expectedHeaders = withDefaultUa("X-Keep" to "keep"),
            ),
            ExtractorPattern(
                label = "simple_field_only_referer_many_extractors",
                fieldReferer = "https://media.example/watch",
                headers = emptyMap(),
                expectedReferer = "https://media.example/watch",
                expectedHeaders = withDefaultUa(),
            ),
            ExtractorPattern(
                label = "no_referer_no_headers_many_extractors",
                fieldReferer = "",
                headers = emptyMap(),
                expectedReferer = "",
                expectedHeaders = withDefaultUa(),
            ),
            ExtractorPattern(
                label = "default_ua_preserved_casing_when_lowercase_header",
                fieldReferer = "https://media.example/watch",
                headers = mapOf("user-agent" to "PlaceholderLowerUA/1.0"),
                expectedReferer = "https://media.example/watch",
                expectedHeaders = mapOf("user-agent" to "PlaceholderLowerUA/1.0"),
            ),
        )
    }

    @Test
    fun extractor_header_and_referer_patterns_round_trip_through_mapper_wire_and_tv_validation() = runBlocking {
        for (pattern in patterns()) {
            val link = ExtractorLink(
                source = pattern.source,
                name = pattern.name,
                url = pattern.url,
                referer = pattern.fieldReferer,
                quality = pattern.quality,
                headers = pattern.headers,
                extractorData = null,
                type = pattern.type,
            )
            val mapped = WireMapper.map(
                header = fixtureHeader(),
                episode = fixtureEpisode(),
                links = listOf(link),
                capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            )
            assertTrue("${pattern.label}: link must survive", mapped.links.size == 1)
            assertTrue("${pattern.label}: no refusals", mapped.droppedRules.isEmpty())
            assertFalse("${pattern.label}: no overflow", mapped.hasOverflow)

            val encoded = WireCodec.encode(WireCodec.handoffEnvelope(handoff(mapped), 1L))
            val decoded = WireCodec.decode(encoded) as WireMessage.Known
            val handoff = decoded.payload as Handoff
            HandoffValidation.validateHandoff(handoff)
            val tv = WirePlaybackMapper.map(handoff)
            val wireLink = handoff.links.single() as WireLink.Direct
            val tvLink = tv.links.single()

            assertEquals("${pattern.label}: wire url", pattern.url.replace(" ", "%20"), wireLink.url)
            assertEquals("${pattern.label}: tv url", wireLink.url, tvLink.url)
            assertEquals("${pattern.label}: wire referer", pattern.expectedReferer, wireLink.referer)
            assertEquals("${pattern.label}: tv referer", pattern.expectedReferer, tvLink.referer)
            assertEquals("${pattern.label}: wire headers", pattern.expectedHeaders, wireLink.headers)
            assertEquals("${pattern.label}: tv headers", pattern.expectedHeaders, tvLink.headers)
            assertEquals("${pattern.label}: wire type", pattern.type, tvLink.type)
            assertEquals("${pattern.label}: wire quality", pattern.quality, wireLink.quality)
            assertEquals("${pattern.label}: tv quality", pattern.quality, tvLink.quality)
            assertEquals("${pattern.label}: wire name", pattern.name, wireLink.name)
            assertEquals("${pattern.label}: tv name", pattern.name, tvLink.name)
            assertEquals("${pattern.label}: wire source", pattern.source, wireLink.source)
            assertEquals("${pattern.label}: tv source", pattern.source, tvLink.source)
            val headerSecrets = pattern.headers
                .filterKeys { !it.equals("referer", ignoreCase = true) && !it.equals("origin", ignoreCase = true) }
                .values.filter { it.contains("placeholder") }
            headerSecrets.forEach { secret ->
                assertFalse(
                    "${pattern.label}: header value leaked in direct link toString",
                    wireLink.toString().contains(secret),
                )
                assertFalse(
                    "${pattern.label}: header value leaked in tv link toString",
                    tvLink.toString().contains(secret),
                )
            }
            assertFalse(
                "${pattern.label}: CRLF/control never reaches TV headers",
                tvLink.headers.values.any { value -> value.any { it < ' ' || it > '~' } },
            )
        }
    }

    @Test
    fun subtitles_and_audio_forward_credentials_and_sanitize_headers_through_wire_tv() = runBlocking {
        val audio = newAudioFile("https://media.example/audio.m4a") {
            headers = linkedMapOf(
                "Cookie" to "audio=placeholder-audio-cookie",
                "Authorization" to "Bearer placeholder-audio-auth",
                "Referer" to "https://media.example/embed",
                "X-Audio" to "keep-audio",
                "X-Bad" to "bad\r\nInjected: yes",
            )
        }
        val link = ExtractorLink(
            source = "FixtureExtension",
            name = "Fixture Link",
            url = "https://media.example/video.mp4",
            referer = "https://media.example/watch",
            quality = 720,
            headers = mapOf("Cookie" to "video=placeholder-video-cookie"),
            type = ExtractorLinkType.VIDEO,
            audioTracks = listOf(audio),
        )
        val subtitle = SubtitleData(
            originalName = "English",
            nameSuffix = "EN",
            url = "https://media.example/subs/en.vtt",
            origin = SubtitleOrigin.URL,
            mimeType = "text/vtt",
            headers = linkedMapOf(
                "Cookie" to "sub=placeholder-sub-cookie",
                "Authorization" to "Bearer placeholder-sub-auth",
                "Referer" to "https://media.example/embed",
                "Origin" to "https://media.example",
                "X-Sub" to "keep-sub",
                "X-Bad" to "bad\u0000value",
            ),
            languageCode = "en",
        )
        val mapped = WireMapper.map(
            header = fixtureHeader(),
            episode = fixtureEpisode(),
            links = listOf(link),
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            subtitles = listOf(subtitle),
        )
        assertEquals(0, mapped.droppedAudio)
        assertEquals(0, mapped.droppedSubs)
        assertEquals(0, mapped.droppedResourceCount)
        val handoff = handoff(mapped)
        val decoded = WireCodec.decode(
            WireCodec.encode(WireCodec.handoffEnvelope(handoff, 1L)),
        ) as WireMessage.Known
        val payload = decoded.payload as Handoff
        HandoffValidation.validateHandoff(payload)
        val tv = WirePlaybackMapper.map(payload)
        val wireLink = payload.links.single() as WireLink.Direct
        val wireAudio = wireLink.audio.single()
        val wireSub = payload.subs.single()
        val expectedAudio = linkedMapOf(
            "Cookie" to "audio=placeholder-audio-cookie",
            "Authorization" to "Bearer placeholder-audio-auth",
            "Referer" to "https://media.example/embed",
            "X-Audio" to "keep-audio",
            "User-Agent" to USER_AGENT,
        )
        val expectedSub = linkedMapOf(
            "Cookie" to "sub=placeholder-sub-cookie",
            "Authorization" to "Bearer placeholder-sub-auth",
            "Referer" to "https://media.example/embed",
            "Origin" to "https://media.example",
            "X-Sub" to "keep-sub",
            "User-Agent" to USER_AGENT,
        )
        assertEquals(
            mapOf("Cookie" to "video=placeholder-video-cookie", "User-Agent" to USER_AGENT),
            wireLink.headers,
        )
        assertEquals(expectedAudio, wireAudio.headers)
        assertEquals(expectedAudio, tv.links.single().audioTracks.single().headers)
        assertEquals(expectedSub, wireSub.headers)
        assertEquals(expectedSub, tv.subtitles.single().headers)
        assertFalse(wireSub.toString().contains("placeholder"))
        assertFalse(wireAudio.toString().contains("placeholder"))
    }

    @Test
    fun refusal_rule_codes_are_exact_and_no_header_values_leak_to_logs_or_toString() = runBlocking {
        val secrets = listOf(
            "placeholder-cookie-secret",
            "placeholder-auth-secret",
            "placeholder-header-secret",
            "media.example/private-marker",
        )
        val refused = listOf(
            newDrmExtractorLink(
                source = "DrmSource",
                name = "DRM",
                url = "https://media.example/drm.mpd",
                type = ExtractorLinkType.DASH,
                uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
            ) { headers = mapOf("Cookie" to "session=placeholder-cookie-secret") },
            ExtractorLink(
                "LocalSource", "Local", "http://localhost/private-marker.mp4", "", 720,
                mapOf("Authorization" to "Bearer placeholder-auth-secret"), null, ExtractorLinkType.VIDEO,
            ),
            ExtractorLink(
                "FtpSource", "FTP", "ftp://media.example/private-marker.mp4", "", 720,
                mapOf("X-Secret" to "placeholder-header-secret"), null, ExtractorLinkType.VIDEO,
            ),
            ExtractorLink(
                "BadSource", "Bad", "https://media.example/private-marker.mp4\r\nX: y", "", 720,
                emptyMap(), null, ExtractorLinkType.VIDEO,
            ),
        )
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        System.setOut(PrintStream(out))
        System.setErr(PrintStream(err))
        val mapped: MappedHandoff
        val encoded: String
        try {
            mapped = WireMapper.map(
                header = fixtureHeader(),
                episode = fixtureEpisode(),
                links = refused,
                capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            )
            encoded = WireCodec.encode(WireCodec.handoffEnvelope(handoff(mapped), 1L))
            val decoded = WireCodec.decode(encoded) as WireMessage.Known
            HandoffValidation.validateHandoff(decoded.payload as Handoff)
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
        }
        val logs = out.toByteArray().decodeToString() + err.toByteArray().decodeToString()
        assertEquals("", logs)
        assertTrue(mapped.links.isEmpty())
        assertEquals(4, mapped.droppedResourceCount)
        assertEquals(
            mapOf(
                HandoffDropRule.DRM to 1,
                HandoffDropRule.URL_NON_HTTP to 1,
                HandoffDropRule.URL_LOCAL to 1,
                HandoffDropRule.URL_INVALID to 1,
            ),
            mapped.droppedRules,
        )
        val diagnostics = listOf(
            mapped.toString(),
            mapped.droppedBySource.toString(),
            mapped.overflow.toString(),
            mapped.header.toString(),
            mapped.episode.toString(),
            encoded,
        ).joinToString("\n")
        secrets.forEach { secret ->
            assertFalse("secret leaked: $secret", diagnostics.contains(secret))
        }
        assertTrue(mapped.toString().contains("DRM=1"))
        assertTrue(mapped.toString().contains("URL_LOCAL=1"))
    }

    private fun captureLogs(block: () -> Unit): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        return try {
            System.setOut(PrintStream(out))
            System.setErr(PrintStream(err))
            block()
            out.toByteArray().decodeToString() + err.toByteArray().decodeToString()
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
        }
    }
}
