package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.tvlink.handoff.HandoffSessionPort
import com.lagradost.cloudstream3.tvlink.handoff.HandoffTransportPort
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilities
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilityLookup
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingTransport
import com.lagradost.cloudstream3.tvlink.handoff.ReceiverHandoffSession
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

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
) : ReceiverHandoffSession, ProfileBindingTransport {
    private val lock = Any()
    private val sequence = AtomicLong(0L)
    @Volatile
    private var closed = false

    override fun isLive(): Boolean = !closed && liveCheck()

    override fun <T : Any> withLive(action: () -> T): T? = synchronized(lock) {
        if (closed || !liveCheck()) null else action()
    }

    override fun authorizePlay(): Boolean = isLive() && authorizePlayCheck()

    private fun encodeAndSend(build: () -> WireEnvelope): Boolean = try {
        sendEnvelope(build())
    } catch (_: Exception) {
        false
    }

    override fun sendStatus(status: HandoffStatus): Boolean =
        encodeAndSend { WireCodec.handoffStatusEnvelope(status, sequence.incrementAndGet()) }

    override fun sendOffer(offer: ProfileBindingOffer): Boolean =
        encodeAndSend { WireCodec.profileBindingOfferEnvelope(offer, sequence.incrementAndGet()) }

    override fun sendQuote(quote: ProfileBindingQuote): Boolean =
        encodeAndSend { WireCodec.profileBindingQuoteEnvelope(quote, sequence.incrementAndGet()) }

    override fun sendDecision(decision: ProfileBindingDecision): Boolean =
        encodeAndSend { WireCodec.profileBindingDecisionEnvelope(decision, sequence.incrementAndGet()) }

    /** Returns true only on the first close transition. */
    fun markClosed(): Boolean = synchronized(lock) {
        if (closed) false else {
            closed = true
            true
        }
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
}

/** Typed live-session gateway for the phone coordinator/backend worker. */
interface TvLinkPhoneLiveGateway {
    val targets: StateFlow<List<TvLinkPhoneTarget>>
    val incoming: SharedFlow<TvLinkPhoneInbound>
    suspend fun sendHandoff(handoff: Handoff): Boolean
    suspend fun sendOffer(offer: ProfileBindingOffer): Boolean
    suspend fun sendQuote(quote: ProfileBindingQuote): Boolean
    suspend fun sendDecision(decision: ProfileBindingDecision): Boolean
    suspend fun sendStatus(status: HandoffStatus): Boolean
    fun disconnect()
}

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

    override fun sendHandoff(handoff: Handoff): Boolean =
        runtime.sendHandoffBlocking(handoff)

    override fun sendOffer(offer: ProfileBindingOffer): Boolean =
        runtime.sendOfferBlocking(offer)

    override fun sendQuote(quote: ProfileBindingQuote): Boolean =
        runtime.sendQuoteBlocking(quote)

    override fun sendDecision(decision: ProfileBindingDecision): Boolean =
        runtime.sendDecisionBlocking(decision)

    override fun sendStatus(status: HandoffStatus): Boolean =
        runtime.sendStatusBlocking(status)
}

/** Real provider capability lookup for the phone mapper; lookup failures fail closed to phone. */
internal fun productionProviderCapabilityLookup(): ProviderCapabilityLookup =
    ProviderCapabilityLookup { source ->
        try {
            val api = APIHolder.getApiFromNameNull(source) ?: return@ProviderCapabilityLookup ProviderCapabilities()
            val methods = api.javaClass.methods
            val overridesInterceptor = methods.any { method ->
                method.name == "getVideoInterceptor" &&
                    method.declaringClass != MainAPI::class.java &&
                    MainAPI::class.java.isAssignableFrom(method.declaringClass)
            }
            val overridesVerifier = methods.any { method ->
                method.name == "extractorVerifierJob" &&
                    method.declaringClass != MainAPI::class.java &&
                    MainAPI::class.java.isAssignableFrom(method.declaringClass)
            }
            ProviderCapabilities(
                overridesVideoInterceptor = overridesInterceptor,
                overridesExtractorVerifier = overridesVerifier,
            )
        } catch (_: Throwable) {
            ProviderCapabilities(
                overridesVideoInterceptor = true,
                overridesExtractorVerifier = true,
            )
        }
    }
