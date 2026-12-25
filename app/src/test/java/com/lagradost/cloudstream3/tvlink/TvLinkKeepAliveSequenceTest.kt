package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkKeepAliveSequenceTest {
    @Test
    fun mixed_real_and_keepalive_envelopes_are_strictly_monotonic_and_real_frames_accepted_both_ways() {
        // TV -> phone direction: production ReceiverSessionTransport owns sequence + lock.
        val tvEnvelopes = ArrayList<WireEnvelope>()
        val tvSession = ReceiverSessionTransport(
            canonicalSession = Any(),
            authenticatedPeerId = "peer-1",
            sessionToken = "token-1",
            sessionGeneration = 1L,
            sendEnvelope = { envelope ->
                tvEnvelopes += envelope
                true
            },
            liveCheck = { true },
            authorizePlayCheck = { true },
        )
        val snapshot1 = PlayerSnapshot(
            playerGen = "gen-1",
            seq = 1L,
            active = true,
            playing = true,
            positionMs = 1_000L,
            durationMs = 300_000L,
            title = "The Salt Line",
            capabilities = listOf("playPause", "seek"),
        )
        val snapshot2 = snapshot1.copy(seq = 2L, positionMs = 2_000L)
        assertTrue(tvSession.sendPlayerSnapshot(snapshot1))
        assertTrue(tvSession.sendKeepAlive())
        assertTrue(tvSession.sendPlayerSnapshot(snapshot2))
        assertTrue(tvSession.sendKeepAlive())
        assertEquals(listOf(1L, 2L, 3L, 4L), tvEnvelopes.map { it.seq })
        val decodedTv = tvEnvelopes.map { envelope ->
            WireCodec.decode(WireCodec.encode(envelope))
        }
        assertTrue(decodedTv[0] is WireMessage.Known)
        assertEquals(snapshot1, (decodedTv[0] as WireMessage.Known).payload)
        assertEquals(WireMessage.Ignore, decodedTv[1])
        assertTrue(decodedTv[2] is WireMessage.Known)
        assertEquals(snapshot2, (decodedTv[2] as WireMessage.Known).payload)
        assertEquals(WireMessage.Ignore, decodedTv[3])

        // phone -> TV direction: production outbox shares sequence + lock between real and keepalive.
        val phoneLock = Any()
        val phoneFrames = ArrayList<ByteArray>()
        val outbox = TvLinkEnvelopeOutbox(
            lock = phoneLock,
            isClosed = { false },
            write = { bytes ->
                phoneFrames += bytes
                true
            },
        )
        val command1 = PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)
        val command2 = PlayerCommand("cmd-2", "gen-1", PlayerAction.play)
        assertTrue(outbox.send { seq -> WireCodec.playerCommandEnvelope(command1, seq) })
        assertTrue(outbox.send { seq -> WireCodec.keepAliveEnvelope(seq) })
        assertTrue(outbox.send { seq -> WireCodec.playerCommandEnvelope(command2, seq) })
        assertTrue(outbox.send { seq -> WireCodec.keepAliveEnvelope(seq) })
        val phoneFramesJson = phoneFrames.map { String(it, Charsets.UTF_8) }
        val phoneSequences = phoneFramesJson.map { json ->
            requireNotNull(Regex("""\"seq\":\s*(-?\d+)""").find(json)) { "missing envelope seq" }
                .groupValues[1].toLong()
        }
        assertEquals("phone real+keepalive sequences share one monotonic stream", listOf(1L, 2L, 3L, 4L), phoneSequences)
        val decodedPhone = phoneFramesJson.map { WireCodec.decode(it) }
        assertTrue(decodedPhone[0] is WireMessage.Known)
        assertEquals(command1, (decodedPhone[0] as WireMessage.Known).payload)
        assertEquals(WireMessage.Ignore, decodedPhone[1])
        assertTrue(decodedPhone[2] is WireMessage.Known)
        assertEquals(command2, (decodedPhone[2] as WireMessage.Known).payload)
        assertEquals(WireMessage.Ignore, decodedPhone[3])
    }
    @Test
    fun outbox_fatal_write_error_closes_session_while_encode_errors_stay_nonfatal() {
        var closed = false
        var fatal = 0
        var writes = 0
        val failing = TvLinkEnvelopeOutbox(
            lock = Any(),
            isClosed = { closed },
            write = {
                writes++
                throw RuntimeException("NetworkOnMainThreadException")
            },
            onFatalWriteError = {
                fatal++
                closed = true
            },
        )
        assertFalse(failing.send { seq -> WireCodec.keepAliveEnvelope(seq) })
        assertEquals(1, fatal)
        assertEquals(1, writes)
        assertTrue(closed)
        assertFalse("closed session never writes again", failing.send { seq -> WireCodec.keepAliveEnvelope(seq) })
        assertEquals(1, writes)

        var encodeFatal = 0
        var encodeWrites = 0
        val encodeFailure = TvLinkEnvelopeOutbox(
            lock = Any(),
            isClosed = { false },
            write = {
                encodeWrites++
                true
            },
            onFatalWriteError = { encodeFatal++ },
        )
        assertFalse(encodeFailure.send { throw com.lagradost.cloudstream3.lanlink.wire.WireFormatException("oversize") })
        assertEquals(0, encodeFatal)
        assertEquals(0, encodeWrites)
        assertTrue(encodeFailure.send { seq -> WireCodec.keepAliveEnvelope(seq) })
        assertEquals(1, encodeWrites)
    }

}
