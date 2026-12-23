package com.lagradost.cloudstream3.lanlink.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedMediaUrlPolicyTest {
    private val good = listOf(
        "https://media.example",
        "https://media.example/",
        "http://a-b.example:8080/x?y=1|2&z={a}@b",
        "https://cdn_1.example/p/\u00e9.m3u8",
        "https://192.0.2.4:443/a",
        "https://[2001:db8::1]:8443/x",
        "HTTPS://X.example?q=a:b@c",
        "https://m.example./x",
        "https://media.example/a@b/path?x=a@b#@frag",
    )
    private val bad = listOf(
        "https://u:p@m.example/",
        "https://u@m.example",
        "https://@m.example/",
        "\u00a0https://u:p@m.example/",
        "\u202fhttps://m.example/",
        "\u202f//u@m.example/",
        " https://m.example",
        "https://m.example/ ",
        "https://m.example\\@x.example/",
        "https:\\\\m.example",
        "https://m.example/a\\b",
        "https://m.example:99999/",
        "https://m.example:0/",
        "https://m.example:/",
        "https://m.example:8a/",
        "https://m.example:123456/",
        "https://[::1",
        "https://::1]/",
        "https://[[::1]]/",
        "https://[::1]x/",
        "https://[::1::2]/",
        "https://[::gggg]/",
        "https://[fe80::1%25eth0]/",
        "https:///x",
        "//m.example/",
        "m.example",
        "https://m.exa mple/",
        "https://m.example/\r\nX: y",
        "https://m.example/\u0000",
        "https://m.example/\u00a0x",
        "https://m.example/\u202fx",
        "https://m.example/\u2028x",
        "https://2130706433/",
        "https://0x7f.1/",
        "https://0x7f000001/",
        "https://127.1/",
        "https://0177.0.0.1/",
        "https://1.2.3/",
        "https://1.2.3.4.5/",
        "https://256.1.1.1/",
        "https://127.0.0.1/",
        "https://0.0.0.0/",
        "https://localhost/",
        "https://a.localhost./",
        "https://[::1]/",
        "https://[::]/",
        "https://[::ffff:127.0.0.1]/",
        "https://[::ffff:7f00:1]/",
        "https://[::127.0.0.1]/",
        "ftp://m.example/",
        "file:///x",
        "android-app://com.example/x",
        "https://m%40x.example/",
        "https://\uff4d.example/",
        "",
        " ",
    )

    @Test
    fun reference_vectors() {
        for (url in good) {
            assertNull(url, SharedMediaUrlPolicy.checkUrl(url))
            assertTrue(url, SharedMediaUrlPolicy.isValidMediaUrl(url))
        }
        for (url in bad) {
            assertNotNull(url, SharedMediaUrlPolicy.checkUrl(url))
            assertFalse(url, SharedMediaUrlPolicy.isValidMediaUrl(url))
            if (url.isNotEmpty()) {
                // Referer field and Referer/Origin headers use the same function.
                assertNotNull(url, SharedMediaUrlPolicy.checkReferer(url))
                assertNotNull(url, SharedMediaUrlPolicy.checkHeaders(mapOf("referer" to url)))
                assertNotNull(url, SharedMediaUrlPolicy.checkHeaders(mapOf(" oRiGiN" to url)))
            }
        }
    }

    @Test
    fun referer_and_headers_are_ascii_and_origin_null_is_only_exception() {
        assertNull(SharedMediaUrlPolicy.checkReferer(""))
        assertNull(SharedMediaUrlPolicy.checkReferer("https://media.example/page"))
        assertNotNull(SharedMediaUrlPolicy.checkReferer("https://cdn_1.example/p/\u00e9.m3u8"))
        assertNotNull(SharedMediaUrlPolicy.checkReferer("null"))
        assertNull(SharedMediaUrlPolicy.checkHeaders(mapOf("Origin" to "null")))
        assertNull(SharedMediaUrlPolicy.checkHeaders(mapOf("ORIGIN" to "https://media.example")))
        assertNotNull(SharedMediaUrlPolicy.checkHeaders(mapOf("Referer" to "null")))
        assertNotNull(SharedMediaUrlPolicy.checkHeaders(mapOf("Referer" to "")))
        assertNotNull(SharedMediaUrlPolicy.checkHeaders(mapOf("Origin" to "")))
        assertNotNull(SharedMediaUrlPolicy.checkHeaders(mapOf("Origin" to "Null")))
        assertNotNull(SharedMediaUrlPolicy.checkHeaders(mapOf("X-Meta" to "caf\u00e9")))
        assertNotNull(SharedMediaUrlPolicy.checkHeaders(mapOf("X-Meta" to "a\tb")))
        assertNull(
            SharedMediaUrlPolicy.checkHeaders(
                mapOf(
                    "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64)",
                    "Referer" to "https://media.example/page",
                    "Origin" to "https://media.example",
                ),
            ),
        )
    }

    @Test
    fun length_is_bounded_before_matching() {
        val prefix = "https://media.example/"
        val ok = prefix + "a".repeat(8192 - prefix.length)
        assertNull(SharedMediaUrlPolicy.checkUrl(ok))
        assertEquals(UrlViolation.TOO_LONG, SharedMediaUrlPolicy.checkUrl(ok + "a"))
        assertEquals(UrlViolation.TOO_LONG, SharedMediaUrlPolicy.checkUrl("https://" + "a".repeat(100_000)))
        assertEquals(UrlViolation.INVALID_PORT, SharedMediaUrlPolicy.checkUrl("https://media.example:70000/"))
    }

    @Test
    fun violations_never_echo_values() {
        val secret = "s3cretpass"
        val violation = SharedMediaUrlPolicy.checkUrl("https://u:$secret@media.example/")
        assertFalse(violation.toString().contains(secret))
    }
}
