package com.lagradost.cloudstream3.tvlink

/** Pure presentation rules for the pairing screen, kept out of Compose so they are unit-testable. */

internal fun tvLinkStatusText(state: TvLinkUiState): String = when {
    state.status == TvLinkUiStatus.ERROR -> state.error ?: "Pairing failed"
    state.role == TvLinkUiRole.TV -> when {
        state.qr != null -> "Waiting for phone..."
        state.pairedPhoneName != null -> "Paired with ${safePhoneName(state.pairedPhoneName)}"
        state.status == TvLinkUiStatus.CONNECTING -> "Creating QR code..."
        state.qrExpired -> "QR code expired. Show a new one to pair."
        else -> "Select Show QR code to start"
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
internal fun tvLinkControls(
    state: TvLinkUiState,
    pasteOpen: Boolean = false,
    linkText: String = "",
): List<TvLinkControlSpec> {
    val usable = !state.runtimeFailed
    if (state.role == TvLinkUiRole.TV) {
        val idle = usable && state.pending == TvLinkUiPending.NONE
        val specs = mutableListOf(TvLinkControlSpec("pair-phone", idle && state.forgetConfirmPeerId == null))
        val confirming = state.forgetConfirmPeerId
        if (confirming != null) {
            specs += TvLinkControlSpec("confirm-forget:$confirming", idle)
            specs += TvLinkControlSpec("cancel-forget", usable && state.pending != TvLinkUiPending.FORGET)
        } else {
            for (peer in state.peers) specs += TvLinkControlSpec("forget:${peer.id}", idle)
        }
        return specs
    }
    val idle = usable && state.pending == TvLinkUiPending.NONE
    val specs = mutableListOf(TvLinkControlSpec("scan-qr", idle))
    for (peer in state.peers) {
        specs += TvLinkControlSpec("reconnect:${peer.id}", idle)
        specs += TvLinkControlSpec("forget:${peer.id}", usable && state.pending != TvLinkUiPending.FORGET)
    }
    specs += TvLinkControlSpec("paste-toggle", usable)
    if (pasteOpen) {
        specs += TvLinkControlSpec("pair-uri", idle)
        specs += TvLinkControlSpec("pair-link", idle && linkText.isNotBlank())
    }
    if (state.pairedPeerId != null) {
        specs += TvLinkControlSpec("address", idle)
        specs += TvLinkControlSpec("connect-address", idle)
    }
    return specs
}

internal fun safePhoneName(raw: String): String = BindingConsentText.clean(raw, "Phone")

/** Full paired-phone list for the TV screen; duplicate names get a short bounded suffix. */
internal fun tvLinkPairedNames(peers: List<TvLinkUiPeer>): List<String> {
    val base = peers.map { safePhoneName(it.name) }
    val totals = base.groupingBy { it }.eachCount()
    val ordinals = HashMap<String, Int>()
    return base.map { name ->
        val total = totals[name] ?: 1
        if (total <= 1) {
            name
        } else {
            val ordinal = (ordinals[name] ?: 0) + 1
            ordinals[name] = ordinal
            val suffix = " ($ordinal)"
            val room = (BindingConsentText.MAX_NAME_CHARS - suffix.length).coerceAtLeast(1)
            truncateCodePoints(name, room) + suffix
        }
    }
}

private fun truncateCodePoints(value: String, maxCodePoints: Int): String {
    var count = 0
    var index = 0
    while (index < value.length && count < maxCodePoints) {
        val codePoint = value.codePointAt(index)
        index += Character.charCount(codePoint)
        count++
    }
    return value.substring(0, index)
}

internal fun tvLinkPhoneReadiness(state: TvLinkUiState, peer: TvLinkUiPeer): String =
    if (peer.id in state.connectedPeerIds) "Connected" else "Not connected"
