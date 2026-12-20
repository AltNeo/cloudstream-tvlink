package com.lagradost.cloudstream3.lanlink.pairing

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PairingUriTest {
    private val invite = object : PairingInvite {
        override val host = "192.0.2.10"
        override val port = 46910
        override val keyId = ByteArray(16) { (it + 1).toByte() }
        override val secret = ByteArray(32) { (it + 3).toByte() }
        override val expiresAtMillis = 1_800_000_060_000L
        override val name = "Living Room TV"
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
        val ipv6 = object : PairingInvite by invite { override val host = "2001:db8::1" }
        val ipv6Decoded = DefaultPairingUriCodec.parse(DefaultPairingUriCodec.encode(ipv6), invite.expiresAtMillis - 1)
        assertEquals(ipv6.host, ipv6Decoded?.host)
    }

    @Test
    fun pairing_uri_rejects_invalid_or_expired() {
        val encoded = DefaultPairingUriCodec.encode(invite)
        val now = invite.expiresAtMillis - 1
        assertNull(DefaultPairingUriCodec.parse(encoded, invite.expiresAtMillis))
        assertNull(DefaultPairingUriCodec.parse(encoded + "&h=tv.example", now))
        assertNull(DefaultPairingUriCodec.parse(encoded.replace("cstvlink://pair", "https://tv.example"), now))
        assertNull(DefaultPairingUriCodec.parse(encoded.replace("p=46910", "p=0"), now))
        assertNull(DefaultPairingUriCodec.parse("not a pairing invitation", now))
    }
}
