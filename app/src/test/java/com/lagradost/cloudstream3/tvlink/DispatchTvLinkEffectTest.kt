package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DispatchTvLinkEffectTest {
    @Test
    fun pairing_effect_parses_uri_and_waits_for_authenticated_result() = runBlocking {
        val actions = RecordingActions()
        val pending = async {
            dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), actions) { 1_000 }
        }
        val parsed = withTimeout(3_000) { actions.pairStarted.await() }
        assertEquals("192.0.2.14", parsed.host)
        assertEquals(46910, parsed.port)
        assertArrayEquals(ByteArray(32) { 7 }, parsed.secret)
        assertFalse(pending.isCompleted)

        actions.pairResult.complete("tv-1")
        val event = pending.await() as TvLinkUiEvent.PairingFinished
        assertEquals("tv-1", event.peerId)
        assertArrayEquals(ByteArray(32), parsed.secret)
    }

    @Test
    fun pairing_effect_rejects_expired_and_invalid_invites_before_connecting() = runBlocking {
        for (value in listOf(invite, "https://tv.example")) {
            val actions = RecordingActions()
            val event = dispatchTvLinkEffect(TvLinkUiEffect.PairUri(value), actions) { 2_000 }
            assertNotNull(event)
            assertNull((event as TvLinkUiEvent.PairingFinished).peerId)
            assertFalse(actions.pairStarted.isCompleted)
        }
    }

    @Test
    fun pairing_effect_closes_invite_even_when_pairing_is_rejected() = runBlocking {
        val actions = RecordingActions()
        actions.pairResult.complete(null)
        val event = dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), actions) { 1_000 }
        assertNull((event as TvLinkUiEvent.PairingFinished).peerId)
        assertArrayEquals(ByteArray(32), withTimeout(3_000) { actions.pairStarted.await() }.secret)
    }

    @Test
    fun pairing_effect_closes_invite_when_screen_cancels_pending_work() = runBlocking {
        val actions = RecordingActions()
        val pending = async {
            dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), actions) { 1_000 }
        }
        val parsed = withTimeout(3_000) { actions.pairStarted.await() }
        pending.cancelAndJoin()
        assertArrayEquals(ByteArray(32), parsed.secret)
    }

    @Test
    fun settings_effect_preserves_qr_generation_and_manual_peer_pin() = runBlocking {
        val actions = RecordingActions()
        val qr = dispatchTvLinkEffect(TvLinkUiEffect.RequestQr(8), actions) as TvLinkUiEvent.QrIssued
        assertEquals(8, qr.generation)
        assertSame(actions.qr, qr.payload)

        val address = ManualEndpoint("198.51.100.7", 46910)
        val result = dispatchTvLinkEffect(TvLinkUiEffect.Reconnect("tv-1", address), actions)
        assertEquals("tv-1" to address, actions.reconnectTarget)
        assertFalse((result as TvLinkUiEvent.ReconnectFinished).ready)
    }

    private class RecordingActions : TvLinkPairingActions {
        val qr = TvLinkQrPayload("fixture")
        val pairStarted = CompletableDeferred<PairingInvite>()
        val pairResult = CompletableDeferred<String?>()
        var reconnectTarget: Pair<String, ManualEndpoint>? = null

        override suspend fun issueQr(): TvLinkQrPayload = qr
        override suspend fun pair(invite: PairingInvite): String? {
            pairStarted.complete(invite)
            return pairResult.await()
        }
        override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean {
            reconnectTarget = peerId to endpoint
            return false
        }
    }

    private companion object {
        val invite = "cstvlink://pair?h=192.0.2.14&p=46910&kid=${"03".repeat(16)}" +
            "&psk=${"07".repeat(32)}&exp=2000&n=Living%20Room%20TV"
    }
}
