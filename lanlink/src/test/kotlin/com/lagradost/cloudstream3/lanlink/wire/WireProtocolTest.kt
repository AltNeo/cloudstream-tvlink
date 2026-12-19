package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WireProtocolTest {
    @Test
    fun wire_hello_bye_round_trip() {
        val hello = Hello("device", "Living Room TV", "1.0", 1, listOf("remote", "sync"))
        val decodedHello = WireCodec.decode(WireCodec.encode(WireCodec.helloEnvelope(hello, 7)))
        assertEquals(hello, (decodedHello as WireMessage.Known).payload)

        val bye = Bye("closed")
        val decodedBye = WireCodec.decode(WireCodec.encode(WireCodec.byeEnvelope(bye, 8)))
        assertEquals(bye, (decodedBye as WireMessage.Known).payload)
    }

    @Test
    fun wire_unknown_type_and_major_mismatch() {
        val unknown = WireEnvelope(1, 1, t = "FutureType", body = JsonObject(emptyMap()))
        assertEquals(WireMessage.Ignore, WireCodec.decode(WireCodec.encode(unknown)))

        val incompatible = Hello("device", "Living Room TV", "1.0", 2, emptyList())
        val result = WireCodec.decode(WireCodec.encode(WireCodec.helloEnvelope(incompatible, 9)))
        assertEquals(Bye("version"), (result as WireMessage.VersionMismatch).bye)
    }

    @Test
    fun wire_rejects_malformed_envelope() {
        val missingEnvelopeBody = """{"v":1,"seq":1,"t":"Hello"}"""
        assertThrowsWireFormat { WireCodec.decode(missingEnvelopeBody) }

        val missingHelloName = """{"v":1,"seq":1,"t":"Hello","body":{"deviceId":"device","appVersion":"1.0","proto":1,"caps":[]}}"""
        assertThrowsWireFormat { WireCodec.decode(missingHelloName) }
    }

    private fun assertThrowsWireFormat(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected malformed wire data to be rejected")
        } catch (_: SerializationException) {
            assertTrue(true)
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message?.isNotBlank() == true)
        }
    }
}
