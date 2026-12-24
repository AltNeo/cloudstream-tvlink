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
    fun phone_headers_forward_effective_upstream_headers_and_default_user_agent() {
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
        assertEquals(input, result.headers)
        assertEquals(referer, result.referer)
        assertEquals(0, result.droppedHeaders)
        assertEquals(originalSnapshot, input)
        assertEquals("", logs)

        val lowerCaseUaInput = mapOf("user-agent" to "PlaceholderUA/2.0", "X-Custom" to "keep")
        val lowerCase = PhoneRequestHeaders.prepare(headers = lowerCaseUaInput, referer = referer)
        assertEquals(lowerCaseUaInput, lowerCase.headers)
        assertFalse(lowerCase.headers.containsKey("User-Agent"))

        val missingUa = PhoneRequestHeaders.prepare(
            headers = mapOf("Accept" to "*/*", "X-Custom" to "keep-placeholder-value"),
            referer = "",
            defaultUserAgent = "PlaceholderAppUA/3.0",
        )
        assertEquals("PlaceholderAppUA/3.0", missingUa.headers["User-Agent"])
        assertEquals("*/*", missingUa.headers["Accept"])
        assertNull(missingUa.referer)

        val appDefault = PhoneRequestHeaders.prepare(headers = mapOf("Accept" to "*/*"), referer = null)
        assertEquals(USER_AGENT, appDefault.headers["User-Agent"])
        assertNull(appDefault.referer)

        val rendered = result.toString()
        assertEquals(
            "PhoneHeadersPrepared(headerCount=3, hasReferer=true, droppedHeaders=0)",
            rendered,
        )
        listOf("media.example", "watch/page", "PlaceholderUA", "keep-placeholder-value", "User-Agent", "X-Custom")
            .forEach { forbidden -> assertFalse(forbidden, rendered.contains(forbidden)) }
    }

    @Test
    fun header_referer_wins_field_and_absent_header_uses_field() {
        val headerWins = PhoneRequestHeaders.prepare(
            headers = mapOf(
                "Referer" to "https://media.example/header-watch",
                "X-Keep" to "value",
            ),
            referer = "https://media.example/field-watch",
        )
        assertEquals("https://media.example/header-watch", headerWins.referer)
        assertFalse(headerWins.headers.keys.any { it.equals("referer", ignoreCase = true) })
        assertEquals(mapOf("X-Keep" to "value", "User-Agent" to USER_AGENT), headerWins.headers)

        val lowerHeaderWins = PhoneRequestHeaders.prepare(
            headers = mapOf("referer" to "https://media.example/lower-header"),
            referer = "https://media.example/field",
        )
        assertEquals("https://media.example/lower-header", lowerHeaderWins.referer)
        assertFalse(lowerHeaderWins.headers.keys.any { it.equals("referer", ignoreCase = true) })

        val fieldOnly = PhoneRequestHeaders.prepare(
            headers = mapOf("X-Keep" to "value"),
            referer = "https://media.example/field",
        )
        assertEquals("https://media.example/field", fieldOnly.referer)
        assertEquals(mapOf("X-Keep" to "value", "User-Agent" to USER_AGENT), fieldOnly.headers)

        val invalidHeaderFallsBackToField = PhoneRequestHeaders.prepare(
            headers = mapOf("Referer" to "https://user:pass@media.example/page"),
            referer = "https://media.example/field",
        )
        assertEquals("https://media.example/field", invalidHeaderFallsBackToField.referer)
        assertTrue(invalidHeaderFallsBackToField.droppedHeaders >= 1)

        val invalidBoth = PhoneRequestHeaders.prepare(
            headers = mapOf("Referer" to "", "Accept" to "*/*"),
            referer = "http://localhost/page",
        )
        assertNull(invalidBoth.referer)
        assertEquals(mapOf("Accept" to "*/*", "User-Agent" to USER_AGENT), invalidBoth.headers)
    }

    @Test
    fun case_duplicate_names_keep_last_effective_upstream_winner() {
        val result = PhoneRequestHeaders.prepare(
            headers = linkedMapOf(
                "User-Agent" to "PlaceholderOne/1.0",
                "user-agent" to "PlaceholderTwo/2.0",
                "X-Test" to "one",
                "x-test" to "two",
                "Referer" to "https://media.example/first",
                "referer" to "https://media.example/second",
                "Origin" to "https://media.example/origin-one",
                "ORIGIN" to "https://media.example/origin-two",
            ),
            referer = "https://media.example/field",
        )
        assertEquals("PlaceholderTwo/2.0", result.headers["user-agent"])
        assertFalse(result.headers.containsKey("User-Agent"))
        assertEquals("two", result.headers["x-test"])
        assertFalse(result.headers.containsKey("X-Test"))
        assertEquals("https://media.example/origin-two", result.headers["ORIGIN"])
        assertFalse(result.headers.containsKey("Origin"))
        assertEquals("https://media.example/second", result.referer)
        assertFalse(result.headers.keys.any { it.equals("referer", ignoreCase = true) })
        assertEquals(0, result.droppedHeaders)
    }

    @Test
    fun credentials_and_noncredential_headers_are_preserved_without_lookup() {
        val headers = linkedMapOf(
            "Cookie" to "session=placeholder-cookie-secret",
            "sEt-CoOkIe" to "placeholder-set-cookie",
            "Authorization" to "Bearer placeholder-auth-secret",
            "Proxy-Authorization" to "Basic placeholder-proxy-secret",
            "Range" to "bytes=0-",
            "X-Requested-With" to "XMLHttpRequest",
            "Sec-Fetch-Dest" to "empty",
            "Origin" to "https://media.example",
            "User-Agent" to "PlaceholderUA/1.0",
        )
        val (result, logs) = captureLogs { PhoneRequestHeaders.prepare(headers) }
        assertEquals(headers, result.headers)
        assertEquals(0, result.droppedHeaders)
        assertEquals("", logs)
        val rendered = result.toString()
        listOf(
            "session=", "placeholder-cookie-secret", "Bearer ", "Basic ",
            "placeholder-auth-secret", "placeholder-proxy-secret", "Cookie", "Authorization",
            "Range", "media.example",
        ).forEach { forbidden -> assertFalse(forbidden, rendered.contains(forbidden)) }
    }

    @Test
    fun illegal_headers_are_dropped_individually_and_link_material_survives() {
        val valid = linkedMapOf(
            "User-Agent" to "PlaceholderUA/1.0",
            "Accept" to "*/*",
            "X-Keep" to "keep-value",
        )
        val invalid = listOf(
            "nul control" to mapOf("X-Test" to "bad\u0000value"),
            "crlf" to mapOf("X-Test" to "bad\r\nInjected: yes"),
            "cr-only" to mapOf("X-Test" to "bad\rvalue"),
            "lf-only" to mapOf("X-Test" to "bad\nvalue"),
            "tab" to mapOf("X-Test" to "bad\tvalue"),
            "del" to mapOf("X-Test" to "bad\u007Fvalue"),
            "non ascii value" to mapOf("X-Test" to "caf\u00E9"),
            "bad name space" to mapOf("Bad Name" to "value"),
            "bad name non ascii" to mapOf("X-\u00DC" to "value"),
            "bad name token" to mapOf("X-Test(value)" to "value"),
            "empty name" to mapOf("" to "value"),
            "name too long" to mapOf("a".repeat(33) to "value"),
            "value too long" to mapOf("X-Test" to "v".repeat(4097)),
            "referer userinfo" to mapOf("Referer" to "https://user:placeholder-pass@media.example/page"),
            "referer blank" to mapOf("Referer" to "   "),
            "origin userinfo" to mapOf("Origin" to "https://user:placeholder-pass@media.example/page"),
            "origin blank" to mapOf("Origin" to ""),
            "origin noncanonical null" to mapOf("Origin" to "Null"),
            "referer android app" to mapOf("Referer" to "android-app://com.example/page"),
            "referer file" to mapOf("Referer" to "file:///local/x.html"),
            "referer localhost" to mapOf("Referer" to "http://localhost/page"),
            "origin localhost" to mapOf("Origin" to "http://localhost/page"),
            "referer unicode path" to mapOf("Referer" to "https://media.example/p/\u00E9"),
        )
        for ((label, badHeaders) in invalid) {
            val merged = LinkedHashMap(valid)
            merged.putAll(badHeaders)
            val result = PhoneRequestHeaders.prepare(merged)
            assertTrue("$label must report dropped header", result.droppedHeaders >= 1)
            assertFalse("$label must not forward bad header", result.headers.keys.any { key ->
                badHeaders.keys.any { it.equals(key, ignoreCase = true) }
            })
            assertEquals("$label keeps valid headers", valid, result.headers)
            val rendered = result.toString()
            listOf("placeholder-pass", "placeholder-secret", "caf\u00E9", "Bad Name", "X-Test(value)", "file:///", "localhost")
                .forEach { forbidden -> assertFalse("$label leaked $forbidden", rendered.contains(forbidden)) }
        }

        val originNull = PhoneRequestHeaders.prepare(mapOf("oRiGiN" to "null", "Accept" to "*/*"))
        assertEquals("null", originNull.headers["oRiGiN"])
        assertEquals(
            mapOf("oRiGiN" to "null", "Accept" to "*/*", "User-Agent" to USER_AGENT),
            originNull.headers,
        )
    }

    @Test
    fun header_cap_keeps_upstream_user_agent_and_never_requires_phone_for_headers() {
        val maxEntriesWithUserAgent = linkedMapOf("User-Agent" to "PlaceholderUA/1.0").apply {
            putAll((1..63).associate { "X-H$it" to "value-$it" })
        }
        val maxPrepared = PhoneRequestHeaders.prepare(
            headers = maxEntriesWithUserAgent,
            referer = null,
            defaultUserAgent = "PlaceholderAppUA/1.0",
        )
        assertEquals(64, maxPrepared.headers.size)
        assertEquals("PlaceholderUA/1.0", maxPrepared.headers["User-Agent"])
        assertEquals(0, maxPrepared.droppedHeaders)

        val overflow = linkedMapOf<String, String>().apply {
            putAll((1..65).associate { "X-H$it" to "value-$it" })
        }
        val capped = PhoneRequestHeaders.prepare(overflow)
        assertEquals(64, capped.headers.size)
        assertEquals(USER_AGENT, capped.headers["User-Agent"])
        assertEquals(2, capped.droppedHeaders)

        val overflowWithLateUa = linkedMapOf<String, String>().apply {
            putAll((1..65).associate { "X-H$it" to "value-$it" })
            put("User-Agent", "PlaceholderLateUA/1.0")
        }
        val keptUa = PhoneRequestHeaders.prepare(overflowWithLateUa)
        assertEquals(64, keptUa.headers.size)
        assertEquals("PlaceholderLateUA/1.0", keptUa.headers["User-Agent"])
        assertEquals(2, keptUa.droppedHeaders)
    }

    @Test
    fun subresource_headers_preserve_valid_referer_header_and_drop_only_illegal_headers() {
        val result = PhoneRequestHeaders.prepareSubresource(
            linkedMapOf(
                "Referer" to "https://media.example/embed",
                "Cookie" to "session=placeholder-sub",
                "Authorization" to "Bearer placeholder-sub-auth",
                "X-Bad" to "line\r\nInjected: yes",
                "X-Keep" to "keep",
            ),
        )
        assertEquals("https://media.example/embed", result.headers["Referer"])
        assertEquals("session=placeholder-sub", result.headers["Cookie"])
        assertEquals("Bearer placeholder-sub-auth", result.headers["Authorization"])
        assertEquals("keep", result.headers["X-Keep"])
        assertFalse(result.headers.containsKey("X-Bad"))
        assertEquals(1, result.droppedHeaders)
        assertNull(result.referer)
        // Same HTTP request semantics as a link referer header: no header drop for valid referer.
        val referer = PhoneRequestHeaders.prepare(
            headers = mapOf("Referer" to "https://media.example/embed"),
            referer = null,
        )
        assertEquals("https://media.example/embed", referer.referer)
        assertFalse(referer.headers.keys.any { it.equals("referer", ignoreCase = true) })
    }
}
