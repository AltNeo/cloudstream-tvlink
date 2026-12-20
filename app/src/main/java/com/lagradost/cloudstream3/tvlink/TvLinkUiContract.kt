package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

enum class TvLinkUiRole { TV, PHONE }
enum class TvLinkUiStatus { IDLE, CONNECTING, READY, ERROR }
enum class TvLinkUiPending { NONE, PAIR, RECONNECT }

class TvLinkQrPayload(val value: String) {
    override fun toString(): String = "TvLinkQrPayload(<redacted>)"
}

data class TvLinkUiState(
    val role: TvLinkUiRole,
    val status: TvLinkUiStatus = TvLinkUiStatus.IDLE,
    val pending: TvLinkUiPending = TvLinkUiPending.NONE,
    val pairedPeerId: String? = null,
    val qr: TvLinkQrPayload? = null,
    val qrGeneration: Int = 0,
    val error: String? = null,
)

sealed interface TvLinkUiEvent {
    data object IssueQr : TvLinkUiEvent
    class QrIssued(val generation: Int, val payload: TvLinkQrPayload) : TvLinkUiEvent
    class QrIssueFailed(val generation: Int) : TvLinkUiEvent
    /** Transient input. Keep out of saved state, diagnostics and logs. */
    class SubmitPairUri(val uri: String) : TvLinkUiEvent
    class PairingFinished(val peerId: String?) : TvLinkUiEvent
    class RestorePeer(val peerId: String) : TvLinkUiEvent
    class ConnectManual(val address: String) : TvLinkUiEvent
    class ReconnectFinished(val ready: Boolean) : TvLinkUiEvent
}

sealed interface TvLinkUiEffect {
    class RequestQr(val generation: Int) : TvLinkUiEffect
    /** Transient input. Release references after dispatch because String values cannot be wiped. */
    class PairUri(val uri: String) : TvLinkUiEffect
    class Reconnect(val peerId: String, val endpoint: ManualEndpoint) : TvLinkUiEffect
}

data class TvLinkUiUpdate(val state: TvLinkUiState, val effect: TvLinkUiEffect? = null)

interface TvLinkUiReducer {
    fun reduce(state: TvLinkUiState, event: TvLinkUiEvent): TvLinkUiUpdate
}
