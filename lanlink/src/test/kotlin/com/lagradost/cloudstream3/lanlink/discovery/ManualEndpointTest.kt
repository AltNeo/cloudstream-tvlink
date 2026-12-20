package com.lagradost.cloudstream3.lanlink.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManualEndpointTest {
    @Test
    fun manual_endpoint_accepts_numeric_addresses() {
        val parser = DefaultManualEndpointParser
        assertEquals(ManualEndpoint("192.0.2.10", 46910), parser.parse("192.0.2.10"))
        assertEquals(ManualEndpoint("198.51.100.8", 1234), parser.parse("198.51.100.8:1234"))
        assertEquals(ManualEndpoint("2001:db8::1", 46910), parser.parse("[2001:db8::1]"))
        assertEquals(ManualEndpoint("::1", 65535), parser.parse("[::1]:65535"))
    }

    @Test
    fun manual_endpoint_rejects_ambiguous_input() {
        val parser = DefaultManualEndpointParser
        for (value in listOf(
            "", " 192.0.2.10", "192.0.2.10 ", "tv.example", "https://192.0.2.1",
            "user@tv.example", "192.0.2.1/path", "192.0.2.256",
            "192.0.2", "192.00.2.1", "192.0.2.1:0", "192.0.2.1:65536", "192.0.2.1:port",
            "2001:db8::1", "[2001:db8::1", "[2001:db8::1]:",
            "[2001:db8::1]/64", "[not-ipv6]:1234",
        )) {
            assertNull(value, parser.parse(value))
        }
        // Construct a synthetic zone suffix on a documentation-only address.
        val documentationAddress = "[2001:db8::1]"
        assertNull(parser.parse(documentationAddress.dropLast(1) + "%zone]"))
        val dottedDocumentationAddress = "192.0.2.1"
        assertNull(parser.parse("[$dottedDocumentationAddress::]"))
    }
}
