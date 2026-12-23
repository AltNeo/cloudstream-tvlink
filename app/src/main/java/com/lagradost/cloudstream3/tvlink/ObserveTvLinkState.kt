package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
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
    private val listeners = ArrayList<(String) -> Unit>()
    private val pairingListeners = ArrayList<(String, String) -> Unit>()
    private val count = MutableStateFlow(delegate.peers().size)

    override val pairedPeerCount: StateFlow<Int> = count

    override fun localPublicKey(): ByteArray = delegate.localPublicKey()

    override fun localKeyId(): ByteArray = delegate.localKeyId()

    override fun peer(deviceId: String): TvLinkPeer? = delegate.peer(deviceId)

    override fun peers(): List<TvLinkPeer> = delegate.peers()

    override fun trustPeer(peer: TvLinkPeer) {
        delegate.trustPeer(peer)
        publishCount()
    }

    override fun forgetPeer(deviceId: String): Boolean {
        val forgotten = delegate.forgetPeer(deviceId)
        if (forgotten) {
            publishCount()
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
    ): Boolean = (delegate as? TvLinkPinnedTrustStore)
        ?.updatePeerEndpointIfPinned(deviceId, staticPublicKey, endpoint)
        ?: false

    override fun trustPairingPeerIfCompatible(peer: TvLinkPeer): Boolean {
        val atomicStore = delegate as? TvLinkPinnedTrustStore
        if (atomicStore != null) {
            val accepted = try {
                atomicStore.trustPairingPeerIfCompatible(peer)
            } catch (_: java.io.IOException) {
                false
            }
            if (accepted) publishCount()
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
