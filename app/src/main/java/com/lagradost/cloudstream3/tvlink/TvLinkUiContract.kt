package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

enum class TvLinkUiRole { TV, PHONE }
enum class TvLinkUiStatus { IDLE, CONNECTING, READY, ERROR }
enum class TvLinkUiPending { NONE, PAIR, RECONNECT, FORGET }

enum class TvLinkPairingFailure { CANNOT_REACH, CODE_EXPIRED, OTHER }

internal sealed interface TvLinkPairingOutcome {
    data class Success(val peerId: String) : TvLinkPairingOutcome
    data class Failed(val failure: TvLinkPairingFailure) : TvLinkPairingOutcome
}

class TvLinkQrPayload(val value: String) {
    override fun toString(): String = "TvLinkQrPayload(<redacted>)"
}

/** Saved TV (phone role). The endpoint is only a reconnect hint. */
data class TvLinkUiPeer(val id: String, val name: String, val endpoint: String? = null)

data class TvLinkUiState(
    val role: TvLinkUiRole,
    val status: TvLinkUiStatus = TvLinkUiStatus.IDLE,
    val pending: TvLinkUiPending = TvLinkUiPending.NONE,
    val pairedPeerId: String? = null,
    val qr: TvLinkQrPayload? = null,
    val qrGeneration: Int = 0,
    val error: String? = null,
    /** Persisted TVs, loaded from trust storage; survives relaunch. */
    val peers: List<TvLinkUiPeer> = emptyList(),
    /** Truthful live connection to [livePeerId], from the phone runtime. */
    val liveStatus: TvLinkPhoneStatus = TvLinkPhoneStatus.UNAVAILABLE,
    val livePeerId: String? = null,
    /** Runtime failed to initialize; actions are disabled. */
    val runtimeFailed: Boolean = false,
    /** True once a TV offer expired or was invalidated; cleared by the next issue. */
    val qrExpired: Boolean = false,
    /** TV only: user explicitly revealed the pairing link text for manual transfer. */
    /** TV role: name of the phone that just completed pairing with the current offer. */
    val pairedPhoneName: String? = null,
    /** TV role: exact peer awaiting explicit Forget confirmation; null when closed. */
    val forgetConfirmPeerId: String? = null,
    /** TV role: exact peer currently paired with this pairing success. */
    val pairedPhoneId: String? = null,
    /** TV role: authenticated live peers (display readiness only). */
    val connectedPeerIds: Set<String> = emptySet(),
)

sealed interface TvLinkUiEvent {
    data object IssueQr : TvLinkUiEvent
    class QrIssued(val generation: Int, val payload: TvLinkQrPayload) : TvLinkUiEvent
    class QrIssueFailed(val generation: Int) : TvLinkUiEvent
    /** Transient input. Keep out of saved state, diagnostics and logs. */
    class SubmitPairUri(val uri: String) : TvLinkUiEvent
    class PairingFinished(val peerId: String?, val failure: TvLinkPairingFailure? = null) : TvLinkUiEvent
    class RestorePeer(val peerId: String) : TvLinkUiEvent
    class ConnectManual(val address: String) : TvLinkUiEvent
    class ReconnectFinished(val ready: Boolean) : TvLinkUiEvent
    class ReconnectSaved(val peerId: String) : TvLinkUiEvent
    class ForgetPeer(val peerId: String) : TvLinkUiEvent
    /** TV role: open confirmation for this exact phone (never deletes by name). */
    class RequestForget(val peerId: String) : TvLinkUiEvent
    data object CancelForget : TvLinkUiEvent
    /** TV role: explicit confirmation. Only deletes if it matches the open peer. */
    class ConfirmForget(val peerId: String) : TvLinkUiEvent
    class ForgetFinished(val peerId: String, val ok: Boolean) : TvLinkUiEvent
    class PeersLoaded(val peers: List<TvLinkUiPeer>) : TvLinkUiEvent
    /** TV role: an authenticated pairing exchange completed for [peerId]. */
    class PairingSucceeded(val peerId: String, val name: String) : TvLinkUiEvent
    /** TV role: authenticated live-session peers changed. */
    class ConnectedPeersChanged(val peerIds: Set<String>) : TvLinkUiEvent
    class PhoneStateChanged(val status: TvLinkPhoneStatus, val peerId: String?) : TvLinkUiEvent
    /** The five-minute offer for [generation] ended. */
    class QrExpired(val generation: Int) : TvLinkUiEvent
    /** Screen left the foreground: the TV offer is invalidated. */
    data object Hidden : TvLinkUiEvent
    /** TV only: toggle the optional selectable pairing link text. */
    /** The code scanner could not run: still downloading, or unavailable. Cancel is not an event. */
    class ScanUnavailable(val downloading: Boolean) : TvLinkUiEvent
    data object RuntimeFailed : TvLinkUiEvent
}

sealed interface TvLinkUiEffect {
    class RequestQr(val generation: Int) : TvLinkUiEffect
    /** Transient input. Release references after dispatch because String values cannot be wiped. */
    class PairUri(val uri: String) : TvLinkUiEffect
    class Reconnect(val peerId: String, val endpoint: ManualEndpoint) : TvLinkUiEffect
    class ReconnectSaved(val peerId: String) : TvLinkUiEffect
    class ForgetPeer(val peerId: String) : TvLinkUiEffect
    /** Cancel QR work and invalidate the outstanding TV offer. */
    data object InvalidateOffer : TvLinkUiEffect
}

data class TvLinkUiUpdate(val state: TvLinkUiState, val effect: TvLinkUiEffect? = null)

interface TvLinkUiReducer {
    fun reduce(state: TvLinkUiState, event: TvLinkUiEvent): TvLinkUiUpdate
}
