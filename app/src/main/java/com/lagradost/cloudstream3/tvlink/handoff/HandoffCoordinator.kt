package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.tvlink.BindingConsentText
import com.lagradost.cloudstream3.tvlink.PROFILE_BINDING_SAVE_FAILED
import com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.tvlink.TvLinkProfileConsent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Injectable live-session snapshot port; real session owner supplies the current context. */
interface HandoffSessionPort {
    fun currentSession(): ProfileBindingSessionContext?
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

/**
 * Session-bound outbound transport port. Implementations must send only when the live session
 * still matches [binding]'s captured peer/device/token/generation under their own lock.
 */
interface HandoffTransportPort {
    fun sendOffer(offer: ProfileBindingOffer, binding: HandoffTransportBinding): Boolean
    fun sendQuote(quote: ProfileBindingQuote, binding: HandoffTransportBinding): Boolean
    fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding): Boolean
    fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding): Boolean
    fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean
}

/**
 * Adapter passed to [TvLinkProfileConsent] so its unbound [ProfileBindingTransport] calls are
 * emitted with the originating operation/session binding only. Fail-closed when no binding is
 * installed on the calling thread; never reads the current session at send time.
 */
internal class HandoffTransportRouter(
    private val transport: HandoffTransportPort,
) : ProfileBindingTransport {
    private val current = ThreadLocal<HandoffTransportBinding?>()

    fun <T> withBinding(binding: HandoffTransportBinding, block: () -> T): T {
        val previous = current.get()
        current.set(binding)
        return try {
            block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    override fun sendOffer(offer: ProfileBindingOffer): Boolean =
        current.get()?.let { transport.sendOffer(offer, it) } ?: false

    override fun sendQuote(quote: ProfileBindingQuote): Boolean =
        current.get()?.let { transport.sendQuote(quote, it) } ?: false

    override fun sendDecision(decision: ProfileBindingDecision): Boolean =
        current.get()?.let { transport.sendDecision(decision, it) } ?: false

    override fun sendStatus(status: HandoffStatus): Boolean =
        current.get()?.let { transport.sendStatus(status, it) } ?: false
}

/**
 * Opaque handle to exactly one phone send operation. The UI acts only through it; a handle whose
 * operation ended does nothing and logs only an operation name.
 */
class PhoneOperation internal constructor(private val owner: HandoffCoordinator) {
    fun allow(): Boolean = owner.allowBy(this)
    fun cancel(): Boolean = owner.cancelBy(this)
    override fun toString(): String = "PhoneOperation"
}

/** Bounded single-thread owner for consent network effects; a full queue fails closed. */
internal fun boundedEffectExecutor(): Executor = ThreadPoolExecutor(
    1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16),
    { r -> Thread(r, "tvlink-handoff-effects").apply { isDaemon = true } },
    ThreadPoolExecutor.AbortPolicy(),
)

/**
 * Phone-side handoff state machine. Owns one active send operation at a time, correlates every
 * status update with the UI [SendToTvRequest.operationId], drives real [TvLinkProfileConsent]
 * explicit dual approval, and starts the 10 s play-start timeout only after the Handoff is handed
 * to the transport. Raw media lives only in the pending in-memory mapping and is never logged.
 */
internal class HandoffCoordinator(
    private val sessionPort: HandoffSessionPort,
    private val transport: HandoffTransportPort,
    private val transportRouter: HandoffTransportRouter,
    private val consent: TvLinkProfileConsent,
    private val newConsentRequestId: () -> String = { ProfileBindingStore.newBindingId() },
    private val newHandoffId: () -> String = { ProfileBindingStore.newBindingId() },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val playStartTimeoutMs: Long = PROFILE_PLAY_START_TIMEOUT_MS,
    private val consentTimeoutMs: Long = PROFILE_CONSENT_TIMEOUT_MS,
    private val effects: Executor = boundedEffectExecutor(),
) {
    private class Pending(
        val operationToken: Long,
        val operationId: String,
        val peerId: String,
        val tvName: String,
        val mapped: MappedHandoff,
        val drops: List<DroppedSource>,
        val startPositionMs: Long?,
        val initialSession: ProfileBindingSessionContext,
        val completion: CompletableDeferred<Unit>,
        val handle: PhoneOperation,
        /** Absolute monotonic consent deadline from the first Offer; never reset. */
        val consentDeadlineMs: Long,
        var consentRequestId: String? = null,
        var handoffId: String? = null,
        var sentSession: ProfileBindingSessionContext? = null,
        var sentAtMillis: Long? = null,
    )

    private val lock = Any()
    /** Serial executor for consent-core transitions; deadline owner never waits on it. */
    private val consentSerial = Any()
    private val mutableStatus = MutableStateFlow(
        TvHandoffUpdate(operationId = null, status = TvHandoffStatus.Idle),
    )
    val status: StateFlow<TvHandoffUpdate> = mutableStatus

    private fun <T> onSerial(operation: String, block: () -> T): T? = try {
        val future = CompletableFuture<T>()
        try {
            effects.execute {
                try {
                    future.complete(block())
                } catch (error: Throwable) {
                    TvLinkFailureLog.log(operation, error)
                    future.completeExceptionally(error)
                }
            }
        } catch (error: Throwable) {
            TvLinkFailureLog.log("$operation-enqueue", error)
            future.completeExceptionally(error)
        }
        future.get()
    } catch (error: Throwable) {
        null
    }

    private var currentOperationId: String? = null
    private var currentOperationToken: Long = 0L
    private var pending: Pending? = null
    private var operationActive: Boolean = false

    /**
     * Claims a new UI operation synchronously before any async I/O. Returns the operation token
     * that all later map/reject/send/consent callbacks must carry, or 0 when another operation is
     * still active. A second send is never allowed to supersede the first: the active operation,
     * prompt, session and absolute deadline stay untouched.
     */
    fun begin(operationId: String): Long {
        synchronized(lock) {
            if (operationActive || pending != null) return 0L
            currentOperationToken += 1L
            currentOperationId = operationId
            operationActive = true
            return currentOperationToken
        }
    }

    /**
     * Explicit busy rejection for a second send that arrived while an operation was active.
     * Publishes a status tagged only with the rejected operation id; the active operation's state,
     * prompt, session and deadline are untouched.
     */
    fun rejectBusy(operationId: String, tvName: String) {
        val status = TvHandoffStatus.CantPlay(tvName, HandoffFailure.BUSY)
        synchronized(lock) {
            // Explicit rejection tagged with the second attempt's id, even when it collides
            // with the active id; active pending/prompt/session/deadline are never touched.
            mutableStatus.value = TvHandoffUpdate(operationId, status)
        }
    }

    /** Publishes a pre-send failure tagged with [operationId] if token and operation still match. */
    fun reject(
        operationToken: Long,
        operationId: String,
        tvName: String,
        failure: HandoffFailure,
        detail: String? = null,
        canPlayHere: Boolean = false,
    ) {
        val status = TvHandoffStatus.CantPlay(
            tvName = tvName,
            failure = failure,
            detail = if (failure == HandoffFailure.PROFILE_MISMATCH) detail else null,
            canPlayHere = canPlayHere && failure == HandoffFailure.DISCONNECTED,
        )
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId)) return
            val p = pending
            if (p != null && p.operationToken == operationToken) {
                pending = null
                p.completion.complete(Unit)
            }
            operationActive = false
            mutableStatus.value = TvHandoffUpdate(operationId, status)
        }
    }

    /**
     * Sends one already-mapped handoff after an existing binding check or explicit consent.
     * Suspends until the Handoff is handed to the transport (or fails/declines/times out).
     */
    suspend fun send(
        operationToken: Long,
        operationId: String,
        peerId: String,
        tvName: String,
        mapped: MappedHandoff,
        startPositionMs: Long?,
    ) {
        if (operationToken <= 0L) {
            rejectBusy(operationId, tvName)
            return
        }
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId) || !operationActive) return
        }
        val session = sessionPort.currentSession()
        val sessionFailure = validateSession(session, peerId)
        if (sessionFailure != null) {
            reject(
                operationToken = operationToken,
                operationId = operationId,
                tvName = tvName,
                failure = sessionFailure,
                canPlayHere = sessionFailure == HandoffFailure.DISCONNECTED,
            )
            return
        }
        val activeSession = session ?: return
        val completion = CompletableDeferred<Unit>()
        val drops = HandoffText.dropsOf(mapped.droppedBySource)
        val active = Pending(
            operationToken = operationToken,
            operationId = operationId,
            peerId = peerId,
            tvName = tvName,
            mapped = mapped,
            drops = drops,
            startPositionMs = startPositionMs,
            initialSession = activeSession,
            completion = completion,
            handle = PhoneOperation(this),
            consentDeadlineMs = clockMillis() + consentTimeoutMs,
        )
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId) || !operationActive) {
                completion.complete(Unit)
                return
            }
            pending = active
        }
        publish(operationToken, operationId, TvHandoffStatus.Sending(tvName, drops))

        try {
            val existingRef = consent.outgoingHandoffRef(activeSession)
            if (existingRef != null) {
                val gate = consent.authorizeExistingHandoff(existingRef, activeSession)
                if (gate.approved) {
                    sendHandoff(active, existingRef, activeSession)
                    completion.await()
                    return
                }
                if (gate.outcome == ProfileGateOutcome.profile_locked) {
                    failPending(active, HandoffFailure.PHONE_PROFILE_LOCKED)
                    return
                }
            }

            val consentRequestId = newConsentRequestId()
            synchronized(lock) {
                if (pending !== active || !isCurrentOperation(operationToken, operationId)) return
                active.consentRequestId = consentRequestId
            }
            val phoneProfile = activeSession.localProfile ?: run {
                failPending(active, HandoffFailure.DISCONNECTED, canPlayHere = true)
                return
            }
            // Start runs on the serial effect owner with an owner guard right before the effect, so
            // an old start can never run after (or overwrite) a newer operation's consent. The
            // deadline owner never waits on it: completion also ends via checkTimeouts.
            val queued = enqueue("consent-start") {
                val live = synchronized(lock) {
                    pending === active && isCurrentOperation(operationToken, operationId)
                }
                if (!live) return@enqueue
                val started = try {
                    synchronized(consentSerial) {
                        withTransportBinding(active) {
                            consent.startPhoneConsent(
                                requestId = consentRequestId,
                                phoneProfile = phoneProfile,
                                session = activeSession,
                            ) { approvedRequestId ->
                                onConsentApproved(operationToken, operationId, approvedRequestId)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("phone-consent-start", error)
                    failPending(active, HandoffFailure.NOT_READY)
                    return@enqueue
                }
                if (!started) {
                    val failure = if (activeSession.localProfile?.locked == true ||
                        isPinLockedState(consent.state.value)
                    ) {
                        HandoffFailure.PHONE_PROFILE_LOCKED
                    } else {
                        HandoffFailure.NOT_READY
                    }
                    failPending(active, failure)
                }
            }
            if (!queued) {
                failPending(active, HandoffFailure.NOT_READY)
                return
            }
            completion.await()
        } catch (cancel: CancellationException) {
            cancelOperation(operationToken, operationId)
            throw cancel
        }
    }

    fun onQuote(quote: ProfileBindingQuote, session: ProfileBindingSessionContext): Boolean {
        val active: Pending
        synchronized(lock) {
            val p = pending ?: return false
            if (p.consentRequestId != quote.requestId || p.sentAtMillis != null) return false
            if (!matchesPendingSession(p, session)) return false
            active = p
        }
        val accepted = onSerial("phone-quote") {
            synchronized(consentSerial) {
                withTransportBinding(active) { consent.onQuote(quote, session) }
            }
        } ?: run {
            failPending(active, HandoffFailure.NOT_READY)
            return false
        }
        if (!accepted) syncConsentFailure(active)
        return accepted
    }

    /** Prompt owner for the currently displayed phone prompt; derived once when the prompt is shown. */
    fun promptOwner(requestId: String): PhoneOperation? = synchronized(lock) {
        pending?.takeIf { it.consentRequestId == requestId && it.sentAtMillis == null }?.handle
    }

    internal fun allowBy(op: PhoneOperation): Boolean {
        val active = liveFor(op, "phone-allow") ?: return false
        val requestId = active.consentRequestId ?: return false
        val session = sessionPort.currentSession()
        if (session == null || !matchesPendingSession(active, session)) {
            failPending(active, HandoffFailure.DISCONNECTED, canPlayHere = true)
            return false
        }
        val accepted = onSerial("phone-allow") {
            synchronized(consentSerial) {
                withTransportBinding(active) { consent.onPhoneAllow(requestId, session) }
            }
        } ?: run {
            failPending(active, HandoffFailure.NOT_READY)
            return false
        }
        if (!accepted) syncConsentFailure(active)
        return accepted
    }

    internal fun cancelBy(op: PhoneOperation): Boolean {
        val active = liveFor(op, "phone-cancel") ?: return false
        val requestId = active.consentRequestId ?: return false
        val session = sessionPort.currentSession()?.takeIf { matchesPendingSession(active, it) }
            ?: active.initialSession
        onSerial("phone-cancel") {
            synchronized(consentSerial) {
                withTransportBinding(active) { consent.onPhoneCancel(requestId, session) }
            }
        }
        // Terminal-once even when the consent core had already dropped its request.
        finishPending(active.operationToken, active.operationId) { TvHandoffStatus.Declined }
        return true
    }

    private fun liveFor(op: PhoneOperation, name: String): Pending? {
        val p = synchronized(lock) {
            pending?.takeIf { it.handle === op && it.sentAtMillis == null }
        }
        if (p == null) TvLinkLog.log("op=$name dead-handle")
        return p
    }

    fun onTvDecision(decision: ProfileBindingDecision, session: ProfileBindingSessionContext): Boolean {
        val active: Pending
        synchronized(lock) {
            val p = pending ?: return false
            if (p.consentRequestId != decision.requestId || p.sentAtMillis != null) return false
            if (!matchesPendingSession(p, session)) return false
            active = p
        }
        val accepted = onSerial("phone-tv-decision") {
            synchronized(consentSerial) {
                withTransportBinding(active) { consent.onTvDecision(decision, session) }
            }
        } ?: run {
            failPending(active, HandoffFailure.NOT_READY)
            return false
        }
        if (!accepted) {
            syncConsentFailure(active)
            return false
        }
        if (!decision.approved) {
            finishPending(active.operationToken, active.operationId) { TvHandoffStatus.Declined }
        }
        return true
    }

    fun onHandoffStatus(status: HandoffStatus, session: ProfileBindingSessionContext): Boolean {
        synchronized(lock) {
            val p = pending ?: return false
            p.sentAtMillis ?: return false
            val handoffId = p.handoffId ?: return false
            if (status.id != handoffId) return false
            val sentSession = p.sentSession ?: return false
            val current = sessionPort.currentSession() ?: return false
            if (!sameSession(sentSession, session) || !sameSession(sentSession, current)) return false
            if (!sessionEligible(session) || !sessionEligible(current)) return false
            val next = when (status.state) {
                HandoffState.RECEIVED -> return true
                HandoffState.STARTED -> TvHandoffStatus.Playing(p.tvName, p.drops)
                HandoffState.REJECTED -> {
                    val reason = status.reason ?: return false
                    val failure = mapRejection(reason)
                    val detail = if (failure == HandoffFailure.PROFILE_MISMATCH) {
                        status.reasonDetail?.let { ProfileBindingBounds.safeReasonDetail(it) }
                    } else {
                        null
                    }
                    TvHandoffStatus.CantPlay(p.tvName, failure, detail = detail)
                }
            }
            pending = null
            p.completion.complete(Unit)
            if (isCurrentOperation(p.operationToken, p.operationId)) {
                operationActive = false
                mutableStatus.value = TvHandoffUpdate(p.operationId, next)
            }
        }
        return true
    }

    fun onSessionChanged(session: ProfileBindingSessionContext?) {
        var identityChanged = false
        var outcome: TvHandoffStatus = TvHandoffStatus.Idle
        synchronized(lock) {
            val p = pending ?: run {
                if (session == null) consent.onSessionDisconnected()
                return
            }
            if (session != null && sameSession(p.initialSession, session) && sessionEligible(session)) return
            pending = null
            p.completion.complete(Unit)
            operationActive = false
            identityChanged = session == null || !sameSessionIdentity(p.initialSession, session)
            val profile = session?.localProfile
            outcome = when {
                identityChanged -> TvHandoffStatus.CantPlay(
                    tvName = p.tvName,
                    failure = HandoffFailure.DISCONNECTED,
                    canPlayHere = true,
                )
                profile == null || profile.locked ->
                    TvHandoffStatus.CantPlay(p.tvName, HandoffFailure.PHONE_PROFILE_LOCKED)
                !sessionEligible(session) ->
                    TvHandoffStatus.CantPlay(p.tvName, HandoffFailure.NOT_READY)
                else -> TvHandoffStatus.Idle
            }
            if (isCurrentOperation(p.operationToken, p.operationId)) {
                mutableStatus.value = TvHandoffUpdate(p.operationId, outcome)
            }
        }
        if (identityChanged) {
            consent.onSessionDisconnected()
        } else if (session != null) {
            consent.onLocalProfileChanged(session.authenticatedPeerId, session.localProfile)
        }
    }

    fun onSessionDisconnected() = onSessionChanged(null)

    /** Unexpected typed inbound: safe log happens at caller; end the active op locally. */
    fun onUnexpectedInbound() {
        val active = synchronized(lock) { pending }
        if (active != null) {
            failPending(active, HandoffFailure.NOT_READY)
        } else {
            synchronized(lock) { operationActive = false }
        }
    }

    /**
     * Deadline owner: ends the local operation at its absolute consent deadline (from the first
     * Offer, never reset) or 10 s after send. Takes only the state lock; consent cancellation is
     * queued on the serial effect owner, so network I/O never delays the deadline.
     */
    fun checkTimeouts(nowMillis: Long = clockMillis()): Boolean {
        val active = synchronized(lock) { pending }
        if (active == null) {
            consent.checkTimeout(nowMillis)
            return false
        }
        val sentAt = active.sentAtMillis
        if (sentAt == null) {
            if (nowMillis < active.consentDeadlineMs) return false
            return failPending(active, HandoffFailure.CONSENT_TIMEOUT)
        }
        if (nowMillis - sentAt >= playStartTimeoutMs) {
            return failPending(active, HandoffFailure.TIMEOUT)
        }
        return false
    }

    private fun onConsentApproved(operationToken: Long, operationId: String, approvedRequestId: String) {
        val active: Pending
        synchronized(lock) {
            val p = pending ?: return
            if (!isCurrentOperation(operationToken, operationId)) return
            if (p.operationToken != operationToken || p.operationId != operationId) return
            if (p.consentRequestId != approvedRequestId) return
            if (p.sentAtMillis != null || p.handoffId != null) return
            active = p
        }
        val current = sessionPort.currentSession()
        if (current == null) {
            failPending(active, HandoffFailure.DISCONNECTED, canPlayHere = true)
            return
        }
        if (!sameSession(active.initialSession, current)) {
            val locked = current.localProfile?.locked == true
            if (locked) {
                failPending(active, HandoffFailure.PHONE_PROFILE_LOCKED)
            } else if (!sameSessionIdentity(active.initialSession, current)) {
                failPending(active, HandoffFailure.DISCONNECTED, canPlayHere = true)
            } else {
                finishPending(active.operationToken, active.operationId) { TvHandoffStatus.Idle }
            }
            return
        }
        if (current.localProfile?.locked == true) {
            failPending(active, HandoffFailure.PHONE_PROFILE_LOCKED)
            return
        }
        val ref = consent.outgoingHandoffRef(current)
        if (ref == null) {
            failPending(active, HandoffFailure.NOT_READY)
            return
        }
        val gate = consent.authorizeExistingHandoff(ref, current)
        if (!gate.approved) {
            val failure = if (gate.outcome == ProfileGateOutcome.profile_locked) {
                HandoffFailure.PHONE_PROFILE_LOCKED
            } else {
                HandoffFailure.NOT_READY
            }
            failPending(active, failure)
            return
        }
        sendHandoff(active, ref, current)
    }

    private fun sendHandoff(
        active: Pending,
        ref: ProfileBindingRef,
        session: ProfileBindingSessionContext,
    ) {
        val handoffId = newHandoffId()
        val handoff = Handoff(
            id = handoffId,
            leaseGen = 0L,
            profile = ref,
            header = active.mapped.header,
            episode = active.mapped.episode,
            siblings = null,
            links = active.mapped.links,
            subs = active.mapped.subs,
            preferredLink = active.mapped.preferredLink,
            startPositionMs = active.startPositionMs,
        )
        try {
            WireCodec.encode(WireCodec.handoffEnvelope(handoff, sequence = 0L))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            TvLinkFailureLog.log("handoff-encode", error)
            failPending(active, HandoffFailure.UNSUPPORTED)
            return
        }

        synchronized(lock) {
            if (pending !== active || !isCurrentOperation(active.operationToken, active.operationId)) return
            if (active.handoffId != null) return
            active.handoffId = handoffId
            active.sentSession = session
            active.sentAtMillis = clockMillis()
        }
        val sent = try {
            transport.sendHandoff(handoff, bindingOf(active))
        } catch (cancel: CancellationException) {
            cancelOperation(active.operationToken, active.operationId)
            throw cancel
        } catch (error: Exception) {
            TvLinkFailureLog.log("handoff-send", error)
            false
        }
        if (!sent) {
            failPending(active, HandoffFailure.DISCONNECTED, canPlayHere = true)
            return
        }
        synchronized(lock) {
            active.completion.complete(Unit)
        }
    }

    private fun failPending(
        active: Pending,
        failure: HandoffFailure,
        detail: String? = null,
        canPlayHere: Boolean = false,
    ): Boolean {
        return finishPending(active.operationToken, active.operationId) { p ->
            TvHandoffStatus.CantPlay(
                tvName = p.tvName,
                failure = failure,
                detail = if (failure == HandoffFailure.PROFILE_MISMATCH) detail else null,
                canPlayHere = canPlayHere && failure == HandoffFailure.DISCONNECTED,
            )
        }
    }

    private fun finishPending(
        operationToken: Long,
        operationId: String,
        build: (Pending) -> TvHandoffStatus,
    ): Boolean {
        val ended: Pending
        synchronized(lock) {
            val p = pending ?: return false
            if (p.operationToken != operationToken || p.operationId != operationId) return false
            pending = null
            p.completion.complete(Unit)
            if (isCurrentOperation(operationToken, operationId)) {
                operationActive = false
                mutableStatus.value = TvHandoffUpdate(operationId, build(p))
            }
            ended = p
        }
        enqueueConsentCancel(ended)
        return true
    }

    /** Best-effort exact-request cancel on the serial owner; no retry, remote ends on its own deadline. */
    private fun enqueueConsentCancel(p: Pending) {
        if (p.sentAtMillis != null) return
        val requestId = p.consentRequestId ?: return
        enqueue("consent-cancel") { cancelConsentFor(p, requestId) }
    }

    private fun enqueue(operation: String, task: () -> Unit): Boolean = try {
        effects.execute {
            try {
                task()
            } catch (error: Throwable) {
                TvLinkFailureLog.log(operation, error)
            }
        }
        true
    } catch (error: Throwable) {
        TvLinkFailureLog.log("$operation-enqueue", error)
        false
    }

    private fun syncConsentFailure(active: Pending) {
        if (active.sentAtMillis != null) return
        val state = consent.state.value as? ProfileBindingConsentUiState.Status ?: return
        when (state.message) {
            BindingConsentText.DECLINED ->
                finishPending(active.operationToken, active.operationId) { TvHandoffStatus.Declined }
            BindingConsentText.PIN_LOCKED ->
                failPending(active, HandoffFailure.PHONE_PROFILE_LOCKED)
            BindingConsentText.TIMED_OUT ->
                failPending(active, HandoffFailure.CONSENT_TIMEOUT)
            PROFILE_BINDING_SAVE_FAILED ->
                failPending(active, HandoffFailure.NOT_READY)
        }
    }

    internal fun cancelOperation(operationToken: Long, operationId: String) {
        val cancelled: Pending?
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId)) return
            val p = pending
            if (p != null && p.operationToken == operationToken && p.operationId == operationId) {
                pending = null
                p.completion.complete(Unit)
                cancelled = p
                operationActive = false
            } else if (operationActive) {
                // Cancellation during mapping/cache before a pending operation exists.
                cancelled = null
                operationActive = false
            } else {
                return
            }
        }
        cancelled?.let { enqueueConsentCancel(it) }
    }

    private fun cancelConsentFor(p: Pending, requestId: String) {
        val current = sessionPort.currentSession()
        val session = if (current != null && sameSession(p.initialSession, current)) {
            current
        } else {
            p.initialSession
        }
        // Only cancel the exact old request; if newer consent is active it is left untouched.
        try {
            synchronized(consentSerial) {
                withTransportBinding(p) { consent.onPhoneCancel(requestId, session) }
            }
        } catch (error: Throwable) {
            TvLinkFailureLog.log("phone-cancel-effect", error)
        }
    }

    private fun bindingOf(p: Pending): HandoffTransportBinding =
        HandoffTransportBinding(p.operationToken, p.operationId, p.initialSession)

    private fun <T> withTransportBinding(p: Pending, block: () -> T): T =
        transportRouter.withBinding(bindingOf(p), block)

    private fun publish(operationToken: Long, operationId: String, status: TvHandoffStatus) {
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId)) return
            mutableStatus.value = TvHandoffUpdate(operationId, status)
        }
    }

    private fun isCurrentOperation(operationToken: Long, operationId: String): Boolean =
        currentOperationToken == operationToken && currentOperationId == operationId

    private fun validateSession(
        session: ProfileBindingSessionContext?,
        peerId: String,
    ): HandoffFailure? {
        if (session == null) return HandoffFailure.DISCONNECTED
        if (session.localProfile?.locked == true) return HandoffFailure.PHONE_PROFILE_LOCKED
        if (session.localProfile == null) return HandoffFailure.DISCONNECTED
        if (!session.isValid() ||
            !session.authenticated ||
            !session.pinned ||
            !session.playGranted ||
            session.authenticatedPeerId != peerId
        ) {
            return HandoffFailure.DISCONNECTED
        }
        if (!session.isConsentEligible()) return HandoffFailure.NOT_READY
        return null
    }

    private fun matchesPendingSession(
        pending: Pending,
        session: ProfileBindingSessionContext,
    ): Boolean {
        if (!sameSession(pending.initialSession, session) || !sessionEligible(session)) return false
        val current = sessionPort.currentSession() ?: return false
        return sameSession(pending.initialSession, current) && sessionEligible(current)
    }

    private fun sessionEligible(session: ProfileBindingSessionContext): Boolean =
        session.pinned && session.authenticated && session.playGranted &&
            session.eligibleLocalHost && session.localAuthorized &&
            session.localProfile?.locked != true

    private fun sameSession(
        a: ProfileBindingSessionContext,
        b: ProfileBindingSessionContext,
    ): Boolean = sameSessionIdentity(a, b) && a.localProfile == b.localProfile

    private fun sameSessionIdentity(
        a: ProfileBindingSessionContext,
        b: ProfileBindingSessionContext,
    ): Boolean =
        a.authenticatedPeerId == b.authenticatedPeerId &&
            a.localDeviceId == b.localDeviceId &&
            a.sessionToken == b.sessionToken &&
            a.sessionGeneration == b.sessionGeneration

    private fun mapRejection(reason: HandoffReason): HandoffFailure = when (reason) {
        HandoffReason.not_ready -> HandoffFailure.NOT_READY
        HandoffReason.profile_locked -> HandoffFailure.PROFILE_LOCKED
        HandoffReason.profile_mismatch -> HandoffFailure.PROFILE_MISMATCH
        HandoffReason.unsupported -> HandoffFailure.UNSUPPORTED
        HandoffReason.busy -> HandoffFailure.BUSY
    }

    private fun isPinLockedState(state: ProfileBindingConsentUiState): Boolean =
        state is ProfileBindingConsentUiState.Status && state.message == BindingConsentText.PIN_LOCKED
}
