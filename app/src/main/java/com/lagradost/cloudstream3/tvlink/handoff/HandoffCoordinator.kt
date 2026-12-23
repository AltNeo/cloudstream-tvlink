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
import com.lagradost.cloudstream3.tvlink.TvLinkProfileConsent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val playStartTimeoutMs: Long = PROFILE_PLAY_START_TIMEOUT_MS,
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
        var consentRequestId: String? = null,
        var handoffId: String? = null,
        var sentSession: ProfileBindingSessionContext? = null,
        var sentAtMillis: Long? = null,
    )

    private val lock = Any()
    private val mutableStatus = MutableStateFlow(
        TvHandoffUpdate(operationId = null, status = TvHandoffStatus.Idle),
    )
    val status: StateFlow<TvHandoffUpdate> = mutableStatus

    private data class SupersededConsent(
        val binding: HandoffTransportBinding,
        val requestId: String,
    )

    private var currentOperationId: String? = null
    private var currentOperationToken: Long = 0L
    private var pending: Pending? = null
    private val supersededConsents = ArrayList<SupersededConsent>()

    /**
     * Claims a new UI operation synchronously before any async I/O. Returns the operation token
     * that all later map/reject/send/consent callbacks must carry; older tokens can never take
     * over a newer operation even when their I/O is slow or non-cooperative.
     */
    fun begin(operationId: String): Long {
        val old: Pending?
        val token: Long
        synchronized(lock) {
            old = pending
            if (old != null && old.sentAtMillis == null) {
                old.consentRequestId?.let { requestId ->
                    supersededConsents += SupersededConsent(bindingOf(old), requestId)
                }
            }
            pending = null
            old?.completion?.complete(Unit)
            currentOperationToken += 1L
            currentOperationId = operationId
            token = currentOperationToken
        }
        return token
    }

    /**
     * Runs on the IO dispatcher after [begin]. Cancels only the exact superseded consent requests
     * captured earlier; stale cancellation can never touch a newer consent request.
     */
    fun cancelSuperseded() {
        val entries = synchronized(lock) {
            if (supersededConsents.isEmpty()) return
            ArrayList(supersededConsents).also { supersededConsents.clear() }
        }
        for (entry in entries) {
            transportRouter.withBinding(entry.binding) {
                consent.onPhoneCancel(entry.requestId, entry.binding.session)
            }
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
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId)) return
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
        )
        synchronized(lock) {
            if (!isCurrentOperation(operationToken, operationId)) {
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
            val phoneProfile = activeSession.localProfile ?: return
            val started = withTransportBinding(active) {
                consent.startPhoneConsent(
                    requestId = consentRequestId,
                    phoneProfile = phoneProfile,
                    session = activeSession,
                ) { approvedRequestId ->
                    onConsentApproved(operationToken, operationId, approvedRequestId)
                }
            }
            if (!started) {
                val failure = if (activeSession.localProfile?.locked == true) {
                    HandoffFailure.PHONE_PROFILE_LOCKED
                } else if (isPinLockedState(consent.state.value)) {
                    HandoffFailure.PHONE_PROFILE_LOCKED
                } else {
                    HandoffFailure.NOT_READY
                }
                failPending(active, failure)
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
        val accepted = withTransportBinding(active) { consent.onQuote(quote, session) }
        if (!accepted) syncConsentFailure(active)
        return accepted
    }

    fun onPhoneAllow(requestId: String, session: ProfileBindingSessionContext): Boolean {
        val active: Pending
        synchronized(lock) {
            val p = pending ?: return false
            if (p.consentRequestId != requestId || p.sentAtMillis != null) return false
            if (!matchesPendingSession(p, session)) return false
            active = p
        }
        val accepted = withTransportBinding(active) { consent.onPhoneAllow(requestId, session) }
        if (!accepted) syncConsentFailure(active)
        return accepted
    }

    fun onPhoneCancel(requestId: String, session: ProfileBindingSessionContext): Boolean {
        val active: Pending
        synchronized(lock) {
            val p = pending ?: return false
            if (p.consentRequestId != requestId || p.sentAtMillis != null) return false
            if (!matchesPendingSession(p, session)) return false
            active = p
        }
        val accepted = withTransportBinding(active) { consent.onPhoneCancel(requestId, session) }
        if (!accepted) return false
        finishPending(active.operationToken, active.operationId) { TvHandoffStatus.Declined }
        return true
    }

    fun onTvDecision(decision: ProfileBindingDecision, session: ProfileBindingSessionContext): Boolean {
        val active: Pending
        synchronized(lock) {
            val p = pending ?: return false
            if (p.consentRequestId != decision.requestId || p.sentAtMillis != null) return false
            if (!matchesPendingSession(p, session)) return false
            active = p
        }
        val accepted = withTransportBinding(active) { consent.onTvDecision(decision, session) }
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
            if (session != null && sameSession(p.initialSession, session)) return
            pending = null
            p.completion.complete(Unit)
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

    /** Resumes consent timeout (60 s core) or play-start timeout (10 s from send), not both. */
    fun checkTimeouts(nowMillis: Long = clockMillis()): Boolean {
        val active = synchronized(lock) { pending }
        if (active == null) {
            consent.checkTimeout(nowMillis)
            return false
        }
        val sentAt = active.sentAtMillis
        if (sentAt == null) {
            val consentRequestId = active.consentRequestId ?: return false
            val timedOut = withTransportBinding(active) {
                consent.checkTimeout(nowMillis)
            }
            if (timedOut) {
                failPending(active, HandoffFailure.CONSENT_TIMEOUT)
                return true
            }
            return false
        }
        if (nowMillis - sentAt >= playStartTimeoutMs) {
            failPending(active, HandoffFailure.TIMEOUT)
            return true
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
        } catch (_: Exception) {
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
        } catch (_: Exception) {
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
    ) {
        finishPending(active.operationToken, active.operationId) { p ->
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
        synchronized(lock) {
            val p = pending ?: return false
            if (p.operationToken != operationToken || p.operationId != operationId) return false
            pending = null
            p.completion.complete(Unit)
            if (isCurrentOperation(operationToken, operationId)) {
                mutableStatus.value = TvHandoffUpdate(operationId, build(p))
            }
            return true
        }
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
        var cancelled: Pending? = null
        synchronized(lock) {
            val p = pending ?: return
            if (p.operationToken != operationToken || p.operationId != operationId) return
            if (!isCurrentOperation(operationToken, operationId)) return
            pending = null
            p.completion.complete(Unit)
            cancelled = p
        }
        cancelled?.let { p ->
            if (p.sentAtMillis == null) cancelConsentFor(p)
        }
    }

    private fun cancelConsentFor(p: Pending) {
        val requestId = p.consentRequestId ?: return
        if (p.sentAtMillis != null) return
        val current = sessionPort.currentSession()
        val session = if (current != null && sameSession(p.initialSession, current)) {
            current
        } else {
            p.initialSession
        }
        // Only cancel the exact old request; if newer consent is active it is left untouched.
        withTransportBinding(p) { consent.onPhoneCancel(requestId, session) }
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
        if (!sameSession(pending.initialSession, session)) return false
        val current = sessionPort.currentSession() ?: return false
        return sameSession(pending.initialSession, current)
    }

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
