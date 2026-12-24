package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PlayListItem
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortabilityCheckTest {
    private fun lookup(
        vararg entries: Pair<String, ProviderCapabilities>,
    ): ProviderCapabilityLookup {
        val bySource = entries.toMap()
        return ProviderCapabilityLookup { source -> bySource[source] ?: ProviderCapabilities() }
    }

    @Suppress("DEPRECATION")
    private fun directLink(
        source: String = "PlainProvider",
        name: String = "Placeholder direct",
        url: String = "https://media.example/video.mp4",
        type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        referer: String = "https://media.example/watch",
        headers: Map<String, String> = emptyMap(),
    ): ExtractorLink = ExtractorLink(source, name, url, referer, 720, headers, null, type)

    private fun drmLink(): ExtractorLink = runBlocking {
        newDrmExtractorLink(
            source = "PlainProvider",
            name = "Placeholder DRM",
            url = "https://media.example/drm.mpd",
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
    fun refusal_rule_table_covers_only_allowed_refusals() {
        val lookup = lookup()
        val drm = drmLink()
        val playlist = playlistLink()
        val torrent = directLink(url = "https://media.example/archive.torrent", type = ExtractorLinkType.TORRENT)
        val magnetType = directLink(url = "https://media.example/file.mp4", type = ExtractorLinkType.MAGNET)
        val magnetUrl = directLink(url = "magnet:?xt=urn:btih:placeholder")
        val nonHttpUrls = listOf(
            "ftp://media.example/video.mp4",
            "rtmp://media.example/live",
            "content://media.example/video.mp4",
            "file:///placeholder/video.mp4",
            "android-app://com.example/page",
        )
        val localUrls = listOf(
            "http://localhost/video.mp4",
            "https://sub.localhost/video.mp4",
            "http://127.0.0.1/video.mp4",
            "http://127.0.0.2/video.mp4",
            "http://127.255.255.254/video.mp4",
            "http://[::]/video.mp4",
            "http://[::1]/video.mp4",
            "http://[::ffff:127.0.0.1]/video.mp4",
            "http://[::ffff:7f00:1]/video.mp4",
            "http://[::127.0.0.1]/video.mp4",
        )
        val invalidUrls = listOf(
            "media.example/video.mp4",
            "http://[::1/video.mp4",
            "https://media.example:notaport/video.mp4",
            "http://[::1::2]/video.mp4",
            "http://[::gggg]/video.mp4",
            "http://127.0.0.999/video.mp4",
            "http://127.1/video.mp4",
            "http://2130706433/video.mp4",
            "https://user:pass@media.example/video.mp4",
            "https://media.example/video.mp4\r\nX-Injected: yes",
            "https://media.example/video.mp4 ",
        )
        val tooLongUrl = "https://media.example/" + "x".repeat(8_192)
        val sendableUrls = listOf(
            "https://media.example/video.mp4",
            "https://cdn.media.example/video.mp4",
            "http://192.0.2.10/video.mp4",
            "https://media.example/index.m3u8",
            "https://media.example/manifest.mpd",
            "https://[2001:db8::1]/video.mp4",
            "https://[::ffff:192.0.2.1]/video.mp4",
        )

        assertEquals(HandoffDropRule.DRM, PortabilityCheck.refusalRule(drm))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(drm, lookup))
        assertEquals(HandoffDropRule.PLAYLIST, PortabilityCheck.refusalRule(playlist))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(playlist, lookup))
        assertEquals(HandoffDropRule.TORRENT, PortabilityCheck.refusalRule(torrent))
        assertEquals(HandoffDropRule.MAGNET, PortabilityCheck.refusalRule(magnetType))
        assertEquals(HandoffDropRule.MAGNET, PortabilityCheck.refusalRule(magnetUrl))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(torrent, lookup))
        assertEquals(PortabilityDecision.Unsupported, PortabilityCheck.classify(magnetUrl, lookup))
        for (url in nonHttpUrls) {
            assertEquals(url, HandoffDropRule.URL_NON_HTTP, PortabilityCheck.refusalRuleForUrl(url))
        }
        for (url in localUrls) {
            assertEquals(url, HandoffDropRule.URL_LOCAL, PortabilityCheck.refusalRuleForUrl(url))
        }
        for (url in invalidUrls) {
            assertEquals(url, HandoffDropRule.URL_INVALID, PortabilityCheck.refusalRuleForUrl(url))
        }
        assertEquals(HandoffDropRule.URL_TOO_LONG, PortabilityCheck.refusalRuleForUrl(tooLongUrl))
        val sendableTypes = listOf(
            ExtractorLinkType.VIDEO,
            ExtractorLinkType.VIDEO,
            ExtractorLinkType.VIDEO,
            ExtractorLinkType.M3U8,
            ExtractorLinkType.DASH,
            ExtractorLinkType.VIDEO,
            ExtractorLinkType.VIDEO,
        )
        sendableUrls.forEachIndexed { index, url ->
            val link = directLink(url = url, type = sendableTypes[index])
            assertNull(url, PortabilityCheck.refusalRule(link))
            assertEquals(url, PortabilityDecision.Sendable, PortabilityCheck.classify(link, lookup))
        }
    }

    @Test
    fun headers_credentials_and_capabilities_never_refuse_a_link() {
        val lookup = lookup(
            "InterceptorProvider" to ProviderCapabilities(overridesVideoInterceptor = true),
            "VerifierProvider" to ProviderCapabilities(overridesExtractorVerifier = true),
        )
        val credentialAndUnsafeMetadata = directLink(
            source = "UnknownExtensionSource",
            url = "https://media.example/video.mp4",
            referer = "https://user:placeholdersecret@media.example/page",
            headers = mapOf(
                "Cookie" to "session=placeholder-cookie",
                "Authorization" to "Bearer placeholder-token",
                "Referer" to "http://localhost/local",
                "Origin" to "not a url",
                "Bad Header" to "bad\r\nvalue",
            ),
        )
        assertNull(PortabilityCheck.refusalRule(credentialAndUnsafeMetadata))
        assertEquals(PortabilityDecision.Sendable, PortabilityCheck.classify(credentialAndUnsafeMetadata, lookup))
        // Extractors requiring verifier/interceptor or having unknown sources still send directly.
        assertEquals(
            PortabilityDecision.Sendable,
            PortabilityCheck.classify(directLink(source = "InterceptorProvider"), lookup),
        )
        assertEquals(
            PortabilityDecision.Sendable,
            PortabilityCheck.classify(directLink(source = "UnknownExtensionSource"), lookup),
        )
    }
}
