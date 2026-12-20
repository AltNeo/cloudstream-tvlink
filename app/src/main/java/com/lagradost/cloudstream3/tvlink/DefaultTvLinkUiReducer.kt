package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.DefaultManualEndpointParser

object DefaultTvLinkUiReducer : TvLinkUiReducer {
    override fun reduce(state: TvLinkUiState, event: TvLinkUiEvent): TvLinkUiUpdate =
        when (event) {
            TvLinkUiEvent.IssueQr -> issueQr(state)
            is TvLinkUiEvent.QrIssued -> qrIssued(state, event)
            is TvLinkUiEvent.QrIssueFailed -> qrIssueFailed(state, event)
            is TvLinkUiEvent.SubmitPairUri -> submitPairUri(state, event)
            is TvLinkUiEvent.PairingFinished -> pairingFinished(state, event)
            is TvLinkUiEvent.RestorePeer -> restorePeer(state, event)
            is TvLinkUiEvent.ConnectManual -> connectManual(state, event)
            is TvLinkUiEvent.ReconnectFinished -> reconnectFinished(state, event)
        }

    private fun issueQr(state: TvLinkUiState): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV) return TvLinkUiUpdate(state)
        val generation = state.qrGeneration + 1
        val next = state.copy(
            status = TvLinkUiStatus.CONNECTING,
            pending = TvLinkUiPending.NONE,
            qr = null,
            qrGeneration = generation,
            error = null,
        )
        return TvLinkUiUpdate(next, TvLinkUiEffect.RequestQr(generation))
    }

    private fun qrIssued(state: TvLinkUiState, event: TvLinkUiEvent.QrIssued): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV) return TvLinkUiUpdate(state)
        if (state.qrGeneration <= 0 || event.generation != state.qrGeneration) {
            return TvLinkUiUpdate(state)
        }
        val next = state.copy(
            status = TvLinkUiStatus.CONNECTING,
            pending = TvLinkUiPending.NONE,
            qr = event.payload,
            error = null,
        )
        return TvLinkUiUpdate(next)
    }

    private fun qrIssueFailed(
        state: TvLinkUiState,
        event: TvLinkUiEvent.QrIssueFailed,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV) return TvLinkUiUpdate(state)
        if (state.qrGeneration <= 0 || event.generation != state.qrGeneration) {
            return TvLinkUiUpdate(state)
        }
        val next = state.copy(
            status = TvLinkUiStatus.ERROR,
            pending = TvLinkUiPending.NONE,
            qr = null,
            error = "Could not create pairing QR code",
        )
        return TvLinkUiUpdate(next)
    }

    private fun submitPairUri(state: TvLinkUiState, event: TvLinkUiEvent.SubmitPairUri): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE) return TvLinkUiUpdate(state)
        if (event.uri.isBlank()) {
            return TvLinkUiUpdate(
                state.copy(
                    status = TvLinkUiStatus.ERROR,
                    pending = TvLinkUiPending.NONE,
                    error = "Pairing invitation is required",
                ),
            )
        }
        val next = state.copy(
            status = TvLinkUiStatus.CONNECTING,
            pending = TvLinkUiPending.PAIR,
            error = null,
        )
        return TvLinkUiUpdate(next, TvLinkUiEffect.PairUri(event.uri))
    }

    private fun pairingFinished(
        state: TvLinkUiState,
        event: TvLinkUiEvent.PairingFinished,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE || state.pending != TvLinkUiPending.PAIR) {
            return TvLinkUiUpdate(state)
        }
        val peerId = event.peerId
        if (peerId.isNullOrBlank()) {
            return TvLinkUiUpdate(
                state.copy(
                    status = TvLinkUiStatus.ERROR,
                    pending = TvLinkUiPending.NONE,
                    error = "Pairing failed",
                ),
            )
        }
        val next = state.copy(
            status = TvLinkUiStatus.READY,
            pending = TvLinkUiPending.NONE,
            pairedPeerId = peerId,
            error = null,
        )
        return TvLinkUiUpdate(next)
    }

    private fun restorePeer(state: TvLinkUiState, event: TvLinkUiEvent.RestorePeer): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE || event.peerId.isBlank()) return TvLinkUiUpdate(state)
        val next = state.copy(
            status = TvLinkUiStatus.IDLE,
            pending = TvLinkUiPending.NONE,
            pairedPeerId = event.peerId,
            error = null,
        )
        return TvLinkUiUpdate(next)
    }

    private fun connectManual(state: TvLinkUiState, event: TvLinkUiEvent.ConnectManual): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE) return TvLinkUiUpdate(state)
        val peerId = state.pairedPeerId
        val endpoint = if (peerId.isNullOrBlank()) null else DefaultManualEndpointParser.parse(event.address)
        if (peerId.isNullOrBlank() || endpoint == null) {
            return TvLinkUiUpdate(
                state.copy(
                    status = TvLinkUiStatus.ERROR,
                    pending = TvLinkUiPending.NONE,
                    error = if (peerId.isNullOrBlank()) {
                        "No paired TV to reconnect"
                    } else {
                        "Invalid TV address"
                    },
                ),
            )
        }
        val next = state.copy(
            status = TvLinkUiStatus.CONNECTING,
            pending = TvLinkUiPending.RECONNECT,
            error = null,
        )
        return TvLinkUiUpdate(next, TvLinkUiEffect.Reconnect(peerId, endpoint))
    }

    private fun reconnectFinished(
        state: TvLinkUiState,
        event: TvLinkUiEvent.ReconnectFinished,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE ||
            state.pending != TvLinkUiPending.RECONNECT ||
            state.pairedPeerId.isNullOrBlank()
        ) {
            return TvLinkUiUpdate(state)
        }
        val next = if (event.ready) {
            state.copy(
                status = TvLinkUiStatus.READY,
                pending = TvLinkUiPending.NONE,
                error = null,
            )
        } else {
            state.copy(
                status = TvLinkUiStatus.ERROR,
                pending = TvLinkUiPending.NONE,
                error = "Reconnect failed",
            )
        }
        return TvLinkUiUpdate(next)
    }
}
