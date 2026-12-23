package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Injectable live-session snapshot port; real session owner supplies the current context. */
interface HandoffSessionPort {
    fun currentSession(): ProfileBindingSessionContext?
    fun currentSessionForPeer(peerId: String): ProfileBindingSessionContext? =
        currentSession()?.takeIf { it.authenticatedPeerId == peerId }
}

/** Captured originating operation/session snapshot passed with every outbound frame. */
data class HandoffTransportBinding(
    val operationToken: Long,
    val operationId: String,
    val session: ProfileBindingSessionContext,
) {
    override fun toString(): String =
        "HandoffTransportBinding(operationToken=$operationToken, " +
            "hasOperationId=${operationId.isNotBlank()}, sessionGeneration=${session.sessionGeneration})"
}

interface HandoffTransportPort {
    fun sendOffer(offer: ProfileBindingOffer, binding: HandoffTransportBinding): Boolean
    fun sendQuote(quote: ProfileBindingQuote, binding: HandoffTransportBinding): Boolean
    fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding): Boolean
    fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding): Boolean
    fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean
}

/** Per-live-connection receiver authorization/session handle used by the actor effect runner. */
interface ReceiverHandoffSession : TvLaunchSession {
    val authenticatedPeerId: String
    val sessionToken: String
    val sessionGeneration: Long
    override fun isLive(): Boolean
    override fun <T : Any> withLive(action: () -> T): T?
    fun authorizePlay(): Boolean
    fun sendStatus(status: HandoffStatus): Boolean
}

/** Bounded single-thread owner for outbound effect execution; a full queue fails closed. */
internal fun boundedEffectExecutor(): Executor = ThreadPoolExecutor(
    1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16),
    { r -> Thread(r, "tvlink-actor-effects").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

/** Opaque UI handle to one phone actor operation; dead/foreign handles drop safely. */
class PhoneOperation internal constructor(
    private val allowAction: () -> Boolean,
    private val cancelAction: () -> Boolean,
) {
    fun allow(): Boolean = allowAction()
    fun cancel(): Boolean = cancelAction()
    override fun toString(): String = "PhoneOperation"
}
