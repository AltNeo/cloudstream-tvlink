package com.lagradost.cloudstream3.lanlink.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedMediaUrlPolicyTest {
    private val badAuthorityForms = listOf(
        "https://user:pass@media.example/p",
        "https://user@media.example/p",
        "https://@media.example/p",
        "HtTpS://USER@media.example/p",
        "https:\\\\user@media.example/p",
        "https://media.example\\@other.example/p",
        "https://media.example/p\u0000",
        "https://med ia.example/p",
        "https://media.example\u00A0/p",
        "https://media.example%40other.example/p",
    )

    @Test
    fun bad_forms_fail_media_url_and_referer_checks() {
        for (form in badAuthorityForms) {
            assertNotNull(form, SharedMediaUrlPolicy.checkMediaUrl(form))
            assertNotNull(form, SharedMediaUrlPolicy.checkReferer(form))
            assertNotNull(form, SharedMediaUrlPolicy.checkHeaderUrls(mapOf("Referer" to form)))
            assertNotNull(form, SharedMediaUrlPolicy.checkHeaderUrls(mapOf("oRiGiN" to form)))
        }
        assertEquals(UrlViolation.USERINFO, SharedMediaUrlPolicy.checkMediaUrl("https://user@media.example/"))
        assertEquals(UrlViolation.USERINFO, SharedMediaUrlPolicy.checkReferer("//user@media.example/"))
        assertEquals(UrlViolation.USERINFO, SharedMediaUrlPolicy.checkReferer("user:pass@media.example/x"))
        assertEquals(UrlViolation.INVALID_URL, SharedMediaUrlPolicy.checkReferer("https:user@media.example/"))
    }

    @Test
    fun media_url_keeps_http_and_loopback_restrictions() {
        for (url in listOf(
            "ftp://media.example/v",
            "file:///v",
            "http://localhost/v",
            "http://127.0.0.2/v",
            "http://[::1]/v",
            "http://[::ffff:127.0.0.1]/v",
            "http://2130706433/v",
            "https://media.example:0/v",
            "https://media.example:notaport/v",
            "",
        )) {
            assertFalse(url, SharedMediaUrlPolicy.isValidMediaUrl(url))
        }
        for (url in listOf(
            "https://media.example/a@b?x=a@b#@",
            "http://192.0.2.10:8080/v.mp4",
            "https://[2001:db8::1]/v",
            "HTTPS://MEDIA.EXAMPLE/v",
        )) {
            assertTrue(url, SharedMediaUrlPolicy.isValidMediaUrl(url))
        }
    }

    @Test
    fun referer_allows_empty_and_safe_metadata_only() {
        for (value in listOf(
            "",
            "null",
            "android-app://com.example/page",
            "file:///local/x.html",
            "http://localhost/page",
            "https://media.example/page?email=user@media.example",
        )) {
            assertNull(value, SharedMediaUrlPolicy.checkReferer(value))
        }
        assertNull(SharedMediaUrlPolicy.checkHeaderUrls(mapOf("User-Agent" to "https://user@media.example")))
        assertNotNull(SharedMediaUrlPolicy.checkReferer(" //media.example"))
    }

    @Test
    fun violations_never_echo_values() {
        val secret = "s3cretpass"
        val violation = SharedMediaUrlPolicy.checkMediaUrl("https://u:$secret@media.example/")
        assertFalse(violation.toString().contains(secret))
    }
}
