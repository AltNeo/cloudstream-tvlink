package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkUiControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val backend = FakeBackend()

    @After
    fun tearDown() = scope.cancel()

    private fun controller(role: TvLinkUiRole, ttl: Long = 60_000L) =
        TvLinkUiController(role, backend, scope, Dispatchers.Default, qrTtlMillis = ttl, nowMillis = { 1_000L })

    private suspend fun TvLinkUiController.until(check: (TvLinkUiState) -> Boolean): TvLinkUiState =
        withTimeout(3_000) {
            while (!check(state.value)) delay(5)
            state.value
        }

    @Test
    fun qr_issue_completes_asynchronously_then_expires_and_invalidates() = runBlocking {
        val c = controller(TvLinkUiRole.TV, ttl = 60)
        c.dispatch(TvLinkUiEvent.IssueQr)
        val issued = c.until { it.qr != null }
        assertEquals("offer-1", issued.qr?.value)
        val expired = c.until { it.qr == null && it.qrExpired && backend.invalidations == 1 }
        assertEquals(TvLinkUiStatus.IDLE, expired.status)
        assertEquals(1, backend.invalidations)
        assertTrue(tvLinkStatusText(expired).contains("expired"))
    }

    @Test
    fun reissue_cancels_old_expiry_and_uses_new_offer() = runBlocking {
        val c = controller(TvLinkUiRole.TV, ttl = 300)
        c.dispatch(TvLinkUiEvent.IssueQr)
        c.until { it.qr?.value == "offer-1" }
        delay(150)
        c.dispatch(TvLinkUiEvent.IssueQr)
        c.until { it.qr?.value == "offer-2" }
        delay(200) // old (first) expiry would have fired by now
        assertEquals("offer-2", c.state.value.qr?.value)
        assertFalse(c.state.value.qrExpired)
        c.until { it.qrExpired }
        Unit
    }

    @Test
    fun qr_failure_and_exception_report_error() = runBlocking {
        backend.qrResult = { null }
        val c = controller(TvLinkUiRole.TV)
        c.dispatch(TvLinkUiEvent.IssueQr)
        assertEquals(TvLinkUiStatus.ERROR, c.until { it.status == TvLinkUiStatus.ERROR }.status)
        backend.qrResult = { throw IllegalStateException("boom") }
        c.dispatch(TvLinkUiEvent.IssueQr)
        val failed = c.until { it.qrGeneration == 2 && it.status == TvLinkUiStatus.ERROR }
        assertNull(failed.qr)
        assertFalse(failed.error.orEmpty().contains("boom"))
    }

    @Test
    fun hiding_invalidates_offer_and_drops_late_qr() = runBlocking {
        val gate = CompletableDeferred<TvLinkQrPayload?>()
        backend.qrResult = { gate.await() }
        val c = controller(TvLinkUiRole.TV)
        c.dispatch(TvLinkUiEvent.IssueQr)
        c.dispatch(TvLinkUiEvent.Hidden)
        assertEquals(1, backend.invalidations)
        gate.complete(TvLinkQrPayload("late"))
        delay(50)
        assertNull(c.state.value.qr)
        assertEquals(TvLinkUiStatus.IDLE, c.state.value.status)
    }

    @Test
    fun tv_pairing_success_event_updates_state_and_invalidates_offer() = runBlocking {
        backend.peers = listOf(TvLinkUiPeer("tv-1", "Phone"))
        val c = controller(TvLinkUiRole.TV)
        c.start()
        c.until { backend.pairingEmitter != null }
        c.dispatch(TvLinkUiEvent.IssueQr)
        c.until { it.qr != null }
        backend.pairingEmitter?.invoke("tv-1", "Pixel 9")
        val done = c.until { it.pairedPhoneName == "Pixel 9" && it.qr == null }
        assertEquals(TvLinkUiStatus.READY, done.status)
        assertEquals(listOf("tv-1"), done.peers.map { it.id })
        assertEquals("Paired with Pixel 9", tvLinkStatusText(done))
        assertEquals(1, backend.invalidations)
        c.close()
        withTimeout(3_000) { while (!backend.pairingCollectCancelled) delay(5) }
    }

    @Test
    fun close_cancels_runtime_collectors() = runBlocking {
        val c = controller(TvLinkUiRole.PHONE)
        c.start()
        c.until { backend.phoneEmitter != null }
        c.close()
        withTimeout(3_000) {
            while (!backend.peerCollectCancelled || !backend.phoneCollectCancelled) delay(5)
        }
        assertTrue(backend.peerCollectCancelled)
        assertTrue(backend.phoneCollectCancelled)
    }

    @Test
    fun close_invalidates_tv_offer_and_cancels_work() = runBlocking {
        val gate = CompletableDeferred<TvLinkQrPayload?>()
        backend.qrResult = { gate.await() }
        val c = controller(TvLinkUiRole.TV)
        c.dispatch(TvLinkUiEvent.IssueQr)
        c.close()
        assertEquals(1, backend.invalidations)
        gate.complete(TvLinkQrPayload("late"))
        delay(50)
        assertNull(c.state.value.qr)
    }

    @Test
    fun pairing_uses_shared_parser_and_completes_async() = runBlocking {
        val c = controller(TvLinkUiRole.PHONE)
        c.dispatch(TvLinkUiEvent.SubmitPairUri(INVITE))
        assertEquals(TvLinkUiPending.PAIR, c.state.value.pending)
        val parsed = withTimeout(3_000) { backend.pairStarted.await() }
        assertEquals("192.0.2.14", parsed.host)
        backend.peers = listOf(TvLinkUiPeer("tv-1", "Living Room TV"))
        backend.pairResult.complete("tv-1")
        val done = c.until { it.status == TvLinkUiStatus.READY && it.peers.isNotEmpty() }
        assertEquals("tv-1", done.pairedPeerId)
        assertEquals("Living Room TV", done.peers.single().name)
    }

    @Test
    fun malformed_uri_fails_without_contacting_runtime() = runBlocking {
        val c = controller(TvLinkUiRole.PHONE)
        c.dispatch(TvLinkUiEvent.SubmitPairUri("https://tv.example"))
        c.until { it.status == TvLinkUiStatus.ERROR }
        assertFalse(backend.pairStarted.isCompleted)
    }

    @Test
    fun pairing_exception_reports_failure_not_crash() = runBlocking {
        backend.pairResult.completeExceptionally(IllegalStateException("x"))
        val c = controller(TvLinkUiRole.PHONE)
        c.dispatch(TvLinkUiEvent.SubmitPairUri(INVITE))
        val s = c.until { it.status == TvLinkUiStatus.ERROR }
        assertEquals(TvLinkUiPending.NONE, s.pending)
    }

    @Test
    fun cancellation_emits_no_result_event() = runBlocking {
        val c = controller(TvLinkUiRole.PHONE)
        c.dispatch(TvLinkUiEvent.SubmitPairUri(INVITE))
        withTimeout(3_000) { backend.pairStarted.await() }
        c.close()
        scope.cancel()
        delay(50)
        assertEquals(TvLinkUiPending.PAIR, c.state.value.pending)
        assertTrue(backend.pairCancelled)
    }

    @Test
    fun persisted_peers_render_after_relaunch_and_live_state_is_truthful() = runBlocking {
        backend.peers = listOf(TvLinkUiPeer("tv-1", "Living Room TV", "192.0.2.14:46910"))
        val c = controller(TvLinkUiRole.PHONE)
        c.start()
        val loaded = c.until { it.peers.isNotEmpty() }
        assertEquals("tv-1", loaded.pairedPeerId)
        assertEquals("Not connected", tvLinkStatusText(loaded))
        assertTrue(tvLinkPeerStatusText(loaded, loaded.peers[0]).startsWith("Unavailable"))
        backend.phoneEmitter?.invoke(TvLinkPhoneStatus.READY, "tv-1")
        val ready = c.until { it.liveStatus == TvLinkPhoneStatus.READY }
        assertEquals("Connected", tvLinkStatusText(ready))
        assertEquals("Connected", tvLinkPeerStatusText(ready, ready.peers[0]))
        backend.phoneEmitter?.invoke(TvLinkPhoneStatus.UNAVAILABLE, null)
        val gone = c.until { it.liveStatus == TvLinkPhoneStatus.UNAVAILABLE }
        assertEquals(TvLinkUiStatus.IDLE, gone.status)
    }

    @Test
    fun reconnect_saved_and_forget_run_through_runtime() = runBlocking {
        backend.peers = listOf(TvLinkUiPeer("tv-1", "Living Room TV"))
        val c = controller(TvLinkUiRole.PHONE)
        c.start()
        c.until { it.peers.isNotEmpty() }
        c.dispatch(TvLinkUiEvent.ReconnectSaved("tv-1"))
        c.until { it.status == TvLinkUiStatus.READY && it.pending == TvLinkUiPending.NONE }
        assertEquals(listOf("tv-1"), backend.reconnected)
        backend.peers = emptyList()
        c.dispatch(TvLinkUiEvent.ForgetPeer("tv-1"))
        val s = c.until { it.peers.isEmpty() && it.pending == TvLinkUiPending.NONE }
        assertNull(s.pairedPeerId)
        assertEquals(listOf("tv-1"), backend.forgotten)
    }

    @Test
    fun reconnect_failure_and_forget_failure_surface_errors() = runBlocking {
        backend.peers = listOf(TvLinkUiPeer("tv-1", "TV"))
        backend.reconnectOk = false
        backend.forgetOk = false
        val c = controller(TvLinkUiRole.PHONE)
        c.start()
        c.until { it.peers.isNotEmpty() }
        c.dispatch(TvLinkUiEvent.ReconnectSaved("tv-1"))
        c.until { it.status == TvLinkUiStatus.ERROR }
        c.dispatch(TvLinkUiEvent.ForgetPeer("tv-1"))
        val s = c.until { it.error == "Could not forget TV" }
        assertEquals(1, s.peers.size)
    }

    @Test
    fun runtime_initialization_failure_disables_actions() = runBlocking {
        backend.loadFailure = IllegalStateException("init")
        val c = controller(TvLinkUiRole.PHONE)
        c.start()
        val s = c.until { it.runtimeFailed }
        assertEquals(TvLinkUiStatus.ERROR, s.status)
        assertTrue(tvLinkControls(s).none { it.enabled && it.id != "forget:" })
        c.dispatch(TvLinkUiEvent.SubmitPairUri(INVITE))
        assertNotNull(c.state.value.error)
        assertFalse(backend.pairStarted.isCompleted)
    }

    private class FakeBackend : TvLinkUiBackend {
        var qrCount = 0
        var qrResult: suspend () -> TvLinkQrPayload? = { TvLinkQrPayload("offer-${++qrCount}") }
        val pairStarted = CompletableDeferred<PairingInvite>()
        val pairResult = CompletableDeferred<String?>()
        var pairCancelled = false
        var peers: List<TvLinkUiPeer> = emptyList()
        var loadFailure: Throwable? = null
        var reconnectOk = true
        var forgetOk = true
        val reconnected = mutableListOf<String>()
        val forgotten = mutableListOf<String>()
        var invalidations = 0
        var peerCollectCancelled = false
        var pairingCollectCancelled = false
        var phoneCollectCancelled = false
        var phoneEmitter: ((TvLinkPhoneStatus, String?) -> Unit)? = null
        var pairingEmitter: ((String, String) -> Unit)? = null

        override suspend fun issueQr() = qrResult()
        override suspend fun pair(invite: PairingInvite): String? {
            pairStarted.complete(invite)
            return try {
                pairResult.await()
            } catch (c: kotlinx.coroutines.CancellationException) {
                pairCancelled = true
                throw c
            }
        }
        override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint) = reconnectOk
        override suspend fun reconnectSaved(peerId: String): Boolean {
            reconnected += peerId
            return reconnectOk
        }
        override suspend fun forgetPeer(peerId: String): Boolean {
            forgotten += peerId
            return forgetOk
        }
        override suspend fun loadPeers(): List<TvLinkUiPeer> {
            loadFailure?.let { throw it }
            return peers
        }
        override suspend fun collectPeerChanges(onChange: () -> Unit) {
            loadFailure?.let { throw it }
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                peerCollectCancelled = true
            }
        }
        override suspend fun collectPairingSuccess(onSuccess: (String, String) -> Unit) {
            pairingEmitter = onSuccess
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                pairingCollectCancelled = true
            }
        }
        override suspend fun collectPhoneState(onState: (TvLinkPhoneStatus, String?) -> Unit) {
            phoneEmitter = onState
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                phoneCollectCancelled = true
            }
        }
        override fun invalidateOffer() {
            invalidations++
        }
    }

    private companion object {
        val INVITE = "cstvlink://pair?h=192.0.2.14&p=46910&kid=${"03".repeat(16)}" +
            "&psk=${"07".repeat(32)}&exp=2000&n=Living%20Room%20TV"
    }
}
