package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.newAudioFile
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

    private fun drmLink(
        url: String = "https://media.example/drm.mpd",
        source: String = "PlainProvider",
    ): ExtractorLink = runBlocking {
        newDrmExtractorLink(
            source = source,
            name = "Placeholder DRM",
            url = url,
            type = ExtractorLinkType.DASH,
            uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
        )
    }

    private fun playlistLink(source: String = "PlainProvider"): ExtractorLink = ExtractorLinkPlayList(
        source = source,
        name = "Placeholder playlist",
        playlist = listOf(PlayListItem("https://media.example/part-1.mp4", 1_000_000L)),
        referer = "https://media.example/watch",
        quality = 720,
        headers = emptyMap(),
        extractorData = null,
        type = ExtractorLinkType.VIDEO,
    )

    @Test
    fun portability_ignores_extractor_capabilities_and_requires_phone_only_for_local_urls() {
        val lookup = lookup(
            "InterceptorProvider" to ProviderCapabilities(overridesVideoInterceptor = true),
            "VerifierProvider" to ProviderCapabilities(overridesExtractorVerifier = true),
        )

        val interceptor = directLink(
            source = "InterceptorProvider",
            url = "https://media.example/interceptor.mp4",
        )
        assertEquals(
            PortabilityDecision.Sendable,
            PortabilityCheck.classify(interceptor, lookup),
        )

        val verifierWithData = directLink(
            source = "VerifierProvider",
            url = "https://media.example/verifier.mp4",
            extractorData = "placeholder-extractor-data",
        )
        assertEquals(
            PortabilityDecision.Sendable,
            PortabilityCheck.classify(verifierWithData, lookup),
        )

        val unknownExtensionSource = directLink(
            source = "UnknownExtensionSource",
            url = "https://media.example/unknown-extension.mp4",
        )
        assertEquals(
            PortabilityDecision.Sendable,
            PortabilityCheck.classify(unknownExtensionSource, lookup),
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

        val requiresPhoneUrls = listOf(
            "content://media.example/video.mp4",
            "file:///placeholder/video.mp4",
            "http://localhost/video.mp4",
            "https://sub.localhost/video.mp4",
            "ftp://media.example/video.mp4",
            "rtmp://media.example/live",
            "media.example/video.mp4",
            "http://127.0.0.1/video.mp4",
            "http://127.0.0.2/video.mp4",
            "http://127.255.255.254/video.mp4",
            "http://[::]/video.mp4",
            "http://[::1]/video.mp4",
            "http://[::0001]/video.mp4",
            "http://[0:0:0:0:0:0:0:1]/video.mp4",
            "http://[0000:0000:0000:0000:0000:0000:0000:0001]/video.mp4",
            "http://[::ffff:127.0.0.1]/video.mp4",
            "http://[::ffff:127.0.0.2]/video.mp4",
            "http://[::ffff:127.255.255.254]/video.mp4",
            "http://[::ffff:7f00:1]/video.mp4",
            "http://[::ffff:7fff:fffe]/video.mp4",
            "http://[0:0:0:0:0:ffff:7f00:0001]/video.mp4",
            "http://[::127.0.0.1]/video.mp4",
        )
        for (url in requiresPhoneUrls) {
            val link = directLink(url = url)
            assertEquals(
                url,
                PortabilityDecision.RequiresPhone,
                PortabilityCheck.classify(link, lookup),
            )
        }

        val malformedUrls = listOf(
            "http://[::1/video.mp4",
            "https://media.example:notaport/video.mp4",
            "http://[::1::2]/video.mp4",
            "http://[::gggg]/video.mp4",
            "http://127.0.0.999/video.mp4",
            "http://127.1/video.mp4",
            "http://2130706433/video.mp4",
        )
        for (url in malformedUrls) {
            val link = directLink(url = url)
            assertEquals(
                url,
                PortabilityDecision.RequiresPhone,
                PortabilityCheck.classify(link, lookup),
            )
        }

        val sendableUrls = listOf(
            "https://media.example/video.mp4" to ExtractorLinkType.VIDEO,
            "https://cdn.media.example/video.mp4" to ExtractorLinkType.VIDEO,
            "http://192.0.2.10/video.mp4" to ExtractorLinkType.VIDEO,
            "https://media.example/index.m3u8" to ExtractorLinkType.M3U8,
            "https://media.example/manifest.mpd" to ExtractorLinkType.DASH,
            "https://[2001:db8::1]/video.mp4" to ExtractorLinkType.VIDEO,
            "https://[2001:db8:0:0:0:0:0:1]/video.mp4" to ExtractorLinkType.VIDEO,
            "https://[::ffff:192.0.2.1]/video.mp4" to ExtractorLinkType.VIDEO,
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

    @Test
    fun portability_counts_by_source_without_urls_or_logs() {
        val lookup = lookup()
        val validOne = directLink(
            source = "ProviderOne",
            url = "https://media.example/one-valid.mp4",
            referer = "https://media.example/one-watch",
            headers = mapOf(
                "User-Agent" to "ProviderOneUA/1.0",
                "X-Custom" to "one-keep-me",
            ),
        )
        val validTwo = directLink(
            source = "ProviderTwo",
            url = "https://media.example/two-valid.m3u8",
            type = ExtractorLinkType.M3U8,
            referer = "https://media.example/two-watch",
        )
        val oneCredential = directLink(
            source = "ProviderOne",
            url = "https://media.example/one-credential.mp4",
            headers = mapOf("aUtHoRiZaTiOn" to "Bearer placeholder-one-secret-token"),
        )
        val oneDrm = drmLink(
            url = "https://media.example/one-drm.mpd",
            source = "ProviderOne",
        )
        val twoCredential = directLink(
            source = "ProviderTwo",
            url = "https://media.example/two-credential.mp4",
            headers = mapOf("cOoKiE" to "session=placeholder-two-cookie-secret"),
        )
        val twoPlaylist = playlistLink(source = "ProviderTwo")
        val twoMagnet = directLink(
            source = "ProviderTwo",
            url = "magnet:?xt=urn:btih:placeholder-two-magnet",
            type = ExtractorLinkType.MAGNET,
        )
        val inputs = listOf(
            validOne,
            twoCredential,
            oneDrm,
            validTwo,
            twoPlaylist,
            oneCredential,
            twoMagnet,
        )

        val capturedOut = ByteArrayOutputStream()
        val capturedErr = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        val result: PortabilityResult
        val rendered: String
        val renderedCounts: String
        val renderedSourceValues: String
        val renderedSourceMap: String
        try {
            System.setOut(PrintStream(capturedOut))
            System.setErr(PrintStream(capturedErr))
            result = PortabilityCheck.evaluate(inputs, lookup)
            rendered = result.toString()
            renderedCounts = result.counts.toString()
            renderedSourceValues = result.droppedBySource.values.joinToString { it.toString() }
            renderedSourceMap = result.droppedBySource.toString()
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }

        assertEquals(PortabilityCounts(sendable = 2, requiresPhone = 2, unsupported = 3), result.counts)
        assertEquals(listOf(validOne, validTwo), result.links)
        assertSame(validOne, result.links[0])
        assertEquals("https://media.example/one-watch", result.links[0].referer)
        assertEquals(
            mapOf("User-Agent" to "ProviderOneUA/1.0", "X-Custom" to "one-keep-me"),
            result.links[0].headers,
        )
        assertEquals(setOf("ProviderOne", "ProviderTwo"), result.droppedBySource.keys)
        assertEquals(
            SourceDropCounts(requiresPhone = 1, unsupported = 1),
            result.droppedBySource["ProviderOne"],
        )
        assertEquals(
            SourceDropCounts(requiresPhone = 1, unsupported = 2),
            result.droppedBySource["ProviderTwo"],
        )
        assertEquals(2, result.droppedBySource.getValue("ProviderOne").dropped)
        assertEquals(3, result.droppedBySource.getValue("ProviderTwo").dropped)

        @Suppress("UNCHECKED_CAST")
        val mutableSourceCounts = result.droppedBySource as MutableMap<String, SourceDropCounts>
        var immutable = false
        try {
            mutableSourceCounts.clear()
        } catch (_: UnsupportedOperationException) {
            immutable = true
        }
        assertTrue(immutable)

        assertEquals("", capturedOut.toByteArray().decodeToString())
        assertEquals("", capturedErr.toByteArray().decodeToString())
        assertEquals(
            "PortabilityResult(sendable=2, requiresPhone=2, unsupported=3)",
            rendered,
        )
        val countsOnly = rendered + "\n" + renderedCounts + "\n" + renderedSourceValues
        listOf(
            "media.example",
            "one-valid",
            "two-valid",
            "one-credential",
            "two-credential",
            "placeholder-one-secret-token",
            "placeholder-two-cookie-secret",
            "ProviderOneUA",
            "Authorization",
            "Cookie",
            "User-Agent",
            "X-Custom",
            "ProviderOne",
            "ProviderTwo",
        ).forEach { forbidden ->
            assertFalse(forbidden, countsOnly.contains(forbidden))
        }
        listOf(
            "media.example",
            "one-valid",
            "two-valid",
            "one-credential",
            "two-credential",
            "placeholder-one-secret-token",
            "placeholder-two-cookie-secret",
            "ProviderOneUA",
            "Authorization",
            "Cookie",
            "User-Agent",
            "X-Custom",
        ).forEach { forbidden ->
            assertFalse(forbidden, renderedSourceMap.contains(forbidden))
        }
        assertTrue(renderedSourceMap.contains("ProviderOne"))
        assertTrue(renderedSourceMap.contains("ProviderTwo"))
    }

    private fun audio(url: String, headers: Map<String, String>?): AudioFile = runBlocking {
        newAudioFile(url) { this.headers = headers }
    }

    @Test
    fun unsafe_url_metadata_drops_only_the_affected_link() {
        val bad = listOf(
            "https://user:pass@media.example/p",
            "https://user@media.example/p",
            "//user@media.example/p",
            "HtTpS://USER@media.example/p",
            "https:\\\\user@media.example/p",
            "https://media.example/p\u0000",
            "https://med ia.example/p",
            "\u202Fhttps://media.example/p",
            "\u00A0//user@media.example/p",
            "https://media.example:99999/p",
            "https://[::1/p",
            "https://media.example/a\\b",
            "https://127.1/p",
        )
        val healthy = directLink(source = "Mixed", url = "https://media.example/ok.mp4")
        val links = ArrayList<ExtractorLink>()
        links += healthy
        for (value in bad) {
            links += directLink(source = "Mixed", url = value)
            links += directLink(source = "Mixed", referer = value)
            for (name in listOf("Referer", "referer", "Origin", "ORIGIN")) {
                links += directLink(source = "Mixed", headers = mapOf(name to value))
            }
            links += directLink(source = "Mixed").also {
                it.audioTracks = listOf(audio(value, null))
            }
            links += directLink(source = "Mixed").also {
                it.audioTracks = listOf(
                    audio("https://media.example/a.m4a", mapOf("Origin" to value)),
                )
            }
            assertFalse(PortabilityCheck.isSendableSubtitle(value, null))
            assertFalse(PortabilityCheck.isSendableSubtitle("https://media.example/s.vtt", mapOf("referer" to value)))
        }
        val result = PortabilityCheck.evaluate(links, lookup())
        assertEquals(listOf(healthy), result.links)
        assertEquals(links.size - 1, result.requiresPhoneCount)
        assertEquals(links.size - 1, result.droppedBySource.getValue("Mixed").requiresPhone)
    }

    @Test
    fun normal_referer_origin_and_user_agent_stay_sendable_unchanged() {
        val headers = mapOf(
            "Referer" to "https://media.example/page",
            "Origin" to "https://media.example",
            "User-Agent" to "TVLinkTest/1.0",
        )
        val link = directLink(
            url = "https://media.example/a@b?x=a@b",
            referer = "https://media.example/page",
            headers = headers,
        )
        link.audioTracks = listOf(audio("https://media.example/a.m4a", headers))
        val result = PortabilityCheck.evaluate(listOf(link, directLink(referer = "")), lookup())
        assertEquals(2, result.sendableCount)
        assertEquals(headers, result.links[0].headers)
        assertEquals("https://media.example/page", result.links[0].referer)
        assertTrue(PortabilityCheck.isSendableSubtitle("https://media.example/s.vtt", headers))
        assertFalse(PortabilityCheck.isSendableSubtitle("https://media.example/s.vtt", mapOf("Cookie" to "x")))
    }
}
