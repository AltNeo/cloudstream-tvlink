package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkDeviceNameTest {
    @Test
    fun phone_name_prefers_global_setting_then_model_and_falls_back() {
        assertEquals("device_name", TvLinkDeviceName.SETTINGS_KEY)
        assertEquals("Configured Phone", TvLinkDeviceName.choose("Configured Phone", "Pixel 9"))
        assertEquals("Pixel 9", TvLinkDeviceName.choose(null, "Pixel 9"))
        assertEquals("Pixel 9", TvLinkDeviceName.choose("  \u200B  ", "Pixel 9"))
        assertEquals("Phone", TvLinkDeviceName.choose("", ""))
        assertEquals("Phone", TvLinkDeviceName.choose(null, null))
    }

    @Test
    fun phone_name_is_cleaned_bounded_like_offer_phone_name() {
        assertEquals("Pixel 9", TvLinkDeviceName.clean("Pixel 9"))
        assertEquals("AB", TvLinkDeviceName.clean("A\u0000\u202EB"))
        assertEquals("Phone", TvLinkDeviceName.clean(" \u200B \n "))
        val longAscii = TvLinkDeviceName.clean("x".repeat(500))
        assertEquals(TvLinkDeviceName.MAX_UTF8_BYTES, longAscii.toByteArray(Charsets.UTF_8).size)
        assertEquals("x".repeat(TvLinkDeviceName.MAX_UTF8_BYTES), longAscii)
        val longUnicode = TvLinkDeviceName.clean("\u4f60".repeat(200))
        assertTrue(longUnicode.toByteArray(Charsets.UTF_8).size <= TvLinkDeviceName.MAX_UTF8_BYTES)
        assertTrue(longUnicode.isNotEmpty())
        val hostile = "Hostile\u0000\u202E" + "z".repeat(400)
        val cleaned = TvLinkDeviceName.clean(hostile)
        assertEquals(TvLinkDeviceName.MAX_UTF8_BYTES, cleaned.toByteArray(Charsets.UTF_8).size)
        assertFalse(cleaned.contains('\u0000'))
        assertFalse(cleaned.contains('\u202E'))
        // The exact same cleaned value is accepted by ProfileBindingOffer.phoneName on the wire.
        val offer = ProfileBindingOffer("request-1", 0, "Profile", cleaned)
        val decoded = WireCodec.decode(
            WireCodec.encode(WireCodec.profileBindingOfferEnvelope(offer, 1L)),
        ) as WireMessage.Known
        assertEquals(cleaned, (decoded.payload as ProfileBindingOffer).phoneName)
    }
}
