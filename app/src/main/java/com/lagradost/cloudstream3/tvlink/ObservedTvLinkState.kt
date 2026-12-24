package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import kotlinx.coroutines.flow.StateFlow

internal interface ObservedTvLinkState : TvLinkStateContract {
    val pairedPeerCount: StateFlow<Int>

    fun createPinnedReconnectHandshake(
        peerStaticPublicKey: ByteArray,
        prologue: ByteArray,
    ): NoiseHandshake? = null

    fun updatePeerEndpointIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        endpoint: String,
    ): Boolean = false

    /** Durable display-name update for one already-trusted exact peer. */
    fun updatePeerDisplayNameIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        name: String,
    ): Boolean = false

    /** Fired after durable peer trust/name/endpoint changes and removals. */
    fun addPeerChangedListener(listener: () -> Unit): AutoCloseable = AutoCloseable { }

    /** TV live session presence per authenticated peer (display readiness only). */
    fun onPeerConnected(peerId: String) {}

    fun onPeerDisconnected(peerId: String) {}

    fun connectedPeers(): Set<String> = emptySet()

    fun addConnectedPeersListener(listener: (Set<String>) -> Unit): AutoCloseable = AutoCloseable { }

    /** Atomically rejects a different static key for an existing device id. */
    fun trustPairingPeerIfCompatible(peer: TvLinkPeer): Boolean {
        if (peer.staticPublicKey.size != 32) return false
        val existing = peer(peer.deviceId)
        if (existing != null &&
            !java.security.MessageDigest.isEqual(existing.staticPublicKey, peer.staticPublicKey)
        ) {
            return false
        }
        trustPeer(if (existing != null) peer.copy(grants = existing.grants) else peer)
        return true
    }

    fun addPeerForgottenListener(listener: (String) -> Unit): AutoCloseable =
        AutoCloseable { }

    /** Fired once a pairing exchange has authenticated, persisted trust and sent its acknowledgement. */
    fun addPairingSuccessListener(listener: (peerId: String, name: String) -> Unit): AutoCloseable =
        AutoCloseable { }

    /** Called by the receiver owner after a pairing exchange completes and its session is accepted. */
    fun notifyPairingSucceeded(peerId: String, name: String) {}
}
