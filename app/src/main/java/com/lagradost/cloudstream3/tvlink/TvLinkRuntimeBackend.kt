package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Production [TvLinkUiBackend]. Waits a bounded time for runtime initialization and treats a
 * runtime that never starts, or failed to start, as a failed action rather than hanging.
 */
internal class TvLinkRuntimeBackend(
    private val initTimeoutMillis: Long = INIT_TIMEOUT_MILLIS,
    private val phoneOverride: (suspend () -> TvLinkPhoneActions?)? = null,
) : TvLinkUiBackend {
    private suspend fun phone(): TvLinkPhoneActions? =
        try {
            if (phoneOverride != null) phoneOverride.invoke()
            else withTimeoutOrNull(initTimeoutMillis) { TvLink.awaitPhoneActions() }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }

    private suspend fun requirePhone(): TvLinkPhoneActions =
        phone() ?: throw IllegalStateException("TV Link runtime unavailable")

    override suspend fun issueQr(): TvLinkQrPayload? =
        // The receiver bridge is main-thread owned.
        withContext(Dispatchers.Main.immediate) { TvLinkReceiverBridge.issuePairingOfferUri() }
            ?.let(::TvLinkQrPayload)

    override suspend fun pair(invite: PairingInvite): String? =
        (phone() as? TvLinkPairingActions)?.pair(invite)

    override suspend fun pairDetailed(invite: PairingInvite): TvLinkPairingOutcome =
        (phone() as? TvLinkPairingActions)?.pairDetailed(invite)
            ?: TvLinkPairingOutcome.Failed(TvLinkPairingFailure.OTHER)

    override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean =
        phone()?.reconnect(peerId, endpoint) ?: false

    override suspend fun reconnectSaved(peerId: String): Boolean =
        phone()?.reconnectSaved(peerId) ?: false

    override suspend fun forgetPeer(peerId: String): Boolean {
        if (TvLink.isTvRole()) {
            return withContext(Dispatchers.IO) {
                try {
                    TvLinkReceiverBridge.forgetPeer(peerId)
                } catch (_: Throwable) {
                    false
                }
            }
        }
        return phone()?.forgetPeer(peerId) ?: false
    }

    override suspend fun loadPeers(): List<TvLinkUiPeer> {
        val state = withTimeoutOrNull(initTimeoutMillis) { TvLink.awaitState() }
            ?: throw IllegalStateException("TV Link state unavailable")
        return withContext(Dispatchers.IO) {
            state.peers().map { TvLinkUiPeer(it.deviceId, it.name, it.endpoint) }
        }
    }

    override suspend fun collectPeerChanges(onChange: () -> Unit) {
        val state = withTimeoutOrNull(initTimeoutMillis) { TvLink.awaitState() }
            ?: throw IllegalStateException("TV Link state unavailable")
        val events = Channel<Unit>(Channel.CONFLATED)
        val listener = state.addPeerChangedListener { events.trySend(Unit) }
        try {
            events.trySend(Unit)
            for (ignored in events) onChange()
        } finally {
            listener.close()
            events.close()
        }
    }

    override suspend fun collectPairingSuccess(onSuccess: (peerId: String, name: String) -> Unit) {
        val state = withTimeoutOrNull(initTimeoutMillis) { TvLink.awaitState() }
            ?: throw IllegalStateException("TV Link state unavailable")
        val events = Channel<Pair<String, String>>(Channel.UNLIMITED)
        val listener = state.addPairingSuccessListener { peerId, name ->
            events.trySend(peerId to name)
        }
        try {
            for ((peerId, name) in events) onSuccess(peerId, name)
        } finally {
            listener.close()
            events.close()
        }
    }

    override suspend fun collectPhoneState(onState: (TvLinkPhoneStatus, String?) -> Unit) {
        TvLink.phoneState.collect { onState(it.status, it.peerId) }
    }

    override suspend fun collectConnectedPeers(onChange: (Set<String>) -> Unit) {
        val state = withTimeoutOrNull(initTimeoutMillis) { TvLink.awaitState() }
            ?: throw IllegalStateException("TV Link state unavailable")
        val events = Channel<Set<String>>(Channel.CONFLATED)
        val listener = state.addConnectedPeersListener { events.trySend(it) }
        try {
            events.trySend(state.connectedPeers())
            for (peerIds in events) onChange(peerIds)
        } finally {
            listener.close()
            events.close()
        }
    }

    override fun invalidateOffer() {
        TvLinkReceiverBridge.invalidateOffer()
    }

    private companion object {
        const val INIT_TIMEOUT_MILLIS = 20_000L
    }
}
