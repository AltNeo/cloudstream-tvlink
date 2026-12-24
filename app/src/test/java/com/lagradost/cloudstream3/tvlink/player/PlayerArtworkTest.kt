package com.lagradost.cloudstream3.tvlink.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerArtworkTest {
    @Test
    fun metadata_tostring_redacts_poster_url_and_headers() {
        val metadata = PlayerArtwork.Metadata(
            url = "https://media.example/private-poster.jpg",
            headers = mapOf(
                "Cookie" to "session=placeholder-secret",
                "Referer" to "https://media.example/private-referer",
            ),
        )

        val rendered = metadata.toString()
        listOf(
            "media.example",
            "private-poster.jpg",
            "Cookie",
            "session=placeholder-secret",
            "Referer",
            "private-referer",
        ).forEach { secret ->
            assertFalse("PlayerArtwork metadata toString leaked $secret", rendered.contains(secret))
        }
        assertTrue(rendered.contains("hasUrl=true"))
        assertTrue(rendered.contains("headerCount=2"))
    }

    @Test
    fun metadata_returns_null_without_episode_or_response_poster() {
        assertNull(PlayerArtwork.metadata(null, null))
    }
}
