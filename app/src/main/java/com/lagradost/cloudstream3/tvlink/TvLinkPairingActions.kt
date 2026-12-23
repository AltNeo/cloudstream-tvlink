package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite

internal interface TvLinkPairingActions {
    suspend fun issueQr(): TvLinkQrPayload?

    /**
     * The invite is borrowed until this returns. Return a peer ID only after authenticated
     * acknowledgement and persisted trust. Return null on an expected pairing failure.
     */
    suspend fun pair(invite: PairingInvite): String?

    /** Typed result for plain phone copy; legacy fakes default to OTHER on null. */
    suspend fun pairDetailed(invite: PairingInvite): TvLinkPairingOutcome =
        pair(invite)?.let { TvLinkPairingOutcome.Success(it) }
            ?: TvLinkPairingOutcome.Failed(TvLinkPairingFailure.OTHER)

    /** An address is only an endpoint hint. Return true only after pinned authentication. */
    suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean
}
