package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.USER_AGENT
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneRequestHeadersTest {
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

    @Test
    fun phone_headers_keep_referer_user_agent_and_noncredential_headers() {
        val referer = "https://media.example/watch/page?placeholder=1"
        val input = linkedMapOf(
            "User-Agent" to "PlaceholderUA/1.0",
            "Accept" to "*/*",
            "X-Custom" to "keep-placeholder-value",
        )
        val originalSnapshot = input.toMap()

        val (result, logs) = captureLogs {
            PhoneRequestHeaders.prepare(
                headers = input,
                referer = referer,
                defaultUserAgent = "PlaceholderAppUA/1.0",
            )
        }
        val prepared = result as PhoneHeaderResult.Prepared
        assertEquals(input, prepared.headers)
        assertEquals(referer, prepared.referer)
        assertEquals(originalSnapshot, input)
        assertEquals("", logs)

        val lowerCaseUaInput = mapOf(
            "user-agent" to "PlaceholderUA/2.0",
            "X-Custom" to "keep-placeholder-value",
        )
        val lowerCaseResult = PhoneRequestHeaders.prepare(
            headers = lowerCaseUaInput,
            referer = referer,
            defaultUserAgent = "PlaceholderAppUA/1.0",
        ) as PhoneHeaderResult.Prepared
        assertEquals(lowerCaseUaInput, lowerCaseResult.headers)
        assertFalse(lowerCaseResult.headers.containsKey("User-Agent"))

        val missingUa = PhoneRequestHeaders.prepare(
            headers = mapOf("Accept" to "*/*", "X-Custom" to "keep-placeholder-value"),
            referer = "",
            defaultUserAgent = "PlaceholderAppUA/3.0",
        ) as PhoneHeaderResult.Prepared
        assertEquals("PlaceholderAppUA/3.0", missingUa.headers["User-Agent"])
        assertEquals("*/*", missingUa.headers["Accept"])
        assertEquals("keep-placeholder-value", missingUa.headers["X-Custom"])
        assertNull(missingUa.referer)

        val appDefault = PhoneRequestHeaders.prepare(
            headers = mapOf("Accept" to "*/*"),
            referer = null,
        ) as PhoneHeaderResult.Prepared
        assertEquals(USER_AGENT, appDefault.headers["User-Agent"])
        assertNull(appDefault.referer)

        @Suppress("UNCHECKED_CAST")
        val mutable = prepared.headers as MutableMap<String, String>
        var immutable = false
        try {
            mutable.clear()
        } catch (_: UnsupportedOperationException) {
            immutable = true
        }
        assertTrue(immutable)

        val rendered = prepared.toString()
        assertEquals("PhoneHeaderResult.Prepared(headerCount=3, hasReferer=true)", rendered)
        listOf(
            "media.example",
            "watch/page",
            "PlaceholderUA",
            "keep-placeholder-value",
            "User-Agent",
            "X-Custom",
        ).forEach { forbidden ->
            assertFalse(forbidden, rendered.contains(forbidden))
        }
    }

    @Test
    fun phone_headers_drop_credentials_and_never_expose_values() {
        val credentialNames = listOf(
            "Cookie",
            "cOoKiE",
            "Set-Cookie",
            "sEt-CoOkIe",
            "setcookie",
            "Authorization",
            "aUtHoRiZaTiOn",
            "Proxy-Authorization",
            "pRoXy-AuThOrIzAtIoN",
            "proxyauthorization",
        )
        val secrets = listOf(
            "placeholder-cookie-secret",
            "placeholder-set-cookie-secret",
            "placeholder-authorization-secret",
            "placeholder-proxy-secret",
        )
        val values = listOf(
            "session=placeholder-cookie-secret",
            "session=placeholder-set-cookie-secret",
            "Bearer placeholder-authorization-secret",
            "Basic placeholder-proxy-secret",
        )

        for ((index, name) in credentialNames.withIndex()) {
            val headers = linkedMapOf(
                "Accept" to "*/*",
                name to values[index % values.size],
                "X-Custom" to "keep-placeholder",
            )
            val referer = "https://media.example/watch/private"
            val (result, logs) = captureLogs {
                PhoneRequestHeaders.prepare(
                    headers = headers,
                    referer = referer,
                    defaultUserAgent = "PlaceholderAppUA/1.0",
                )
            }
            assertTrue("$name must reject whole link", result is PhoneHeaderResult.Rejected)
            assertEquals(
                PhoneHeaderResult.Rejected(PhoneHeaderRejectionReason.RequiresPhone),
                result,
            )
            assertFalse(result is PhoneHeaderResult.Prepared)
            assertEquals("", logs)
            val rendered = result.toString()
            assertFalse(rendered.contains(name))
            assertFalse(rendered.contains("Accept"))
            listOf(
                "media.example",
                "watch/private",
                "keep-placeholder",
                "session=",
                "Bearer ",
                "Basic ",
            ).plus(secrets).forEach { forbidden ->
                assertFalse(forbidden, rendered.contains(forbidden))
            }
        }
    }

    @Test
    fun phone_headers_reject_invalid_table_and_healthy_survives_caller() {
        val invalidCases = listOf(
            "nul control" to (mapOf("X-Test" to "bad\u0000value") to null),
            "crlf" to (mapOf("X-Test" to "bad\r\nInjected: yes") to null),
            "tab" to (mapOf("X-Test" to "bad\tvalue") to null),
            "del" to (mapOf("X-Test" to "bad\u007Fvalue") to null),
            "non ascii value" to (mapOf("X-Test" to "caf\u00E9") to null),
            "bad name space" to (mapOf("Bad Name" to "value") to null),
            "bad name non ascii" to (mapOf("X-\u00DC" to "value") to null),
            "bad name token" to (mapOf("X-Test(value)" to "value") to null),
            "name too long" to (mapOf("a".repeat(33) to "value") to null),
            "duplicate case variant" to (
                linkedMapOf("User-Agent" to "PlaceholderOne", "user-agent" to "PlaceholderTwo") to null
            ),
            "duplicate custom case variant" to (
                linkedMapOf("X-Test" to "one", "x-test" to "two") to null
            ),
            "value too long" to (mapOf("X-Test" to "v".repeat(4097)) to null),
            "too many entries" to (
                (1..65).associate { "X-H$it" to "value-$it" } to null
            ),
            "max entries missing user agent" to (
                (1..64).associate { "X-H$it" to "value-$it" } to null
            ),
            "credential" to (mapOf("Authorization" to "Bearer placeholder-secret") to null),
            "referer metadata userinfo" to (
                mapOf("Accept" to "*/*") to "https://user:placeholder-pass@media.example/page"
            ),
            "referer header userinfo" to (
                mapOf("Referer" to "https://user:placeholder-pass@media.example/page") to null
            ),
            "origin header userinfo" to (
                mapOf("oRiGiN" to "https://user:placeholder-pass@media.example/page") to null
            ),
            "referer metadata whitespace" to (mapOf("Accept" to "*/*") to "   "),
            "referer metadata control" to (mapOf("Accept" to "*/*") to "https://media.example/a\u0000b"),
            "referer metadata android app" to (
                mapOf("Accept" to "*/*") to "android-app://com.example/page"
            ),
            "referer metadata file" to (mapOf("Accept" to "*/*") to "file:///local/x.html"),
            "referer metadata localhost" to (mapOf("Accept" to "*/*") to "http://localhost/page"),
            "referer metadata literal null" to (mapOf("Accept" to "*/*") to "null"),
            "referer metadata unicode path" to (
                mapOf("Accept" to "*/*") to "https://media.example/p/\u00E9"
            ),
            "referer header empty" to (
                mapOf("Referer" to "", "Accept" to "*/*") to null
            ),
            "origin header empty" to (
                mapOf("Origin" to "", "Accept" to "*/*") to null
            ),
            "referer header literal null" to (mapOf("Referer" to "null") to null),
            "origin header noncanonical null" to (mapOf("Origin" to "Null") to null),
            "referer header android app" to (
                mapOf("Referer" to "android-app://com.example/page") to null
            ),
            "origin header android app" to (
                mapOf("Origin" to "android-app://com.example/page") to null
            ),
            "referer header file" to (mapOf("Referer" to "file:///local/x.html") to null),
            "referer header localhost" to (mapOf("Referer" to "http://localhost/page") to null),
            "referer header unicode path" to (
                mapOf("Referer" to "https://media.example/p/\u00E9") to null
            ),
        )

        val (results, logs) = captureLogs {
            invalidCases.map { (label, input) ->
                val (headers, referer) = input
                label to PhoneRequestHeaders.prepare(
                    headers = headers,
                    referer = referer,
                    defaultUserAgent = "PlaceholderAppUA/1.0",
                )
            }
        }
        assertEquals("", logs)
        for ((label, result) in results) {
            assertTrue(label, result is PhoneHeaderResult.Rejected)
            assertEquals(
                label,
                PhoneHeaderRejectionReason.RequiresPhone,
                (result as PhoneHeaderResult.Rejected).reason,
            )
            val rendered = result.toString()
            listOf(
                "media.example",
                "placeholder-pass",
                "placeholder-secret",
                "placeholder-cookie",
                "placeholder-token",
                "caf\u00E9",
                "android-app",
                "file:///",
                "localhost",
                "User-Agent",
                "X-Test",
            ).forEach { forbidden ->
                assertFalse("$label leaked $forbidden", rendered.contains(forbidden))
            }
        }

        val maxEntriesWithUserAgent = linkedMapOf("User-Agent" to "PlaceholderUA/1.0").apply {
            putAll((1..63).associate { "X-H$it" to "value-$it" })
        }
        val maxPrepared = PhoneRequestHeaders.prepare(
            headers = maxEntriesWithUserAgent,
            referer = null,
            defaultUserAgent = "PlaceholderAppUA/1.0",
        ) as PhoneHeaderResult.Prepared
        assertEquals(64, maxPrepared.headers.size)
        assertEquals("PlaceholderUA/1.0", maxPrepared.headers["User-Agent"])

        val emptyReferer = PhoneRequestHeaders.prepare(
            headers = mapOf("Accept" to "*/*"),
            referer = "",
            defaultUserAgent = "PlaceholderAppUA/1.0",
        ) as PhoneHeaderResult.Prepared
        assertNull(emptyReferer.referer)

        val originNull = PhoneRequestHeaders.prepare(
            headers = mapOf("oRiGiN" to "null", "Accept" to "*/*"),
            referer = null,
            defaultUserAgent = "PlaceholderAppUA/1.0",
        ) as PhoneHeaderResult.Prepared
        assertEquals("null", originNull.headers["oRiGiN"])
        assertEquals("PlaceholderAppUA/1.0", originNull.headers["User-Agent"])

        val originUrlReferer = PhoneRequestHeaders.prepare(
            headers = mapOf(
                "Origin" to "https://media.example",
                "Referer" to "https://media.example/watch",
                "Accept" to "*/*",
            ),
            referer = "https://media.example/watch",
            defaultUserAgent = "PlaceholderAppUA/1.0",
        ) as PhoneHeaderResult.Prepared
        assertEquals("https://media.example", originUrlReferer.headers["Origin"])
        assertEquals("https://media.example/watch", originUrlReferer.headers["Referer"])
        assertEquals("https://media.example/watch", originUrlReferer.referer)

        val candidates = listOf(
            mapOf("Cookie" to "session=placeholder-drop-secret"),
            mapOf("Referer" to "https://user:placeholder-pass@media.example/page"),
            mapOf("User-Agent" to "PlaceholderUA/1.0", "X-Keep" to "healthy-value"),
            mapOf("X-Keep" to "healthy-no-ua"),
        )
        var drops = 0
        val survivors = candidates.mapNotNull { headers ->
            when (
                val result = PhoneRequestHeaders.prepare(
                    headers = headers,
                    referer = null,
                    defaultUserAgent = "PlaceholderAppUA/1.0",
                )
            ) {
                is PhoneHeaderResult.Prepared -> result
                is PhoneHeaderResult.Rejected -> {
                    assertEquals(PhoneHeaderRejectionReason.RequiresPhone, result.reason)
                    drops += 1
                    null
                }
            }
        }
        assertEquals(2, drops)
        assertEquals(2, survivors.size)
        assertEquals(
            mapOf("User-Agent" to "PlaceholderUA/1.0", "X-Keep" to "healthy-value"),
            survivors[0].headers,
        )
        assertEquals(
            mapOf("X-Keep" to "healthy-no-ua", "User-Agent" to "PlaceholderAppUA/1.0"),
            survivors[1].headers,
        )
    }
}
