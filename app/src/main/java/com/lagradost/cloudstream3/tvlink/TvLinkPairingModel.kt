package com.lagradost.cloudstream3.tvlink

/** Pure presentation rules for the pairing screen, kept out of Compose so they are unit-testable. */

internal fun tvLinkStatusText(state: TvLinkUiState): String = when {
    state.status == TvLinkUiStatus.ERROR -> state.error ?: "Pairing failed"
    state.role == TvLinkUiRole.TV -> when {
        state.qr != null -> "Waiting for phone..."
        state.pairedPhoneName != null -> "Paired with ${state.pairedPhoneName}"
        state.status == TvLinkUiStatus.CONNECTING -> "Creating QR code..."
        state.qrExpired -> "QR code expired. Show a new one to pair."
        else -> "Not showing a QR code"
    }
    state.pending == TvLinkUiPending.PAIR -> "Pairing..."
    state.pending == TvLinkUiPending.RECONNECT -> "Reconnecting..."
    state.pending == TvLinkUiPending.FORGET -> "Forgetting TV..."
    state.liveStatus == TvLinkPhoneStatus.READY -> "Connected"
    state.liveStatus == TvLinkPhoneStatus.CONNECTING -> "Connecting..."
    state.peers.isEmpty() -> "No saved TV"
    else -> "Not connected"
}

internal fun tvLinkPeerStatusText(state: TvLinkUiState, peer: TvLinkUiPeer): String {
    val live = state.livePeerId == peer.id
    return when {
        live && state.liveStatus == TvLinkPhoneStatus.READY -> "Connected"
        live && state.liveStatus == TvLinkPhoneStatus.CONNECTING -> "Connecting..."
        else -> "Unavailable. Open CloudStream on the TV"
    }
}

internal data class TvLinkControlSpec(val id: String, val enabled: Boolean)

/** Controls in DPAD focus order (top to bottom) with their enabled flags. */
internal fun tvLinkControls(state: TvLinkUiState): List<TvLinkControlSpec> {
    val usable = !state.runtimeFailed
    if (state.role == TvLinkUiRole.TV) {
        val specs = mutableListOf(TvLinkControlSpec("pair-phone", usable))
        if (state.qr != null) specs += TvLinkControlSpec("show-link", usable)
        return specs
    }
    val idle = usable && state.pending == TvLinkUiPending.NONE
    val specs = mutableListOf<TvLinkControlSpec>()
    for (peer in state.peers) {
        specs += TvLinkControlSpec("reconnect:${peer.id}", idle)
        specs += TvLinkControlSpec("forget:${peer.id}", usable && state.pending != TvLinkUiPending.FORGET)
    }
    specs += TvLinkControlSpec("pair-uri", idle)
    specs += TvLinkControlSpec("pair-tv", idle)
    if (state.pairedPeerId != null) {
        specs += TvLinkControlSpec("address", idle)
        specs += TvLinkControlSpec("connect-address", idle)
    }
    return specs
}
