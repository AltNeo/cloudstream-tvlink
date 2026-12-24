package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.tvlink.handoff.redactedHeaders
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoTrack
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerOptionKeysTest {
    @Suppress("DEPRECATION")
    private fun link(
        url: String,
        name: String = "Mirror",
        quality: Int = 720,
        headers: Map<String, String> = mapOf("X-Test" to "1"),
        referer: String = "https://media.example/page",
    ) = ExtractorLink(
        source = "Provider",
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        headers = headers,
        extractorData = null,
        type = ExtractorLinkType.VIDEO,
        audioTracks = emptyList(),
    )

    private fun sub(
        url: String,
        name: String = "English",
        suffix: String = "1",
        headers: Map<String, String> = emptyMap(),
    ) = SubtitleData(
        originalName = name,
        nameSuffix = suffix,
        url = url,
        origin = SubtitleOrigin.URL,
        mimeType = "application/x-subrip",
        headers = headers,
        languageCode = "en",
    )

    @Test
    fun duplicate_display_labels_with_different_local_targets_have_distinct_keys() {
        val a = sub("https://media.example/sub-a.vtt")
        val b = sub("https://media.example/sub-b.vtt")
        assertNotEquals(PlayerOptionKeys.subtitleKey(a), PlayerOptionKeys.subtitleKey(b))

        val sameResA = VideoTrack(
            id = "0:0:video-1-1200",
            label = "720p",
            language = null,
            width = 1280,
            height = 720,
            sampleMimeType = "video/avc",
        )
        val sameResB = VideoTrack(
            id = "0:0:video-2-2500",
            label = "720p",
            language = null,
            width = 1280,
            height = 720,
            sampleMimeType = "video/avc",
        )
        assertNotEquals(PlayerOptionKeys.qualityKey(sameResA), PlayerOptionKeys.qualityKey(sameResB))

        // A changed URL at the same source/name/quality/index is a different target.
        assertNotEquals(
            PlayerOptionKeys.sourceKey(Pair(link("https://media.example/one.mp4"), null)),
            PlayerOptionKeys.sourceKey(Pair(link("https://media.example/two.mp4"), null)),
        )
        // Exact duplicate local identity is disambiguated by occurrence order.
        val keys = PlayerOptionKeys.unique(listOf("same", "same", "other"))
        assertTrue(keys.size == 3 && keys[0] != keys[1])
        assertFalse(keys[0] == keys[1])
    }

    @Test
    fun null_and_raw_internal_ids_are_safe_local_keys_and_never_require_positive_ids() {
        val audioNull = AudioTrack(
            id = null,
            label = null,
            language = null,
            sampleMimeType = null,
            channelCount = null,
            formatIndex = -1,
        )
        val audioWeird = AudioTrack(
            id = "signed-hash/-raw internal",
            label = "日本語",
            language = null,
            sampleMimeType = "audio/ac-3",
            channelCount = 6,
            formatIndex = 99,
        )
        assertNotEquals(PlayerOptionKeys.audioKey(audioNull), PlayerOptionKeys.audioKey(audioWeird))
        assertTrue(PlayerOptionKeys.audioKey(audioNull).contains("null") || PlayerOptionKeys.audioKey(audioNull).contains("a|"))

        val videoNull = VideoTrack(null, null, null, null, null, null)
        assertTrue(PlayerOptionKeys.qualityKey(videoNull).startsWith("q|"))
        val videoWeird = VideoTrack("raw negative -7", "日本語", null, 1920, 1080, "video/hevc")
        assertNotEquals(PlayerOptionKeys.qualityKey(videoNull), PlayerOptionKeys.qualityKey(videoWeird))
    }

    @Test
    fun same_url_with_different_same_count_redacted_headers_are_distinct_targets() {
        val headersA = mapOf("Authorization" to "Bearer alpha", "X-Token" to "one").redactedHeaders()
        val headersB = mapOf("Authorization" to "Bearer beta", "X-Token" to "two").redactedHeaders()
        // Redacted map diagnostics intentionally collapse to the same count string.
        assertTrue(headersA.toString() == headersB.toString())
        assertFalse(headersA == headersB)
        val linkA = link("https://media.example/same.mp4", headers = headersA)
        val linkB = link("https://media.example/same.mp4", headers = headersB)
        assertNotEquals(
            PlayerOptionKeys.sourceKey(Pair(linkA, null)),
            PlayerOptionKeys.sourceKey(Pair(linkB, null)),
        )
        assertNotEquals(
            PlayerOptionKeys.subtitleKey(sub("https://media.example/subs.vtt", headers = headersA)),
            PlayerOptionKeys.subtitleKey(sub("https://media.example/subs.vtt", headers = headersB)),
        )
        // Header map insertion order must not change the local identity key.
        val headersReordered = mapOf("X-Token" to "one", "Authorization" to "Bearer alpha").redactedHeaders()
        assertEquals(
            PlayerOptionKeys.sourceKey(Pair(link("https://media.example/same.mp4", headers = headersA), null)),
            PlayerOptionKeys.sourceKey(Pair(link("https://media.example/same.mp4", headers = headersReordered), null)),
        )
    }
}
