package com.lagradost.cloudstream3.lanlink.wire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemoteWireTest {
    private fun roundTrip(envelope: WireEnvelope): Any {
        val text = WireCodec.encode(envelope)
        val decoded = WireCodec.decode(text)
        return (decoded as WireMessage.Known).payload
    }

    @Test fun every_remote_type_round_trips() {
        assertEquals(RemoteKey(5, RemoteKeyCode.playPause, RemoteKeyPhase.hold),
            roundTrip(WireCodec.remoteKeyEnvelope(RemoteKey(5, RemoteKeyCode.playPause, RemoteKeyPhase.hold), 1)))
        assertEquals(RemoteText(2, 9, "日本語 search"), roundTrip(WireCodec.remoteTextEnvelope(RemoteText(2, 9, "日本語 search"), 2)))
        assertEquals(RemoteSubmit(2, 10), roundTrip(WireCodec.remoteSubmitEnvelope(RemoteSubmit(2, 10), 3)))
        val status = RemoteStatus(3, front = true, volume = true, edit = RemoteEdit(4, false, false, "search", "Search", "abc"))
        assertEquals(status, roundTrip(WireCodec.remoteStatusEnvelope(status, 4)))
    }

    @Test fun password_status_never_carries_text_and_to_string_never_echoes() {
        try {
            WireCodec.remoteStatusEnvelope(RemoteStatus(1, true, edit = RemoteEdit(1, password = true, text = "hunter2")), 1)
            fail("password text must be refused")
        } catch (_: WireFormatException) {
        }
        val shown = RemoteText(1, 1, "secret-text").toString() + RemoteEdit(1, true).toString()
        assertTrue(!shown.contains("secret"))
    }

    @Test fun oversized_or_nul_text_is_refused() {
        try { WireCodec.remoteTextEnvelope(RemoteText(1, 1, "a".repeat(501)), 1); fail() } catch (_: WireFormatException) {}
        try { WireCodec.remoteTextEnvelope(RemoteText(1, 1, "a\u0000b"), 1); fail() } catch (_: WireFormatException) {}
        WireCodec.remoteTextEnvelope(RemoteText(1, 1, "a".repeat(500)), 1) // limit itself is fine
    }

    @Test fun unknown_future_types_stay_ignored() {
        val raw = """{"v":1,"seq":1,"t":"RemoteSomethingNew","body":{}}"""
        assertTrue(WireCodec.decode(raw) is WireMessage.Ignore)
    }
}
