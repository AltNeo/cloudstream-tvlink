package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkSessionAdaptersTest {
    @Test
    fun receiver_session_adapter_encodes_status_and_fences_with_live_session() {
        val live = AtomicBoolean(true)
        val authorized = AtomicBoolean(true)
        val sent = ArrayList<WireEnvelope>()
        val session = ReceiverSessionTransport(
            canonicalSession = Any(),
            authenticatedPeerId = "phone-1",
            sessionToken = "session-token-1",
            sessionGeneration = 1L,
            sendEnvelope = { envelope ->
                sent += envelope
                live.get()
            },
            liveCheck = { live.get() },
            authorizePlayCheck = { authorized.get() },
        )
        assertTrue(session.isLive())
        assertTrue(session.authorizePlay())
        assertTrue(session.sendStatus(HandoffStatus("handoff-1", HandoffState.RECEIVED)))
        val envelope = sent.single()
        val decoded = WireCodec.decode(WireCodec.encode(envelope)) as WireMessage.Known
        assertEquals("HandoffStatus", decoded.envelope.t)
        assertEquals(HandoffState.RECEIVED, (decoded.payload as HandoffStatus).state)
        assertFalse(session.toString().contains("phone-1"))
        assertFalse(session.toString().contains("session-token-1"))

        val withLive = session.withLive { "ok" }
        assertEquals("ok", withLive)
        assertTrue(session.markClosed())
        assertFalse(session.markClosed())
        assertFalse(session.isLive())
        assertFalse(session.authorizePlay())
        assertFalse(session.sendStatus(HandoffStatus("handoff-1", HandoffState.STARTED)))
        assertNull(session.withLive { "closed" })
    }

    @Test
    fun receiver_session_logs_rejected_status_enum_without_values() {
        val oldSink = TvLinkLog.sink
        val logs = ArrayList<String>()
        TvLinkLog.sink = { logs += it }
        try {
            val session = ReceiverSessionTransport(
                canonicalSession = Any(),
                authenticatedPeerId = "private-phone-id",
                sessionToken = "private-token",
                sessionGeneration = 1L,
                sendEnvelope = { true },
                liveCheck = { true },
                authorizePlayCheck = { true },
            )
            assertTrue(
                session.sendStatus(
                    HandoffStatus(
                        id = "handoff-private-id",
                        state = HandoffState.REJECTED,
                        reason = HandoffReason.busy,
                    ),
                ),
            )
            assertEquals(listOf("handoff reject reason=busy"), logs)
            val allLogs = logs.joinToString("\n")
            listOf("handoff-private-id", "private-phone-id", "private-token")
                .forEach { forbidden -> assertFalse(allLogs.contains(forbidden)) }
        } finally {
            TvLinkLog.sink = oldSink
        }
    }
}
