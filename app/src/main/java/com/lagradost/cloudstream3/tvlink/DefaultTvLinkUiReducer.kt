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
            is TvLinkUiEvent.ReconnectSaved -> reconnectSaved(state, event)
            is TvLinkUiEvent.ForgetPeer -> forgetPeer(state, event)
            is TvLinkUiEvent.RequestForget -> requestForget(state, event)
            TvLinkUiEvent.CancelForget -> cancelForget(state)
            is TvLinkUiEvent.ConfirmForget -> confirmForget(state, event)
            is TvLinkUiEvent.ForgetFinished -> forgetFinished(state, event)
            is TvLinkUiEvent.PeersLoaded -> peersLoaded(state, event)
            is TvLinkUiEvent.PairingSucceeded -> pairingSucceeded(state, event)
            is TvLinkUiEvent.ConnectedPeersChanged -> connectedPeersChanged(state, event)
            is TvLinkUiEvent.PhoneStateChanged -> phoneStateChanged(state, event)
            is TvLinkUiEvent.QrExpired -> qrExpired(state, event)
            TvLinkUiEvent.Hidden -> hidden(state)
            is TvLinkUiEvent.ScanUnavailable -> scanUnavailable(state, event)
            TvLinkUiEvent.RuntimeFailed -> runtimeFailed(state)
        }

    private fun issueQr(state: TvLinkUiState): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV || state.runtimeFailed) return TvLinkUiUpdate(state)
        val generation = state.qrGeneration + 1
        val next = state.copy(
            status = TvLinkUiStatus.CONNECTING,
            pending = TvLinkUiPending.NONE,
            qr = null,
            qrGeneration = generation,
            error = null,
            qrExpired = false,
            pairedPhoneName = null,
            pairedPhoneId = null,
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
        if (state.role != TvLinkUiRole.PHONE || state.runtimeFailed) return TvLinkUiUpdate(state)
        if (state.pending != TvLinkUiPending.NONE) return TvLinkUiUpdate(state)
        // An empty entry is never an action: the UI disables Pair, and a stray IME Done must not error.
        if (event.uri.isBlank()) return TvLinkUiUpdate(state)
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
                    error = when (event.failure) {
                        TvLinkPairingFailure.CANNOT_REACH ->
                            "Can't reach TV. Open CloudStream on the TV and try again."
                        TvLinkPairingFailure.CODE_EXPIRED ->
                            "QR code expired. Show a new one on the TV and scan again."
                        TvLinkPairingFailure.OTHER, null -> "Pairing failed. Try again."
                    },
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
        if (state.role != TvLinkUiRole.PHONE || state.runtimeFailed) return TvLinkUiUpdate(state)
        if (state.pending != TvLinkUiPending.NONE) return TvLinkUiUpdate(state)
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

    private fun reconnectSaved(
        state: TvLinkUiState,
        event: TvLinkUiEvent.ReconnectSaved,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE || state.runtimeFailed) return TvLinkUiUpdate(state)
        if (state.pending != TvLinkUiPending.NONE) return TvLinkUiUpdate(state)
        if (state.peers.none { it.id == event.peerId }) return TvLinkUiUpdate(state)
        val next = state.copy(
            status = TvLinkUiStatus.CONNECTING,
            pending = TvLinkUiPending.RECONNECT,
            pairedPeerId = event.peerId,
            error = null,
        )
        return TvLinkUiUpdate(next, TvLinkUiEffect.ReconnectSaved(event.peerId))
    }

    private fun requestForget(state: TvLinkUiState, event: TvLinkUiEvent.RequestForget): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV || state.runtimeFailed || state.pending != TvLinkUiPending.NONE) {
            return TvLinkUiUpdate(state)
        }
        if (state.peers.none { it.id == event.peerId }) return TvLinkUiUpdate(state)
        return TvLinkUiUpdate(state.copy(forgetConfirmPeerId = event.peerId, error = null))
    }

    private fun cancelForget(state: TvLinkUiState): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV || state.forgetConfirmPeerId == null ||
            state.pending == TvLinkUiPending.FORGET
        ) return TvLinkUiUpdate(state)
        return TvLinkUiUpdate(state.copy(forgetConfirmPeerId = null))
    }

    private fun confirmForget(state: TvLinkUiState, event: TvLinkUiEvent.ConfirmForget): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV || state.runtimeFailed ||
            state.pending != TvLinkUiPending.NONE ||
            state.forgetConfirmPeerId != event.peerId ||
            state.peers.none { it.id == event.peerId }
        ) return TvLinkUiUpdate(state)
        return TvLinkUiUpdate(
            state.copy(pending = TvLinkUiPending.FORGET, error = null, forgetConfirmPeerId = event.peerId),
            TvLinkUiEffect.ForgetPeer(event.peerId),
        )
    }

    private fun forgetPeer(state: TvLinkUiState, event: TvLinkUiEvent.ForgetPeer): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE || state.runtimeFailed) return TvLinkUiUpdate(state)
        if (state.pending == TvLinkUiPending.FORGET) return TvLinkUiUpdate(state)
        if (state.peers.none { it.id == event.peerId }) return TvLinkUiUpdate(state)
        val next = state.copy(pending = TvLinkUiPending.FORGET, error = null)
        return TvLinkUiUpdate(next, TvLinkUiEffect.ForgetPeer(event.peerId))
    }

    private fun forgetFinished(
        state: TvLinkUiState,
        event: TvLinkUiEvent.ForgetFinished,
    ): TvLinkUiUpdate {
        if (state.role == TvLinkUiRole.TV) {
            if (state.pending != TvLinkUiPending.FORGET || state.forgetConfirmPeerId != event.peerId) {
                return TvLinkUiUpdate(state)
            }
            if (!event.ok) {
                return TvLinkUiUpdate(
                    state.copy(
                        status = TvLinkUiStatus.ERROR,
                        pending = TvLinkUiPending.NONE,
                        forgetConfirmPeerId = null,
                        error = "Could not forget phone",
                    ),
                )
            }
            val forgottenName = state.peers.firstOrNull { it.id == event.peerId }?.name
            val peers = state.peers.filterNot { it.id == event.peerId }
            val pairedName = if (state.pairedPhoneId == event.peerId) null else {
                state.pairedPhoneName?.takeIf { name ->
                    forgottenName != name || peers.any { it.name == name }
                }
            }
            val pairedId = state.pairedPhoneId?.takeIf { it != event.peerId }
            return TvLinkUiUpdate(
                state.copy(
                    status = TvLinkUiStatus.IDLE,
                    pending = TvLinkUiPending.NONE,
                    peers = peers,
                    pairedPhoneName = pairedName,
                    pairedPhoneId = pairedId,
                    forgetConfirmPeerId = null,
                    error = null,
                ),
            )
        }
        if (state.role != TvLinkUiRole.PHONE || state.pending != TvLinkUiPending.FORGET) {
            return TvLinkUiUpdate(state)
        }
        if (!event.ok) {
            return TvLinkUiUpdate(
                state.copy(
                    status = TvLinkUiStatus.ERROR,
                    pending = TvLinkUiPending.NONE,
                    error = "Could not forget TV",
                ),
            )
        }
        val peers = state.peers.filterNot { it.id == event.peerId }
        val livePeer = state.livePeerId?.takeIf { id ->
            id != event.peerId && peers.any { it.id == id }
        }
        val liveStatus = if (livePeer == null) TvLinkPhoneStatus.UNAVAILABLE else state.liveStatus
        val selected = selectPeer(
            state.pairedPeerId.takeIf { it != event.peerId },
            peers,
            livePeer,
        )
        val status = when {
            livePeer != null && liveStatus == TvLinkPhoneStatus.READY -> TvLinkUiStatus.READY
            livePeer != null && liveStatus == TvLinkPhoneStatus.CONNECTING -> TvLinkUiStatus.CONNECTING
            else -> TvLinkUiStatus.IDLE
        }
        return TvLinkUiUpdate(
            state.copy(
                status = status,
                pending = TvLinkUiPending.NONE,
                peers = peers,
                pairedPeerId = selected,
                liveStatus = liveStatus,
                livePeerId = livePeer,
                error = null,
            ),
        )
    }

    private fun peersLoaded(state: TvLinkUiState, event: TvLinkUiEvent.PeersLoaded): TvLinkUiUpdate {
        if (state.role == TvLinkUiRole.TV) {
            val confirm = state.forgetConfirmPeerId?.takeIf { id -> event.peers.any { it.id == id } }
            val pairedName = state.pairedPhoneId?.let { id ->
                event.peers.firstOrNull { it.id == id }?.name?.ifBlank { null }
            } ?: state.pairedPhoneName
            return TvLinkUiUpdate(
                state.copy(
                    peers = event.peers,
                    forgetConfirmPeerId = confirm,
                    pairedPhoneName = pairedName,
                ),
            )
        }
        val selected = selectPeer(state.pairedPeerId, event.peers, state.livePeerId)
        return TvLinkUiUpdate(state.copy(peers = event.peers, pairedPeerId = selected))
    }

    /** Actual authenticated pairing completion, including re-pairing an already-trusted phone. */
    private fun pairingSucceeded(
        state: TvLinkUiState,
        event: TvLinkUiEvent.PairingSucceeded,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV || state.runtimeFailed) return TvLinkUiUpdate(state)
        val existing = state.peers.firstOrNull { it.id == event.peerId }
        val existingName = existing?.name?.takeIf { it.isNotBlank() }
        val eventName = event.name.takeIf { it.isNotBlank() }
        val name = when {
            eventName != null && eventName != TvLinkDeviceName.FALLBACK -> eventName
            existingName != null && existingName != TvLinkDeviceName.FALLBACK -> existingName
            eventName != null -> eventName
            else -> existingName ?: "phone"
        }
        val peer = TvLinkUiPeer(event.peerId, name, existing?.endpoint)
        val peers = if (existing != null) {
            state.peers.map { if (it.id == peer.id) peer else it }
        } else {
            state.peers + peer
        }
        return TvLinkUiUpdate(
            state.copy(
                status = TvLinkUiStatus.READY,
                qr = null,
                qrExpired = false,
                error = null,
                peers = peers,
                pairedPhoneName = name,
                pairedPhoneId = event.peerId,
            ),
            TvLinkUiEffect.InvalidateOffer,
        )
    }

    private fun connectedPeersChanged(
        state: TvLinkUiState,
        event: TvLinkUiEvent.ConnectedPeersChanged,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV) return TvLinkUiUpdate(state)
        return TvLinkUiUpdate(state.copy(connectedPeerIds = event.peerIds))
    }

    private fun selectPeer(current: String?, peers: List<TvLinkUiPeer>, live: String?): String? =
        when {
            current != null && peers.any { it.id == current } -> current
            live != null && peers.any { it.id == live } -> live
            else -> peers.firstOrNull()?.id
        }

    /** Live phone state is authoritative for connected/unavailable when no action is pending. */
    private fun phoneStateChanged(
        state: TvLinkUiState,
        event: TvLinkUiEvent.PhoneStateChanged,
    ): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE || state.runtimeFailed) return TvLinkUiUpdate(state)
        var next = state.copy(liveStatus = event.status, livePeerId = event.peerId)
        if (state.pending == TvLinkUiPending.NONE) {
            next = when (event.status) {
                TvLinkPhoneStatus.READY -> next.copy(
                    status = TvLinkUiStatus.READY,
                    pairedPeerId = event.peerId ?: next.pairedPeerId,
                    error = null,
                )
                TvLinkPhoneStatus.CONNECTING -> next.copy(status = TvLinkUiStatus.CONNECTING, error = null)
                TvLinkPhoneStatus.UNAVAILABLE ->
                    if (state.status == TvLinkUiStatus.READY || state.status == TvLinkUiStatus.CONNECTING) {
                        next.copy(status = TvLinkUiStatus.IDLE)
                    } else {
                        next
                    }
            }
        }
        return TvLinkUiUpdate(next)
    }

    private fun qrExpired(state: TvLinkUiState, event: TvLinkUiEvent.QrExpired): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV || state.qrGeneration != event.generation) {
            return TvLinkUiUpdate(state)
        }
        if (state.qr == null) return TvLinkUiUpdate(state)
        return TvLinkUiUpdate(
            state.copy(
                status = TvLinkUiStatus.IDLE,
                qr = null,
                qrExpired = true,
                error = null,
            ),
            TvLinkUiEffect.InvalidateOffer,
        )
    }

    private fun hidden(state: TvLinkUiState): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.TV) return TvLinkUiUpdate(state)
        // Bump the generation so a late QrIssued from an in-flight request is discarded.
        return TvLinkUiUpdate(
            state.copy(
                status = TvLinkUiStatus.IDLE,
                qr = null,
                qrGeneration = state.qrGeneration + 1,
                qrExpired = false,
                error = null,
                pairedPhoneName = null,
                pairedPhoneId = null,
                forgetConfirmPeerId = null,
            ),
            TvLinkUiEffect.InvalidateOffer,
        )
    }

    private fun scanUnavailable(state: TvLinkUiState, event: TvLinkUiEvent.ScanUnavailable): TvLinkUiUpdate {
        if (state.role != TvLinkUiRole.PHONE || state.pending != TvLinkUiPending.NONE) {
            return TvLinkUiUpdate(state)
        }
        val message = if (event.downloading) {
            "The scanner is still downloading. Try again in a moment."
        } else {
            "The scanner is not available on this phone. Use Can't scan? to paste the link."
        }
        return TvLinkUiUpdate(state.copy(status = TvLinkUiStatus.ERROR, error = message))
    }

    private fun runtimeFailed(state: TvLinkUiState): TvLinkUiUpdate {
        val next = state.copy(
            status = TvLinkUiStatus.ERROR,
            pending = TvLinkUiPending.NONE,
            runtimeFailed = true,
            forgetConfirmPeerId = null,
            connectedPeerIds = emptySet(),
            qr = if (state.role == TvLinkUiRole.TV) null else state.qr,
            error = "TV Link could not start on this device",
        )
        val invalidate = state.role == TvLinkUiRole.TV && (state.qr != null || state.qrGeneration > 0)
        return TvLinkUiUpdate(next, if (invalidate) TvLinkUiEffect.InvalidateOffer else null)
    }
}
