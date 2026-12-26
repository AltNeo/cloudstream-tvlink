package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.tvlink.handoff.HandoffSessionPort
import com.lagradost.cloudstream3.tvlink.handoff.HandoffTransportBinding
import com.lagradost.cloudstream3.tvlink.handoff.HandoffTransportPort
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilities
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilityLookup
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingTransport
import com.lagradost.cloudstream3.tvlink.handoff.ReceiverHandoffSession
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Safe runtime-failure log: fixed operation name + exception class only, never messages/values. */
internal object TvLinkFailureLog {
    fun log(operation: String, error: Throwable) {
        val cls = error::class.java.simpleName.takeIf { it.isNotBlank() } ?: "Throwable"
        val field = (error as? com.lagradost.cloudstream3.lanlink.wire.WireFormatException)?.field?.name
        val suffix = if (field != null) " field=$field" else ""
        TvLinkLog.log("op=$operation class=$cls$suffix")
    }
}
/**
 * Exact live receiver-session adapter. Every send/status/launch handle is bound to this
 * connection object, its unique session token/generation, and the runtime's live check.
 */
internal class ReceiverSessionTransport(
    val canonicalSession: Any,
    override val authenticatedPeerId: String,
    override val sessionToken: String,
    override val sessionGeneration: Long,
    private val sendEnvelope: (WireEnvelope) -> Boolean,
    private val liveCheck: () -> Boolean,
    private val authorizePlayCheck: () -> Boolean,
    private val closeOnFailure: () -> Unit = {},
    private val authorizeControlCheck: () -> Boolean = { authorizePlayCheck() },
) : ReceiverHandoffSession, ProfileBindingTransport {
    /** Guards withLive actions and the close transition only; never held across a socket write. */
    private val lock = Any()
    /** Orders sequence numbers with their writes; a stuck socket write blocks other senders, never main callers. */
    private val sendLock = Any()
    private val sequence = AtomicLong(0L)
    @Volatile
    private var closed = false

    override fun isLive(): Boolean = !closed && liveCheck()

    override fun <T : Any> withLive(action: () -> T): T? = synchronized(lock) {
        if (closed || !liveCheck()) null else action()
    }

    override fun authorizePlay(): Boolean = isLive() && authorizePlayCheck()

    fun authorizeControl(): Boolean = isLive() && authorizeControlCheck()

    private fun encodeAndSend(build: () -> WireEnvelope): Boolean = synchronized(sendLock) {
        if (closed || !liveCheck()) return false
        try {
            sendEnvelope(build())
        } catch (error: Exception) {
            TvLinkFailureLog.log("receiver-send", error)
            false
        }
    }

    override fun sendStatus(status: HandoffStatus): Boolean {
        if (status.state == HandoffState.REJECTED) {
            TvLinkLog.log("handoff reject reason=${status.reason?.name ?: "unsupported"}")
        }
        return encodeAndSend { WireCodec.handoffStatusEnvelope(status, sequence.incrementAndGet()) }
    }

    override fun sendOffer(offer: ProfileBindingOffer): Boolean =
        encodeAndSend { WireCodec.profileBindingOfferEnvelope(offer, sequence.incrementAndGet()) }

    override fun sendQuote(quote: ProfileBindingQuote): Boolean =
        encodeAndSend { WireCodec.profileBindingQuoteEnvelope(quote, sequence.incrementAndGet()) }

    override fun sendDecision(decision: ProfileBindingDecision): Boolean =
        encodeAndSend { WireCodec.profileBindingDecisionEnvelope(decision, sequence.incrementAndGet()) }

    fun sendPlayerSnapshot(snapshot: PlayerSnapshot): Boolean =
        encodeAndSend { WireCodec.playerSnapshotEnvelope(snapshot, sequence.incrementAndGet()) }

    fun sendRemoteStatus(status: com.lagradost.cloudstream3.lanlink.wire.RemoteStatus): Boolean =
        encodeAndSend { WireCodec.remoteStatusEnvelope(status, sequence.incrementAndGet()) }

    fun sendContinueWatchingRequest(request: ContinueWatchingRequest): Boolean =
        encodeAndSend { WireCodec.continueWatchingRequestEnvelope(request, sequence.incrementAndGet()) }

    fun sendContinueWatchingCancel(cancel: ContinueWatchingCancel): Boolean =
        encodeAndSend { WireCodec.continueWatchingCancelEnvelope(cancel, sequence.incrementAndGet()) }

    fun sendKeepAlive(): Boolean =
        encodeAndSend { WireCodec.keepAliveEnvelope(sequence.incrementAndGet()) }

    fun sendProgressClock(clock: com.lagradost.cloudstream3.lanlink.wire.ProgressClock): Boolean =
        encodeAndSend { WireCodec.progressClockEnvelope(clock, sequence.incrementAndGet()) }

    fun sendProgressSummaryPage(page: com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage): Boolean =
        encodeAndSend { WireCodec.progressSummaryPageEnvelope(page, sequence.incrementAndGet()) }

    fun sendProgressRequestPage(page: com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage): Boolean =
        encodeAndSend { WireCodec.progressRequestPageEnvelope(page, sequence.incrementAndGet()) }

    fun sendProgressEntryPage(page: com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage): Boolean =
        encodeAndSend { WireCodec.progressEntryPageEnvelope(page, sequence.incrementAndGet()) }

    /** Returns true only on the first close transition. */
    fun markClosed(): Boolean = synchronized(lock) {
        if (closed) false else {
            closed = true
            true
        }
    }

    /** Exact-owned-session terminal failure cleanup: fence handle and close backing session. */
    internal fun failClosed() {
        synchronized(lock) { closed = true }
        closeOnFailure()
    }

    override fun toString(): String =
        "ReceiverSessionTransport(peerPresent=${authenticatedPeerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration, live=${isLive()})"
}

/** Runtime port receiving exact live-session open/close and decoded typed payloads. */
internal interface ReceiverSessionPort {
    fun onSessionOpened(session: ReceiverSessionTransport)
    fun onSessionClosed(session: ReceiverSessionTransport)
    fun onPayload(session: ReceiverSessionTransport, payload: Any): Boolean
}

data class TvLinkPhoneTarget(
    val peerId: String,
    val displayName: String?,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "TvLinkPhoneTarget(peerPresent=${peerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

sealed interface TvLinkPhoneInbound {
    data class Status(val status: HandoffStatus) : TvLinkPhoneInbound
    data class Quote(val quote: ProfileBindingQuote) : TvLinkPhoneInbound
    data class Decision(val decision: ProfileBindingDecision) : TvLinkPhoneInbound
    data class Offer(val offer: ProfileBindingOffer) : TvLinkPhoneInbound
    data class PlayerSnapshot(val snapshot: com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot) : TvLinkPhoneInbound
    data class ContinueWatchingRequest(val request: com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest) : TvLinkPhoneInbound
    data class ContinueWatchingCancel(val cancel: com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel) : TvLinkPhoneInbound
}

/** Inbound event bound to the exact originating live session snapshot (never currentSession). */
data class TvLinkPhoneSessionInbound(
    val target: TvLinkPhoneTarget,
    val message: TvLinkPhoneInbound,
) {
    override fun toString(): String =
        "TvLinkPhoneSessionInbound(target=$target, message=${message.javaClass.simpleName})"
}

/** Typed live-session gateway for the phone coordinator/backend worker. */
interface TvLinkPhoneLiveGateway {
    val targets: StateFlow<List<TvLinkPhoneTarget>>
    val incoming: SharedFlow<TvLinkPhoneSessionInbound>
    suspend fun sendHandoff(handoff: Handoff, expectedSessionToken: String, expectedSessionGeneration: Long): Boolean
    suspend fun sendOffer(offer: ProfileBindingOffer, expectedSessionToken: String, expectedSessionGeneration: Long): Boolean
    suspend fun sendQuote(quote: ProfileBindingQuote, expectedSessionToken: String, expectedSessionGeneration: Long): Boolean
    suspend fun sendDecision(decision: ProfileBindingDecision, expectedSessionToken: String, expectedSessionGeneration: Long): Boolean
    suspend fun sendStatus(status: HandoffStatus, expectedSessionToken: String, expectedSessionGeneration: Long): Boolean
    suspend fun sendPlayerCommand(
        command: PlayerCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = false
    suspend fun sendPlayerOptionCommand(
        command: PlayerOptionCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = false
    suspend fun sendPlayerVolumeCommand(
        command: PlayerVolumeCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = false
    suspend fun sendContinueWatchingResult(
        result: ContinueWatchingResult,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = false
    suspend fun sendPlayerEpisodeCommand(
        command: PlayerEpisodeCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean
    fun disconnect()
}

internal fun isHandoffOrConsentPayload(payload: Any): Boolean =
    payload is Handoff || payload is HandoffStatus ||
        payload is ProfileBindingOffer || payload is ProfileBindingQuote ||
        payload is ProfileBindingDecision

/**
 * Phone live adapter joining the runtime's real live-session socket transport into the
 * coordinator/backend's HandoffSessionPort + HandoffTransportPort contracts.
 * [contextProvider] is called fresh on every gate/session check and must derive the
 * session peer/token/generation/localDeviceId/profile/grant from actual runtime+host state.
 */
internal class PhoneLiveHandoffAdapter(
    private val runtime: TvLinkPhoneRuntime,
    private val contextProvider: (TvLinkPhoneTarget) -> ProfileBindingSessionContext?,
) : HandoffSessionPort, HandoffTransportPort {
    override fun currentSession(): ProfileBindingSessionContext? {
        val target = runtime.targets.value.firstOrNull() ?: return null
        return contextProvider(target)
    }

    override fun currentSessionForPeer(peerId: String): ProfileBindingSessionContext? {
        val target = runtime.targets.value.firstOrNull { it.peerId == peerId } ?: return null
        return contextProvider(target)
    }

    private fun validBinding(binding: HandoffTransportBinding): ProfileBindingSessionContext? {
        val session = binding.session
        if (binding.operationToken <= 0L || binding.operationId.isBlank()) return null
        if (session.authenticatedPeerId.isBlank() || session.localDeviceId.isBlank()) return null
        if (session.sessionToken.isBlank() || session.sessionGeneration < 1L) return null
        return session
    }

    override fun sendOffer(offer: ProfileBindingOffer, binding: HandoffTransportBinding): Boolean {
        val s = validBinding(binding) ?: return false
        return runtime.sendOfferBlocking(offer, s.authenticatedPeerId, s.localDeviceId, s.sessionToken, s.sessionGeneration)
    }

    override fun sendQuote(quote: ProfileBindingQuote, binding: HandoffTransportBinding): Boolean {
        val s = validBinding(binding) ?: return false
        return runtime.sendQuoteBlocking(quote, s.authenticatedPeerId, s.localDeviceId, s.sessionToken, s.sessionGeneration)
    }

    override fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding): Boolean {
        val s = validBinding(binding) ?: return false
        return runtime.sendDecisionBlocking(decision, s.authenticatedPeerId, s.localDeviceId, s.sessionToken, s.sessionGeneration)
    }

    override fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding): Boolean {
        val s = validBinding(binding) ?: return false
        return runtime.sendStatusBlocking(status, s.authenticatedPeerId, s.localDeviceId, s.sessionToken, s.sessionGeneration)
    }

    override fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean {
        val s = validBinding(binding) ?: return false
        return runtime.sendHandoffBlocking(handoff, s.authenticatedPeerId, s.localDeviceId, s.sessionToken, s.sessionGeneration)
    }
}

/** Extractor source names need not identify a provider. TV playback applies installed hooks. */
internal fun productionProviderCapabilityLookup(): ProviderCapabilityLookup =
    ProviderCapabilityLookup { ProviderCapabilities() }
