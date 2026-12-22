package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake

internal fun interface TvLinkPinnedHandshakeSource {
    fun createPinnedReconnectHandshake(peerStaticPublicKey: ByteArray, prologue: ByteArray): NoiseHandshake
}

internal interface TvLinkPinnedTrustStore {
    fun updatePeerEndpointIfPinned(
        deviceId: String,
        staticPublicKey: ByteArray,
        endpoint: String,
    ): Boolean

    fun trustPairingPeerIfCompatible(peer: TvLinkPeer): Boolean
}
