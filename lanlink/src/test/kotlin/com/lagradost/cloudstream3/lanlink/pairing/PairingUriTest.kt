package com.lagradost.cloudstream3.lanlink.pairing

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingUriTest {
    private val invite = object : PairingInvite {
        override val host = "192.0.2.10"
        override val port = 46910
        override val keyId = ByteArray(16) { (it + 1).toByte() }
        override val secret = ByteArray(32) { (it + 3).toByte() }
        override val expiresAtMillis = 1_800_000_060_000L
        override val name = "Living Room TV"
        override fun close() = Unit
    }

    @Test
    fun pairing_uri_round_trip() {
        val encoded = DefaultPairingUriCodec.encode(invite)
        val decoded = DefaultPairingUriCodec.parse(encoded, invite.expiresAtMillis - 1)
        assertNotNull(decoded)
        assertEquals(invite.host, decoded!!.host)
        assertEquals(invite.port, decoded.port)
        assertEquals(invite.name, decoded.name)
        assertEquals(invite.expiresAtMillis, decoded.expiresAtMillis)
        assertArrayEquals(invite.keyId, decoded.keyId)
        assertArrayEquals(invite.secret, decoded.secret)
        val expected = decoded.secret.copyOf()
        decoded.secret.fill(0)
        assertArrayEquals(expected, decoded.secret)
        assertFalse(decoded.toString().contains(encoded))
        assertFalse(decoded.toString().contains(hex(invite.secret)))
        assertFalse(decoded.toString().contains(hex(invite.keyId)))
        assertFalse(decoded.toString().contains(invite.host))
        decoded.close()
        assertTrue(decoded.secret.all { it == 0.toByte() })
        val ipv6 = object : PairingInvite by invite { override val host = "2001:db8::1" }
        val ipv6Decoded = DefaultPairingUriCodec.parse(DefaultPairingUriCodec.encode(ipv6), invite.expiresAtMillis - 1)
        assertEquals(ipv6.host, ipv6Decoded?.host)
    }

    @Test
    fun pairing_uri_rejects_invalid_or_expired() {
        val encoded = DefaultPairingUriCodec.encode(invite)
        val now = invite.expiresAtMillis - 1
        assertNull(DefaultPairingUriCodec.parse(encoded, invite.expiresAtMillis + 600_000))
        assertNull(DefaultPairingUriCodec.parse(encoded + "&h=tv.example", now))
        assertNull(DefaultPairingUriCodec.parse(encoded.replace("cstvlink://pair", "https://tv.example"), now))
        assertNull(DefaultPairingUriCodec.parse(encoded.replace("p=46910", "p=0"), now))
        assertNull(DefaultPairingUriCodec.parse("not a pairing invitation", now))
    }

    @Test
    fun pairing_uri_rejects_malformed_fields_and_unsafe_names() {
        val encoded = DefaultPairingUriCodec.encode(invite)
        val now = invite.expiresAtMillis - 1
        assertNull(DefaultPairingUriCodec.parse(encoded + "&extra=value", now))
        assertNull(DefaultPairingUriCodec.parse(encoded + "#fragment", now))
        assertNull(DefaultPairingUriCodec.parse(encoded + "?extra", now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "psk") { it.uppercase() }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "psk") { it.dropLast(2) }, now))
        assertNull(DefaultPairingUriCodec.parse(remove(encoded, "kid"), now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "h") { "tv.example" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "h") { "192.00.2.10" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "h") { "%5B2001%3Adb8%3A%3A1%5D" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "h") { "2001%3Adb8%3A%3A%3A1" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "%FF" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "%0A" }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "%E2%80%AE" }, now))
    }

    @Test
    fun pairing_uri_enforces_length_and_ttl_before_decoding() {
        val encoded = DefaultPairingUriCodec.encode(invite)
        val now = invite.expiresAtMillis - 1
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "x".repeat(513) }, now))
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "x".repeat(65) }, now))
        assertNull(DefaultPairingUriCodec.parse(encoded, invite.expiresAtMillis - 900_001))
        val longName = object : PairingInvite by invite { override val name = "x".repeat(65) }
        assertThrows(IllegalArgumentException::class.java) { DefaultPairingUriCodec.encode(longName) }
    }

    @Test
    fun pairing_uri_canonicalizes_ipv6_without_dns() {
        val ipv6 = object : PairingInvite by invite { override val host = "2001:0DB8:0:0:0:0:0:1" }
        val encoded = DefaultPairingUriCodec.encode(ipv6)
        assertTrue(encoded.contains("h=2001%3Adb8%3A%3A1"))
        assertEquals("2001:db8::1", DefaultPairingUriCodec.parse(encoded, invite.expiresAtMillis - 1)?.host)
    }

    @Test
    fun pairing_uri_accepts_exact_limits_and_rejects_multibyte_overflow() {
        val now = invite.expiresAtMillis - 300_000
        val exactName = "€".repeat(21) + "a"
        val exact = object : PairingInvite by invite { override val name = exactName }
        val encoded = DefaultPairingUriCodec.encode(exact)
        assertEquals(exactName, DefaultPairingUriCodec.parse(encoded, now)?.name)
        val tooLong = object : PairingInvite by invite { override val name = "€".repeat(22) }
        assertThrows(IllegalArgumentException::class.java) { DefaultPairingUriCodec.encode(tooLong) }
        assertNull(DefaultPairingUriCodec.parse(change(encoded, "n") { "%E2%82%AC".repeat(22) }, now))

        val padded = change(encoded, "exp") { "0".repeat(512 - encoded.length) + it }
        assertEquals(512, padded.length)
        assertNotNull(DefaultPairingUriCodec.parse(padded, now))
    }

    @Test
    fun pairing_uri_fixture_mutates_first_and_later_fields() {
        val sample = "cstvlink://pair?h=tv.example&p=1234"
        assertEquals("cstvlink://pair?h=other.example&p=1234", change(sample, "h") { "other.example" })
        assertEquals("cstvlink://pair?h=tv.example&p=42", change(sample, "p") { "42" })
        assertEquals("cstvlink://pair?p=1234", remove(sample, "h"))
    }

    @Test
    fun pairing_uri_phone_tolerates_ten_minutes_clock_skew_both_ways() {
        val now = 1_800_000_060_000L
        val freshExpiry = now + 300_000L + 1_300L // TV clock 1.3 s ahead of phone clock
        assertNotNull(DefaultPairingUriCodec.parse(uriWithExpiry(freshExpiry), now))
        assertNotNull(DefaultPairingUriCodec.parse(uriWithExpiry(now + 300_000L), now))
        assertNotNull(DefaultPairingUriCodec.parse(uriWithExpiry(now + 900_000L), now))
        assertNull(DefaultPairingUriCodec.parse(uriWithExpiry(now + 900_001L), now))
        assertNotNull(DefaultPairingUriCodec.parse(uriWithExpiry(now - 600_000L + 1L), now))
        assertNull(DefaultPairingUriCodec.parse(uriWithExpiry(now - 600_000L), now))
        assertNotNull(DefaultPairingUriCodec.parse(uriWithExpiry(now - 1_300L), now))
        assertNotNull(DefaultPairingUriCodec.parse(uriWithExpiry(now), now))
        assertFalse(isPairingUriExpiryAcceptable(Long.MIN_VALUE, Long.MIN_VALUE))
        assertTrue(isPairingUriExpiryAcceptable(Long.MAX_VALUE, Long.MAX_VALUE))
        assertTrue(isPairingUriExpiryAcceptable(Long.MAX_VALUE, Long.MAX_VALUE - 60_000L))
        assertFalse(isPairingUriExpiryAcceptable(Long.MIN_VALUE + 1, Long.MIN_VALUE + 600_001L))
    }

    private fun uriWithExpiry(expiresAtMillis: Long): String =
        "cstvlink://pair?h=192.0.2.14&p=46910&kid=${"03".repeat(16)}" +
            "&psk=${"07".repeat(32)}&exp=$expiresAtMillis&n=Living%20Room%20TV"

    private fun change(uri: String, field: String, update: (String) -> String): String {
        val scheme = uri.substringBefore('?') + "?"
        return scheme + uri.substringAfter('?').split('&').joinToString("&") { part ->
            val prefix = "$field="
            if (part.startsWith(prefix)) prefix + update(part.removePrefix(prefix)) else part
        }
    }

    private fun remove(uri: String, field: String): String =
        uri.substringBefore('?') + "?" + uri.substringAfter('?').split('&')
            .filterNot { it.startsWith("$field=") }.joinToString("&")

    private fun hex(value: ByteArray): String = value.joinToString("") { "%02x".format(it.toInt() and 255) }
}
