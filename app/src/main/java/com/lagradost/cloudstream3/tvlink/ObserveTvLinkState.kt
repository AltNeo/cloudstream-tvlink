package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import java.security.MessageDigest
import java.util.ArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The app shares this state for pairing and discovery. Observe completed trust writes and removals
 * through pairedPeerCount. Initialize and perform persistent operations off the main thread.
 */
internal fun observeTvLinkState(state: TvLinkStateContract): ObservedTvLinkState =
    DefaultObservedTvLinkState(state)

private class DefaultObservedTvLinkState(
    private val delegate: TvLinkStateContract,
) : ObservedTvLinkState {
    private val countLock = Any()
    private val listenerLock = Any()
    private val trustLock = Any()
    private val peerChangedLock = Any()
    private val connectionLock = Any()
    private val listeners = ArrayList<(String) -> Unit>()
    private val pairingListeners = ArrayList<(String, String) -> Unit>()
    private val peerChangedListeners = ArrayList<() -> Unit>()
    private val connectionListeners = ArrayList<(Set<String>) -> Unit>()
    private val connections = HashMap<String, Int>()
    private val count = MutableStateFlow(delegate.peers().size)

    override val pairedPeerCount: StateFlow<Int> = count

    override fun localPublicKey(): ByteArray = delegate.localPublicKey()

    override fun localKeyId(): ByteArray = delegate.localKeyId()

    override fun peer(deviceId: String): TvLinkPeer? = delegate.peer(deviceId)

    override fun peers(): List<TvLinkPeer> = delegate.peers()

    override fun trustPeer(peer: TvLinkPeer) {
        delegate.trustPeer(peer)
        publishCount()
        publishPeerChange()
    }

    override fun forgetPeer(deviceId: String): Boolean {
        val forgotten = delegate.forgetPeer(deviceId)
        if (forgotten) {
            clearConnection(deviceId)
            publishCount()
            publishPeerChange()
            val snapshot = synchronized(listenerLock) { listeners.toList() }
            snapshot.forEach { listener -> runCatching { listener(deviceId) } }
        }
        return forgotten
    }

    override fun createPinnedReconnectHandshake(
        peerStaticPublicKey: ByteArray,
        prologue: ByteArray,
    ): NoiseHandshake? = (delegate as? TvLinkPinnedHandshakeSource)
        ?.createPinnedReconnectHandshake(peerStaticPublicKey, prologue)

    override fun updatePeerEndpointIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        endpoint: String,
    ): Boolean {
        val updated = (delegate as? TvLinkPinnedTrustStore)
            ?.updatePeerEndpointIfPinned(deviceId, staticPublicKey, endpoint)
            ?: false
        if (updated) publishPeerChange()
        return updated
    }

    override fun updatePeerDisplayNameIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        name: String,
    ): Boolean {
        if (staticPublicKey.size != 32 || !HandoffValidation.isValidDisplayName(name)) return false
        val atomicStore = delegate as? TvLinkPinnedTrustStore
        if (atomicStore != null) {
            val accepted = try {
                atomicStore.updatePeerDisplayNameIfPinned(deviceId, staticPublicKey, name)
            } catch (_: java.io.IOException) {
                false
            }
            if (accepted) publishPeerChange()
            return accepted
        }
        return synchronized(trustLock) {
            val existing = delegate.peer(deviceId) ?: return@synchronized false
            if (!MessageDigest.isEqual(existing.staticPublicKey, staticPublicKey)) return@synchronized false
            if (existing.name == name) return@synchronized true
            try {
                delegate.trustPeer(existing.copy(name = name))
            } catch (_: java.io.IOException) {
                return@synchronized false
            }
            publishPeerChange()
            true
        }
    }

    override fun addPeerChangedListener(listener: () -> Unit): AutoCloseable {
        synchronized(peerChangedLock) { peerChangedListeners += listener }
        return AutoCloseable {
            synchronized(peerChangedLock) { peerChangedListeners.remove(listener) }
        }
    }

    override fun onPeerConnected(peerId: String) {
        val snapshot = synchronized(connectionLock) {
            connections[peerId] = (connections[peerId] ?: 0) + 1
            connections.keys.toSet()
        }
        publishConnections(snapshot)
    }

    override fun onPeerDisconnected(peerId: String) {
        val snapshot = synchronized(connectionLock) {
            val remaining = (connections[peerId] ?: 0) - 1
            if (remaining > 0) connections[peerId] = remaining else connections.remove(peerId)
            connections.keys.toSet()
        }
        publishConnections(snapshot)
    }

    override fun connectedPeers(): Set<String> = synchronized(connectionLock) { connections.keys.toSet() }

    override fun addConnectedPeersListener(listener: (Set<String>) -> Unit): AutoCloseable {
        synchronized(connectionLock) { connectionListeners += listener }
        return AutoCloseable {
            synchronized(connectionLock) { connectionListeners.remove(listener) }
        }
    }

    private fun clearConnection(peerId: String) {
        val snapshot = synchronized(connectionLock) {
            if (connections.remove(peerId) == null) return
            connections.keys.toSet()
        }
        publishConnections(snapshot)
    }

    private fun publishPeerChange() {
        val snapshot = synchronized(peerChangedLock) { peerChangedListeners.toList() }
        snapshot.forEach { listener -> runCatching { listener() } }
    }

    private fun publishConnections(peers: Set<String>) {
        val snapshot = synchronized(connectionLock) { connectionListeners.toList() }
        snapshot.forEach { listener -> runCatching { listener(peers) } }
    }

    override fun trustPairingPeerIfCompatible(peer: TvLinkPeer): Boolean {
        val atomicStore = delegate as? TvLinkPinnedTrustStore
        if (atomicStore != null) {
            val accepted = try {
                atomicStore.trustPairingPeerIfCompatible(peer)
            } catch (_: java.io.IOException) {
                false
            }
            if (accepted) {
                publishCount()
                publishPeerChange()
            }
            return accepted
        }
        return synchronized(trustLock) {
            val existing = delegate.peer(peer.deviceId)
            if (existing != null && !MessageDigest.isEqual(existing.staticPublicKey, peer.staticPublicKey)) {
                return@synchronized false
            }
            trustPeer(if (existing != null) peer.copy(grants = existing.grants) else peer)
            true
        }
    }

    override fun addPeerForgottenListener(listener: (String) -> Unit): AutoCloseable {
        synchronized(listenerLock) { listeners += listener }
        return AutoCloseable {
            synchronized(listenerLock) { listeners.remove(listener) }
        }
    }

    override fun addPairingSuccessListener(listener: (peerId: String, name: String) -> Unit): AutoCloseable {
        synchronized(listenerLock) { pairingListeners += listener }
        return AutoCloseable {
            synchronized(listenerLock) { pairingListeners.remove(listener) }
        }
    }

    override fun notifyPairingSucceeded(peerId: String, name: String) {
        val snapshot = synchronized(listenerLock) { pairingListeners.toList() }
        snapshot.forEach { listener -> runCatching { listener(peerId, name) } }
    }

    override val requiresRepair: Boolean
        get() = delegate.requiresRepair

    private fun publishCount() {
        synchronized(countLock) {
            count.value = delegate.peers().size
        }
    }
}
