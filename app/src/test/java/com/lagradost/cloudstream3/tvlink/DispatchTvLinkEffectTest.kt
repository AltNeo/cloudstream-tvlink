package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PairingUriCodec
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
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
import org.junit.Assert.assertTrue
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
    fun pairing_effect_accepts_before_expiry_and_rejects_at_expiry() = runBlocking {
        val valid = RecordingActions()
        valid.pairResult.complete("tv-1")
        val accepted = dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), valid) { 1_999 }
        assertEquals("tv-1", (accepted as TvLinkUiEvent.PairingFinished).peerId)
        assertTrue(valid.pairStarted.isCompleted)

        val expired = RecordingActions()
        expired.pairResult.complete("unexpected")
        val rejected = dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), expired) { 602_000 }
        assertNull((rejected as TvLinkUiEvent.PairingFinished).peerId)
        assertEquals(TvLinkPairingFailure.CODE_EXPIRED, (rejected as TvLinkUiEvent.PairingFinished).failure)
        assertFalse(expired.pairStarted.isCompleted)
    }

    @Test
    fun pairing_effect_rejects_invalid_invites_before_connecting() = runBlocking {
        val actions = RecordingActions()
        actions.pairResult.complete("unexpected")
        val event = dispatchTvLinkEffect(TvLinkUiEffect.PairUri("https://tv.example"), actions) { 1_000 }
        assertNotNull(event)
        assertNull((event as TvLinkUiEvent.PairingFinished).peerId)
        assertFalse(actions.pairStarted.isCompleted)
    }

    @Test
    fun pairing_effect_clears_an_invite_that_expires_after_parsing() = runBlocking {
        val actions = RecordingActions()
        actions.pairResult.complete("unexpected")
        var now = 1_999L
        val codec = object : PairingUriCodec by DefaultPairingUriCodec {
            var parsed: PairingInvite? = null

            override fun parse(value: String, nowMillis: Long): PairingInvite? =
                DefaultPairingUriCodec.parse(value, nowMillis).also {
                    parsed = it
                    now = 602_000
                }
        }
        val result = dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), actions, codec = codec) { now }
        assertNull((result as TvLinkUiEvent.PairingFinished).peerId)
        assertFalse(actions.pairStarted.isCompleted)
        assertArrayEquals(ByteArray(32), requireNotNull(codec.parsed).secret)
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
    fun pairing_effect_cancels_the_pairing_action_and_releases_owned_resources() = runBlocking {
        val actions = RecordingActions()
        val pending = async {
            dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), actions) { 1_000 }
        }
        val parsed = withTimeout(3_000) { actions.pairStarted.await() }
        assertFalse(actions.socket.isClosed)
        pending.cancelAndJoin()
        assertTrue(actions.pairCancelled)
        assertTrue(actions.socket.isClosed)
        assertArrayEquals(ByteArray(32), parsed.secret)
    }

    @Test
    fun blocking_pairing_actions_run_on_supplied_io_dispatcher() = runBlocking {
        val caller = Thread.currentThread()
        val actions = RecordingActions()
        actions.pairResult.complete("tv-1")
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { dispatcher ->
            val ioThread = executor.submit<Thread> { Thread.currentThread() }.get(3, TimeUnit.SECONDS)
            dispatchTvLinkEffect(TvLinkUiEffect.RequestQr(1), actions, ioDispatcher = dispatcher)
            dispatchTvLinkEffect(TvLinkUiEffect.PairUri(invite), actions, ioDispatcher = dispatcher) { 1_000 }
            val address = ManualEndpoint("198.51.100.7", 46910)
            dispatchTvLinkEffect(TvLinkUiEffect.Reconnect("tv-1", address), actions, ioDispatcher = dispatcher)
            assertEquals(listOf(ioThread, ioThread, ioThread), actions.actionThreads)
            assertFalse(actions.actionThreads.contains(caller))
        }
    }

    @Test
    fun qr_unavailable_maps_to_error_for_current_generation_only() = runBlocking {
        val actions = RecordingActions().apply { qr = null }
        val request = TvLinkUiEffect.RequestQr(8)
        val failed = dispatchTvLinkEffect(request, actions) as TvLinkUiEvent.QrIssueFailed
        assertEquals(8, failed.generation)
        val state = TvLinkUiState(TvLinkUiRole.TV, status = TvLinkUiStatus.CONNECTING, qrGeneration = 8)
        val current = DefaultTvLinkUiReducer.reduce(state, failed).state
        assertEquals(TvLinkUiStatus.ERROR, current.status)
        assertTrue(!current.error.isNullOrBlank())
        val newer = state.copy(qrGeneration = 9)
        assertEquals(newer, DefaultTvLinkUiReducer.reduce(newer, failed).state)
    }

    @Test
    fun settings_effect_preserves_qr_generation_and_both_manual_reconnect_outcomes() = runBlocking {
        val actions = RecordingActions()
        val qr = dispatchTvLinkEffect(TvLinkUiEffect.RequestQr(8), actions) as TvLinkUiEvent.QrIssued
        assertEquals(8, qr.generation)
        assertSame(actions.qr, qr.payload)

        val address = ManualEndpoint("198.51.100.7", 46910)
        for (succeeded in listOf(false, true)) {
            actions.reconnectResult = succeeded
            val result = dispatchTvLinkEffect(TvLinkUiEffect.Reconnect("tv-1", address), actions)
            assertEquals("tv-1" to address, actions.reconnectTarget)
            assertEquals(succeeded, (result as TvLinkUiEvent.ReconnectFinished).ready)
        }
    }

    @Test
    fun pairing_request_and_effect_to_string_do_not_reveal_raw_uri() {
        val renderings = listOf(TvLinkUiEvent.SubmitPairUri(invite), TvLinkUiEffect.PairUri(invite))
            .map(Any::toString)
        renderings.forEach {
            assertFalse(it.contains(invite))
            assertFalse(it.contains("cstvlink://"))
            assertFalse(it.contains("07".repeat(32)))
        }
    }

    private class RecordingActions : TvLinkPairingActions {
        var qr: TvLinkQrPayload? = TvLinkQrPayload("fixture")
        val pairStarted = CompletableDeferred<PairingInvite>()
        val pairResult = CompletableDeferred<String?>()
        val socket = Socket()
        val actionThreads = mutableListOf<Thread>()
        var pairCancelled = false
        var reconnectTarget: Pair<String, ManualEndpoint>? = null
        var reconnectResult = false

        override suspend fun issueQr(): TvLinkQrPayload? {
            actionThreads += Thread.currentThread()
            return qr
        }

        override suspend fun pair(invite: PairingInvite): String? = try {
            actionThreads += Thread.currentThread()
            pairStarted.complete(invite)
            pairResult.await()
        } catch (error: CancellationException) {
            pairCancelled = true
            throw error
        } finally {
            socket.close()
        }

        override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean {
            actionThreads += Thread.currentThread()
            reconnectTarget = peerId to endpoint
            return reconnectResult
        }
    }

    private companion object {
        val invite = "cstvlink://pair?h=192.0.2.14&p=46910&kid=${"03".repeat(16)}" +
            "&psk=${"07".repeat(32)}&exp=2000&n=Living%20Room%20TV"
    }
}
