package com.lagradost.cloudstream3.tvlink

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
        if (forgotten) publishCount()
        return forgotten
    }

    override val requiresRepair: Boolean
        get() = delegate.requiresRepair

    private fun publishCount() {
        synchronized(countLock) {
            count.value = delegate.peers().size
        }
    }
}
