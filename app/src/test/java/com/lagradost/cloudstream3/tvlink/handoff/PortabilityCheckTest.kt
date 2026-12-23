package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PlayListItem
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PortabilityCheckTest {
    private fun lookup(
        vararg entries: Pair<String, ProviderCapabilities>,
    ): ProviderCapabilityLookup {
        val bySource = entries.toMap()
        return ProviderCapabilityLookup { source ->
            bySource[source] ?: ProviderCapabilities()
        }
    }

    @Suppress("DEPRECATION")
    private fun directLink(
        source: String = "PlainProvider",
        name: String = "Placeholder direct",
        url: String = "https://media.example/video.mp4",
        type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        referer: String = "https://media.example/watch",
        headers: Map<String, String> = emptyMap(),
        extractorData: String? = null,
    ): ExtractorLink = ExtractorLink(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = 720,
        headers = headers,
        extractorData = extractorData,
        type = type,
    )

    private fun drmLink(url: String = "https://media.example/drm.mpd"): ExtractorLink = runBlocking {
        newDrmExtractorLink(
            source = "PlainProvider",
            name = "Placeholder DRM",
            url = url,
            type = ExtractorLinkType.DASH,
            uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
        )
    }

    private fun playlistLink(): ExtractorLink = ExtractorLinkPlayList(
        source = "PlainProvider",
        name = "Placeholder playlist",
        playlist = listOf(PlayListItem("https://media.example/part-1.mp4", 1_000_000L)),
        referer = "https://media.example/watch",
        quality = 720,
        headers = emptyMap(),
        extractorData = null,
        type = ExtractorLinkType.VIDEO,
    )

    @Test
    fun portability_requires_phone_for_interceptor_verifier_and_local_urls() {
        val lookup = lookup(
            "InterceptorProvider" to ProviderCapabilities(overridesVideoInterceptor = true),
            "VerifierProvider" to ProviderCapabilities(overridesExtractorVerifier = true),
        )

        val interceptor = directLink(
            source = "InterceptorProvider",
            url = "https://media.example/interceptor.mp4",
        )
        assertEquals(
            PortabilityDecision.RequiresPhone,
            PortabilityCheck.classify(interceptor, lookup),
        )

        val verifierWithData = directLink(
            source = "VerifierProvider",
            url = "https://media.example/verifier.mp4",
            extractorData = "placeholder-extractor-data",
        )
        assertEquals(
            PortabilityDecision.RequiresPhone,
            PortabilityCheck.classify(verifierWithData, lookup),
        )

        val verifierWithoutData = directLink(
            source = "VerifierProvider",
            url = "https://media.example/verifier-plain.mp4",
            extractorData = null,
        )
        assertEquals(
            PortabilityDecision.Sendable,
            PortabilityCheck.classify(verifierWithoutData, lookup),
        )

        val localOrNonHttpUrls = listOf(
            "content://media.example/video.mp4",
            "file:///placeholder/video.mp4",
            "http://localhost/video.mp4",
            "https://sub.localhost/video.mp4",
            "ftp://media.example/video.mp4",
            "rtmp://media.example/live",
            "media.example/video.mp4",
        )
        for (url in localOrNonHttpUrls) {
            val link = directLink(url = url)
            assertEquals(
                url,
                PortabilityDecision.RequiresPhone,
                PortabilityCheck.classify(link, lookup),
            )
        }

        val sendableUrls = listOf(
            "https://media.example/video.mp4" to ExtractorLinkType.VIDEO,
            "http://192.0.2.10/video.mp4" to ExtractorLinkType.VIDEO,
            "https://media.example/index.m3u8" to ExtractorLinkType.M3U8,
            "https://media.example/manifest.mpd" to ExtractorLinkType.DASH,
        )
        for ((url, type) in sendableUrls) {
            val link = directLink(url = url, type = type)
            assertEquals(
                url,
                PortabilityDecision.Sendable,
                PortabilityCheck.classify(link, lookup),
            )
        }
    }

    @Test
    fun portability_drops_drm_playlist_torrent_and_credentials() {
        val lookup = lookup()
        val validVideo = directLink(
            url = "https://media.example/video.mp4",
            referer = "https://media.example/watch",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "X-Custom" to "keep-me",
            ),
        )
        val validM3u8 = directLink(
            url = "https://media.example/index.m3u8",
            type = ExtractorLinkType.M3U8,
            referer = "https://media.example/watch",
        )
        val validDash = directLink(
            url = "https://media.example/manifest.mpd",
            type = ExtractorLinkType.DASH,
            referer = "https://media.example/watch",
        )
        val credentialLinks = listOf(
            directLink(
                url = "https://media.example/cookie.mp4",
                headers = mapOf("cOoKiE" to "placeholder-cookie-value"),
            ),
            directLink(
                url = "https://media.example/set-cookie.mp4",
                headers = mapOf("sEt-CoOkIe" to "placeholder-set-cookie-value"),
            ),
            directLink(
                url = "https://media.example/auth.mp4",
                headers = mapOf(
                    "User-Agent" to "PlaceholderUA/1.0",
                    "aUtHoRiZaTiOn" to "Bearer placeholder-auth-value",
                ),
            ),
            directLink(
                url = "https://media.example/proxy.mp4",
                headers = mapOf("pRoXy-AuThOrIzAtIoN" to "Basic placeholder-proxy-value"),
            ),
        )
        val drm = drmLink()
        val playlist = playlistLink()
        val torrent = directLink(
            url = "https://media.example/archive.torrent",
            type = ExtractorLinkType.TORRENT,
        )
        val magnet = directLink(
            url = "magnet:?xt=urn:btih:placeholder",
            type = ExtractorLinkType.MAGNET,
        )

        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(drm, lookup))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(playlist, lookup))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(torrent, lookup))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(magnet, lookup))
        credentialLinks.forEach { link ->
            assertEquals(
                PortabilityDecision.RequiresPhone,
                PortabilityCheck.classify(link, lookup),
            )
        }

        val input = listOf(
            credentialLinks[0],
            validVideo,
            drm,
            validM3u8,
            playlist,
            credentialLinks[1],
            torrent,
            validDash,
            magnet,
            credentialLinks[2],
            credentialLinks[3],
        )
        val result = PortabilityCheck.evaluate(input, lookup)

        assertEquals(listOf(validVideo, validM3u8, validDash), result.links)
        assertSame(validVideo, result.links[0])
        assertEquals("https://media.example/video.mp4", result.links[0].url)
        assertEquals("https://media.example/watch", result.links[0].referer)
        assertEquals(
            mapOf("User-Agent" to "PlaceholderUA/1.0", "X-Custom" to "keep-me"),
            result.links[0].headers,
        )
        assertEquals(ExtractorLinkType.VIDEO, result.links[0].type)
        assertEquals(ExtractorLinkType.M3U8, result.links[1].type)
        assertEquals(ExtractorLinkType.DASH, result.links[2].type)
        assertEquals(PortabilityCounts(sendable = 3, requiresPhone = 4, unsupported = 4), result.counts)
        assertEquals(11, result.totalCount)
    }

    @Test
    fun portability_counts_without_urls_or_logs() {
        val lookup = lookup(
            "InterceptorProvider" to ProviderCapabilities(overridesVideoInterceptor = true),
        )
        val inputs = listOf(
            directLink(
                url = "https://media.example/private-url-marker.mp4",
                referer = "https://media.example/private-referer-marker",
                headers = mapOf("X-Note" to "placeholder-header-value"),
            ),
            directLink(
                source = "InterceptorProvider",
                url = "https://media.example/interceptor-marker.mp4",
                headers = mapOf("Authorization" to "Bearer placeholder-token-value"),
            ),
            drmLink(url = "https://media.example/drm-marker.mpd"),
        )

        val capturedOut = ByteArrayOutputStream()
        val capturedErr = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        val result: PortabilityResult
        val rendered: String
        try {
            System.setOut(PrintStream(capturedOut))
            System.setErr(PrintStream(capturedErr))
            result = PortabilityCheck.evaluate(inputs, lookup)
            rendered = result.toString()
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }

        assertEquals(PortabilityCounts(sendable = 1, requiresPhone = 1, unsupported = 1), result.counts)
        assertEquals(1, result.links.size)
        assertSame(inputs[0], result.links.single())
        assertEquals("", capturedOut.toByteArray().decodeToString())
        assertEquals("", capturedErr.toByteArray().decodeToString())
        assertEquals(
            "PortabilityResult(sendable=1, requiresPhone=1, unsupported=1)",
            rendered,
        )
        val diagnostics = rendered + "\n" + result.counts.toString()
        listOf(
            "media.example",
            "private-url-marker",
            "private-referer-marker",
            "placeholder-header-value",
            "placeholder-token-value",
            "Authorization",
            "X-Note",
            "InterceptorProvider",
        ).forEach { forbidden ->
            assertFalse(forbidden, diagnostics.contains(forbidden))
        }
        assertTrue(diagnostics.contains("sendable=1"))
    }
}
