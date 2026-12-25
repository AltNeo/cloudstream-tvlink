package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef

internal const val ACTOR_EFFECT_BOUND_MS = 10_000L

internal data class ActorOrigin(
    val sessionInstanceId: Long,
    val peerId: String,
) {
    override fun toString(): String =
        "ActorOrigin(sessionInstanceId=$sessionInstanceId, peerPresent=${peerId.isNotBlank()})"
}

internal data class PhoneReducerContext(
    val session: ProfileBindingSessionContext,
    val sessionInstanceId: Long,
) {
    fun origin(): ActorOrigin = ActorOrigin(sessionInstanceId, session.authenticatedPeerId)
}

internal fun originOf(ctx: ProfileBindingSessionContext, sessionInstanceId: Long): ActorOrigin =
    ActorOrigin(sessionInstanceId, ctx.authenticatedPeerId)

internal fun isLiveEligible(ctx: ProfileBindingSessionContext?): Boolean =
    ctx != null && ctx.isConsentEligible() && ctx.localProfile?.locked == false

internal fun disconnectedCtx(ctx: ProfileBindingSessionContext): ProfileBindingSessionContext =
    ctx.copy(pinned = false, authenticated = false, playGranted = false, eligibleLocalHost = false)

internal enum class IdPurpose { CONSENT_REQUEST_ID, HANDOFF_ID, BINDING_ID }

internal sealed interface ActorInFlight
internal sealed interface PhoneInFlight : ActorInFlight {
    data object Lookup : PhoneInFlight
    data class NewId(val purpose: IdPurpose) : PhoneInFlight
    data object SendOffer : PhoneInFlight
    data object SendDecision : PhoneInFlight
    data object Persist : PhoneInFlight
    data class SendHandoff(val handoffId: String) : PhoneInFlight
}
internal data class PendingEffect<K : ActorInFlight>(val kind: K, val boundUntil: Long)

internal data class PhoneReducerOperation(
    val actorOpId: Long,
    val uiOperationId: String,
    val peerId: String,
    val tvName: String,
    val request: SendToTvRequest,
    val origin: ActorOrigin,
    val phoneProfile: ProfileSnapshot,
    val drops: List<DroppedSource> = emptyList(),
)
internal data class PhoneHandle(val origin: ActorOrigin, val actorOpId: Long)

internal sealed interface PhonePhase
internal data object PhoneIdle : PhonePhase
internal data class PhoneCheckBinding(val op: PhoneReducerOperation, val lookupEffectId: String) : PhonePhase
internal enum class PhoneConsentSubphase { NEW_REQUEST_ID, SENDING_OFFER, WAIT_QUOTE, PROMPT, PERSISTING }
internal data class PhoneConsenting(
    val op: PhoneReducerOperation,
    val subphase: PhoneConsentSubphase,
    val requestId: String? = null,
    val quote: ProfileBindingQuote? = null,
    val localApproved: Boolean = false,
    val tvApproved: Boolean = false,
    val phoneDecision: ProfileBindingDecision? = null,
    val tvDecision: ProfileBindingDecision? = null,
    val consentDeadlineMs: Long? = null,
    val offerIssuedAtMs: Long? = null,
    val offerSentAtMs: Long? = null,
) : PhonePhase
internal enum class PhoneSendStage { NEW_HANDOFF_ID, SENDING_HANDOFF, WAITING_STATUS }
internal data class PhoneSending(
    val op: PhoneReducerOperation,
    val stage: PhoneSendStage,
    val handoffId: String? = null,
    val profileRef: ProfileBindingRef? = null,
    val launchDeadlineMs: Long? = null,
) : PhonePhase
internal data class PhoneConnecting(
    val op: PhoneReducerOperation, val connectDeadlineMs: Long,
) : PhonePhase
internal data class PhonePlaying(val op: PhoneReducerOperation) : PhonePhase
internal data class PhoneCantPlay(
    val op: PhoneReducerOperation,
    val failure: HandoffFailure,
    val detail: String? = null,
    val canPlayHere: Boolean = false,
    val heldRequest: SendToTvRequest? = null,
) : PhonePhase
internal data class PhoneCancelled(val op: PhoneReducerOperation) : PhonePhase

internal data class PhoneActorState(
    val ctx: PhoneReducerContext? = null,
    val phase: PhonePhase = PhoneIdle,
    val status: TvHandoffStatus = TvHandoffStatus.Idle,
    val inFlight: Map<String, PendingEffect<PhoneInFlight>> = emptyMap(),
    val effectSeq: Long = 0L,
    val nextOperationId: Long = 0L,
)

internal sealed interface PhoneEffect {
    val effectId: String
    val origin: ActorOrigin
    val actorOpId: Long
    val at: Long
    val boundUntil: Long
}
internal data class PhoneSafeLog(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val opLabel: String, val errorClass: String, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneNotice(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val text: String, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneLookupBinding(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val peerId: String, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneNewId(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val purpose: IdPurpose, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneSendOffer(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val offer: ProfileBindingOffer, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneSendDecision(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val decision: ProfileBindingDecision, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhonePersistBinding(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val requestId: String, val bindingId: String,
    val phoneProfile: ProfileSnapshot, val tvProfile: ProfileSnapshot,
    val phoneDecision: ProfileBindingDecision, val tvDecision: ProfileBindingDecision,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneSendHandoff(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val request: SendToTvRequest, val handoffId: String, val profileRef: ProfileBindingRef,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhonePlayLocal(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val request: SendToTvRequest, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneRevokeBinding(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val peerId: String, override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneConnectAttempt(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val operationId: String, val peerId: String, val tvName: String, val deadlineMs: Long,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect

internal sealed interface PhoneDone {
    data class Lookup(val binding: ProfileBinding?) : PhoneDone
    data class Id(val purpose: IdPurpose, val id: String) : PhoneDone
    data class OfferSent(val sentAt: Long) : PhoneDone
    data object DecisionSent : PhoneDone
    data class PersistDone(val ok: Boolean) : PhoneDone
    data class HandoffSent(val handoffId: String, val sentAt: Long) : PhoneDone
    data object LocalPlayDone : PhoneDone
}

internal sealed interface PhoneEvent {
    val origin: ActorOrigin
    val actorOpId: Long
    val at: Long
}
internal data class PhoneSend(
    val request: SendToTvRequest, val tvName: String, val peerId: String,
    val drops: List<DroppedSource> = emptyList(),
    val targetReady: Boolean = true,
    val targetPaired: Boolean = true,
    override val origin: ActorOrigin, override val actorOpId: Long = 0L, override val at: Long,
) : PhoneEvent
internal data class PhoneAllow(val handle: PhoneHandle, override val at: Long) : PhoneEvent {
    override val origin: ActorOrigin get() = handle.origin
    override val actorOpId: Long get() = handle.actorOpId
}
internal data class PhoneCancel(val handle: PhoneHandle, override val at: Long) : PhoneEvent {
    override val origin: ActorOrigin get() = handle.origin
    override val actorOpId: Long get() = handle.actorOpId
}
internal data class PhonePlayHere(val handle: PhoneHandle, override val at: Long) : PhoneEvent {
    override val origin: ActorOrigin get() = handle.origin
    override val actorOpId: Long get() = handle.actorOpId
}
internal data class PhoneDismiss(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : PhoneEvent
internal data class PhoneWireQuote(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val quote: ProfileBindingQuote, override val at: Long,
) : PhoneEvent
internal data class PhoneWireDecision(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val decision: ProfileBindingDecision, override val at: Long,
) : PhoneEvent
internal data class PhoneWireStatus(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val status: HandoffStatus, override val at: Long,
) : PhoneEvent
internal data class PhoneEffectDone(
    val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val done: PhoneDone, override val at: Long,
) : PhoneEvent
internal data class PhoneEffectFailed(
    val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val errorClass: String, override val at: Long,
) : PhoneEvent
internal data class PhoneConsentDeadline(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : PhoneEvent
internal data class PhoneConnectDeadline(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : PhoneEvent
internal data class PhoneLaunchDeadline(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : PhoneEvent
internal data class PhoneEffectDeadline(
    val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    override val at: Long,
) : PhoneEvent
internal data class PhoneContextChanged(
    val ctx: PhoneReducerContext?, val oldOrigin: ActorOrigin, override val at: Long,
    override val actorOpId: Long = 0L,
) : PhoneEvent {
    override val origin: ActorOrigin get() = oldOrigin
}
internal data class PhoneSessionClosed(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : PhoneEvent
internal data class PhoneForget(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val peerId: String, override val at: Long,
) : PhoneEvent

internal data class PhoneReduction(val state: PhoneActorState, val effects: List<PhoneEffect>)

internal object PhoneHandoffReducer {
    fun reduce(state: PhoneActorState, event: PhoneEvent): PhoneReduction =
        PhoneRun(state).apply(event).finish()
}

private class PhoneRun(initial: PhoneActorState) {
    private var st = initial
    private var seq = initial.effectSeq
    private val effects = ArrayList<PhoneEffect>()
    private fun id(): String { seq++; return "phone-$seq" }
    private fun nextOp(): Long { val n = st.nextOperationId + 1; st = st.copy(nextOperationId = n); return n }
    private fun add(e: PhoneEffect, pending: PendingEffect<PhoneInFlight>? = null) {
        effects += e
        if (pending != null) st = st.copy(inFlight = st.inFlight + (e.effectId to pending))
    }
    private fun clear(effectId: String) { st = st.copy(inFlight = st.inFlight - effectId) }
    private fun drop(label: String, at: Long): PhoneRun {
        val o = st.ctx?.origin() ?: ActorOrigin(0, "")
        val eid = id()
        effects += PhoneSafeLog(eid, o, activeOpId(), "drop", "Dropped", at, at)
        return this
    }
    fun finish() = PhoneReduction(st.copy(effectSeq = seq), effects)

    private fun activeOp(): PhoneReducerOperation? = when (val p = st.phase) {
        is PhoneCheckBinding -> p.op
        is PhoneConsenting -> p.op
        is PhoneSending -> p.op
        is PhoneConnecting -> p.op
        is PhonePlaying -> p.op
        is PhoneCantPlay -> p.op
        is PhoneCancelled -> p.op
        PhoneIdle -> null
    }
    private fun activeOpId(): Long = activeOp()?.actorOpId ?: 0L
    private fun eventOwnsOp(e: PhoneEvent): Boolean {
        val op = activeOp() ?: return false
        return e.origin == op.origin && e.actorOpId == op.actorOpId
    }
    private fun opForPhase(): PhoneReducerOperation? = activeOp()

    private fun revoke(op: PhoneReducerOperation, at: Long, origin: ActorOrigin = op.origin, actorOpId: Long = op.actorOpId) {
        val eid = id()
        effects += PhoneRevokeBinding(eid, origin, actorOpId, op.peerId, at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun revokeForCtx(ctx: PhoneReducerContext?, old: PhoneReducerContext?, at: Long) {
        if (ctx == null || old == null || ctx.session.localProfile == old.session.localProfile) return
        val eid = id()
        val origin = ctx.origin()
        effects += PhoneRevokeBinding(eid, origin, activeOpId(), old.session.authenticatedPeerId, at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun decline(reqId: String?, origin: ActorOrigin, actorOpId: Long, at: Long) {
        if (reqId == null) return
        val eid = id()
        effects += PhoneSendDecision(eid, origin, actorOpId, ProfileBindingDecision(reqId, approved = false), at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun finishFailure(op: PhoneReducerOperation, failure: HandoffFailure, detail: String? = null, hold: Boolean = false, at: Long) {
        val phase = st.phase
        val reqId = (phase as? PhoneConsenting)?.requestId
        val held = if (hold && failure == HandoffFailure.DISCONNECTED) op.request else null
        val can = failure == HandoffFailure.DISCONNECTED
        val status = TvHandoffStatus.CantPlay(op.tvName, failure, detail, can)
        val inFlightPrev = st.inFlight
        st = st.copy(phase = PhoneCantPlay(op, failure, detail, can, held), status = status, inFlight = emptyMap())
        if (failure == HandoffFailure.DISCONNECTED || failure == HandoffFailure.PHONE_PROFILE_LOCKED || failure == HandoffFailure.PROFILE_MISMATCH) {
            decline(reqId, op.origin, op.actorOpId, at)
        }
        if (failure == HandoffFailure.PHONE_PROFILE_LOCKED || failure == HandoffFailure.PROFILE_MISMATCH) revoke(op, at)
        if (inFlightPrev.isNotEmpty()) Unit
    }
    private fun conflict(op: PhoneReducerOperation, at: Long): PhoneRun {
        val eid = id()
        effects += PhoneNotice(eid, op.origin, op.actorOpId, HandoffText.ALREADY_SENDING, at, at)
        return this
    }
    private fun gateFailure(op: PhoneReducerOperation, requireHost: Boolean = true): HandoffFailure? {
        val ctx = st.ctx ?: return HandoffFailure.DISCONNECTED
        if (ctx.origin() != op.origin) return HandoffFailure.DISCONNECTED
        val s = ctx.session
        if (!s.pinned || !s.authenticated) return HandoffFailure.DISCONNECTED
        val p = s.localProfile ?: return HandoffFailure.PHONE_PROFILE_LOCKED
        if (p.locked) return HandoffFailure.PHONE_PROFILE_LOCKED
        if (p != op.phoneProfile) return HandoffFailure.PROFILE_MISMATCH
        val allowed = if (requireHost) s.isConsentEligible() else s.canSendWithBinding()
        if (!allowed) return HandoffFailure.NOT_READY
        return null
    }
    private fun checkGate(op: PhoneReducerOperation, at: Long): Boolean {
        val f = gateFailure(op)
        if (f != null) { finishFailure(op, f, null, hold = f == HandoffFailure.DISCONNECTED, at = at); return false }
        return true
    }
    private fun startSend(op: PhoneReducerOperation, ref: ProfileBindingRef, at: Long) {
        st = st.copy(inFlight = emptyMap())
        val eid = id()
        add(
            PhoneNewId(eid, op.origin, op.actorOpId, IdPurpose.HANDOFF_ID, at, at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<PhoneInFlight>(PhoneInFlight.NewId(IdPurpose.HANDOFF_ID), at + ACTOR_EFFECT_BOUND_MS),
        )
        st = st.copy(phase = PhoneSending(op, PhoneSendStage.NEW_HANDOFF_ID, profileRef = ref), status = TvHandoffStatus.Sending(op.tvName, op.drops))
    }
    private fun startPersist(c: PhoneConsenting, at: Long) {
        val q = c.quote ?: return
        val pd = c.phoneDecision ?: return
        val td = c.tvDecision ?: return
        if (!pd.approved || !td.approved || pd.bindingId != q.bindingId || td.bindingId != q.bindingId) return
        val eid = id()
        val tvProfile = ProfileSnapshot(q.tvAccountKeyIndex, q.tvProfileName)
        add(
            PhonePersistBinding(eid, c.op.origin, c.op.actorOpId, q.requestId, q.bindingId,
                c.op.phoneProfile, tvProfile, pd, td, at, at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<PhoneInFlight>(PhoneInFlight.Persist, at + ACTOR_EFFECT_BOUND_MS),
        )
        st = st.copy(phase = c.copy(subphase = PhoneConsentSubphase.PERSISTING))
    }
    private fun acceptNewSend(event: PhoneSend) {
        val req = event.request
        val ctx = st.ctx
        val profile = ctx?.session?.localProfile
        fun reject(f: HandoffFailure, detail: String? = null, can: Boolean = false) {
            val id = nextOp()
            val op = PhoneReducerOperation(id, req.operationId, event.peerId, event.tvName, req,
                ctx?.origin() ?: event.origin, profile ?: ProfileSnapshot(0, "Phone", locked = true), event.drops)
            val stt = TvHandoffStatus.CantPlay(event.tvName, f, detail, can && f == HandoffFailure.DISCONNECTED)
            st = st.copy(phase = PhoneCantPlay(op, f, detail, can && f == HandoffFailure.DISCONNECTED,
                if (can && f == HandoffFailure.DISCONNECTED) req else null), status = stt, inFlight = emptyMap())
        }
        if (req.links.isEmpty()) {
            reject(if (event.drops.isNotEmpty()) HandoffFailure.UNSUPPORTED else HandoffFailure.NO_LINKS); return
        }
        if (!event.targetReady) {
            if (!event.targetPaired) { reject(HandoffFailure.DISCONNECTED, can = true); return }
            val id = nextOp()
            val profile = ctx?.session?.localProfile?.takeIf { !it.locked } ?: ProfileSnapshot(0, "Phone")
            val op = PhoneReducerOperation(id, req.operationId, event.peerId, event.tvName, req,
                ActorOrigin(0L, event.peerId), profile, event.drops)
            val deadline = event.at + PROFILE_PLAY_START_TIMEOUT_MS
            val eid = id()
            effects += PhoneConnectAttempt(eid, op.origin, op.actorOpId, op.uiOperationId, op.peerId, op.tvName,
                deadline, event.at, deadline)
            st = st.copy(
                phase = PhoneConnecting(op, deadline),
                status = TvHandoffStatus.Sending(event.tvName, event.drops),
                inFlight = emptyMap(),
            )
            return
        }
        if (ctx == null || !ctx.session.pinned || !ctx.session.authenticated) { reject(HandoffFailure.DISCONNECTED, can = true); return }
        if (profile?.locked == true) { reject(HandoffFailure.PHONE_PROFILE_LOCKED); return }
        if (profile == null || !ProfileBindingBounds.isValidProfile(profile)) { reject(HandoffFailure.PROFILE_MISMATCH); return }
        if (ctx.session.authenticatedPeerId != event.peerId) { reject(HandoffFailure.NOT_READY); return }
        if (!ctx.session.canSendWithBinding()) { reject(HandoffFailure.NOT_READY); return }
        if (ctx.origin() != event.origin) { reject(HandoffFailure.NOT_READY); return }
        val opId = nextOp()
        val op = PhoneReducerOperation(opId, req.operationId, event.peerId, event.tvName, req, ctx.origin(), profile, event.drops)
        val eid = id()
        add(
            PhoneLookupBinding(eid, op.origin, op.actorOpId, op.peerId, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<PhoneInFlight>(PhoneInFlight.Lookup, event.at + ACTOR_EFFECT_BOUND_MS),
        )
        st = st.copy(
            phase = PhoneCheckBinding(op, eid),
            status = TvHandoffStatus.Sending(event.tvName, event.drops),
            inFlight = st.inFlight + (eid to PendingEffect<PhoneInFlight>(PhoneInFlight.Lookup, event.at + ACTOR_EFFECT_BOUND_MS)),
        )
    }

    private fun contextChanged(event: PhoneContextChanged) {
        val old = st.ctx
        val new = event.ctx
        st = st.copy(ctx = new)
        val op = activeOp()
        val profileChanged = old != null && new != null && old.session.localProfile != new.session.localProfile
        if (op != null) {
            val phase = st.phase
            if (phase is PhoneConnecting) {
                if (new == null) return
                val s = new.session
                if (!s.pinned || !s.authenticated) return
                if (s.authenticatedPeerId != op.peerId) return
                val p = s.localProfile
                if (p == null || p.locked) {
                    finishFailure(op, HandoffFailure.PHONE_PROFILE_LOCKED, null, hold = false, at = event.at)
                    return
                }
                if (!s.canSendWithBinding()) {
                    finishFailure(op, HandoffFailure.NOT_READY, null, hold = false, at = event.at)
                    return
                }
                val np = ProfileSnapshot(p.accountKeyIndex, p.profileName, locked = false)
                val op2 = op.copy(origin = new.origin(), phoneProfile = np)
                val eid = id()
                add(
                    PhoneLookupBinding(eid, op2.origin, op2.actorOpId, op2.peerId, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
                    PendingEffect<PhoneInFlight>(PhoneInFlight.Lookup, event.at + ACTOR_EFFECT_BOUND_MS),
                )
                st = st.copy(
                    phase = PhoneCheckBinding(op2, eid),
                    status = TvHandoffStatus.Sending(op2.tvName, op2.drops),
                    inFlight = mapOf(eid to PendingEffect(PhoneInFlight.Lookup, event.at + ACTOR_EFFECT_BOUND_MS)),
                )
                return
            }
            if (phase is PhonePlaying) {
                if (profileChanged && new != null) revokeForCtx(new, old, event.at)
                if (profileChanged || new == null || new.origin() != op.origin || !new.session.canSendWithBinding() || new.session.localProfile != op.phoneProfile) {
                    st = st.copy(phase = PhoneIdle, status = TvHandoffStatus.Idle, inFlight = emptyMap())
                }
                return
            }
            if (phase is PhoneCancelled) {
                if (profileChanged && new != null) revokeForCtx(new, old, event.at)
                if (profileChanged || new == null || new.origin() != op.origin || !new.session.canSendWithBinding() || new.session.localProfile != op.phoneProfile) {
                    st = st.copy(phase = PhoneIdle, status = TvHandoffStatus.Idle, inFlight = emptyMap())
                }
                return
            }
            if (phase is PhoneCantPlay) {
                if (profileChanged && new != null) revokeForCtx(new, old, event.at)
                return
            }
            val f = if (new == null || new.origin() != op.origin) HandoffFailure.DISCONNECTED
            else {
                val s = new!!.session
                val allowed = if (phase is PhoneConsenting) s.isConsentEligible() else s.canSendWithBinding()
                when {
                    !s.pinned || !s.authenticated -> HandoffFailure.DISCONNECTED
                    s.localProfile?.locked == true -> HandoffFailure.PHONE_PROFILE_LOCKED
                    s.localProfile != op.phoneProfile -> HandoffFailure.PROFILE_MISMATCH
                    !allowed -> HandoffFailure.NOT_READY
                    else -> null
                }
            }
            if (f != null) {
                val willRevoke = f == HandoffFailure.PHONE_PROFILE_LOCKED || f == HandoffFailure.PROFILE_MISMATCH
                finishFailure(op, f, null, hold = f == HandoffFailure.DISCONNECTED, at = event.at)
                if (profileChanged && !willRevoke && new != null) revokeForCtx(new, old, event.at)
            } else if (profileChanged && new != null) {
                revokeForCtx(new, old, event.at)
            }
            return
        } else if (profileChanged && new != null) {
            revokeForCtx(new, old, event.at)
        }
    }

    private fun handleDone(event: PhoneEffectDone): PhoneRun {
        val pending = st.inFlight[event.effectId] ?: return drop("phone-stale-done", event.at)
        val op = opForPhase() ?: return drop("phone-stale-done", event.at)
        if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-done", event.at)
        val kind = pending.kind
        when (kind) {
            PhoneInFlight.Lookup -> {
                val done = event.done as? PhoneDone.Lookup ?: return drop("phone-kind-done", event.at)
                clear(event.effectId)
                val ctx = st.ctx ?: return drop("phone-no-ctx", event.at)
                val profile = ctx.session.localProfile
                val b = done.binding
                val valid = b != null && profile != null && b.peerId == ctx.session.authenticatedPeerId &&
                    b.phoneAccountKeyIndex == profile.accountKeyIndex && b.phoneProfileName == profile.profileName &&
                    b.tvAccountKeyIndex >= 0
                if (valid) {
                    val bv = b!!
                    val ref = ProfileBindingRef(bv.phoneAccountKeyIndex, bv.tvAccountKeyIndex, bv.bindingId)
                    startSend(op, ref, event.at)
                } else {
                    val p = ctx.session.localProfile
                    if (p?.locked == true) {
                        finishFailure(op, HandoffFailure.PHONE_PROFILE_LOCKED, null, at = event.at)
                        return this
                    }
                    if (!ctx.session.isConsentEligible()) {
                        finishFailure(op, HandoffFailure.NOT_READY, null, at = event.at)
                        return this
                    }
                    val eid = id()
                    add(PhoneNewId(eid, op.origin, op.actorOpId, IdPurpose.CONSENT_REQUEST_ID, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
                        PendingEffect<PhoneInFlight>(PhoneInFlight.NewId(IdPurpose.CONSENT_REQUEST_ID), event.at + ACTOR_EFFECT_BOUND_MS))
                    st = st.copy(phase = PhoneConsenting(op, PhoneConsentSubphase.NEW_REQUEST_ID))
                }
            }
            is PhoneInFlight.NewId -> {
                val done = event.done as? PhoneDone.Id ?: return drop("phone-kind-done", event.at)
                if (done.purpose != kind.purpose) return drop("phone-purpose-done", event.at)
                clear(event.effectId)
                when (kind.purpose) {
                    IdPurpose.CONSENT_REQUEST_ID -> {
                        val phase = st.phase as? PhoneConsenting ?: return drop("phone-state-done", event.at)
                        val ctx = st.ctx ?: return drop("phone-no-ctx", event.at)
                        val p = ctx.session.localProfile ?: return drop("phone-no-profile", event.at)
                        val offer = ProfileBindingOffer(done.id, p.accountKeyIndex, p.profileName, ctx.session.localDeviceName)
                        val eid = id()
                        add(PhoneSendOffer(eid, op.origin, op.actorOpId, offer, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
                            PendingEffect<PhoneInFlight>(PhoneInFlight.SendOffer, event.at + ACTOR_EFFECT_BOUND_MS))
                        st = st.copy(phase = phase.copy(
                            subphase = PhoneConsentSubphase.SENDING_OFFER,
                            requestId = done.id,
                            offerIssuedAtMs = event.at,
                            consentDeadlineMs = phase.consentDeadlineMs ?: (event.at + PROFILE_CONSENT_TIMEOUT_MS),
                        ))
                    }
                    IdPurpose.HANDOFF_ID -> {
                        val phase = st.phase as? PhoneSending ?: return drop("phone-state-done", event.at)
                        val ref = phase.profileRef ?: return drop("phone-no-ref", event.at)
                        val eid = id()
                        add(PhoneSendHandoff(eid, op.origin, op.actorOpId, op.request, done.id, ref, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
                            PendingEffect<PhoneInFlight>(PhoneInFlight.SendHandoff(done.id), event.at + ACTOR_EFFECT_BOUND_MS))
                        st = st.copy(phase = phase.copy(stage = PhoneSendStage.SENDING_HANDOFF, handoffId = done.id))
                    }
                    IdPurpose.BINDING_ID -> return drop("phone-bad-purpose", event.at)
                }
            }
            PhoneInFlight.SendOffer -> {
                val done = event.done as? PhoneDone.OfferSent ?: return drop("phone-kind-done", event.at)
                val phase = st.phase as? PhoneConsenting ?: return drop("phone-state-done", event.at)
                clear(event.effectId)
                st = st.copy(phase = phase.copy(
                    subphase = PhoneConsentSubphase.WAIT_QUOTE,
                    consentDeadlineMs = minOf(
                        phase.consentDeadlineMs ?: Long.MAX_VALUE,
                        done.sentAt + PROFILE_CONSENT_TIMEOUT_MS,
                    ),
                    offerSentAtMs = done.sentAt,
                ))
            }
            PhoneInFlight.SendDecision -> {
                if (event.done !is PhoneDone.DecisionSent) return drop("phone-kind-done", event.at)
                clear(event.effectId)
            }
            PhoneInFlight.Persist -> {
                val done = event.done as? PhoneDone.PersistDone ?: return drop("phone-kind-done", event.at)
                val phase = st.phase as? PhoneConsenting ?: return drop("phone-state-done", event.at)
                clear(event.effectId)
                if (done.ok) {
                    val q = phase.quote ?: return drop("phone-no-quote", event.at)
                    val ctx = st.ctx ?: return drop("phone-no-ctx", event.at)
                    val p = ctx.session.localProfile ?: return drop("phone-no-profile", event.at)
                    if (!isLiveEligible(ctx.session) || p != op.phoneProfile) {
                        finishFailure(op, HandoffFailure.PROFILE_MISMATCH, null, at = event.at); return this
                    }
                    val ref = ProfileBindingRef(p.accountKeyIndex, q.tvAccountKeyIndex, q.bindingId)
                    startSend(op, ref, event.at)
                } else {
                    decline(phase.requestId, op.origin, op.actorOpId, event.at)
                    st = st.copy(phase = PhoneCantPlay(op, HandoffFailure.NOT_READY), status = TvHandoffStatus.CantPlay(op.tvName, HandoffFailure.NOT_READY), inFlight = emptyMap())
                }
            }
            is PhoneInFlight.SendHandoff -> {
                val done = event.done as? PhoneDone.HandoffSent ?: return drop("phone-kind-done", event.at)
                if (done.handoffId != kind.handoffId) return drop("phone-handoff-id", event.at)
                val phase = st.phase as? PhoneSending ?: return drop("phone-state-done", event.at)
                clear(event.effectId)
                if (phase.handoffId != done.handoffId) return drop("phone-handoff-id", event.at)
                st = st.copy(phase = phase.copy(stage = PhoneSendStage.WAITING_STATUS,
                    launchDeadlineMs = phase.launchDeadlineMs ?: (done.sentAt + PROFILE_PLAY_START_TIMEOUT_MS)))
            }
        }
        return this
    }

    private fun handleFailed(event: PhoneEffectFailed): PhoneRun {
        val pending = st.inFlight[event.effectId] ?: return drop("phone-stale-fail", event.at)
        val op = opForPhase() ?: return drop("phone-stale-fail", event.at)
        if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-fail", event.at)
        if (st.phase !is PhoneCheckBinding && st.phase !is PhoneConsenting && st.phase !is PhoneSending)
            return drop("phone-state-fail", event.at)
        clear(event.effectId)
        val fail = if (pending.kind is PhoneInFlight.SendHandoff) HandoffFailure.DISCONNECTED else HandoffFailure.NOT_READY
        finishFailure(op, fail, null, hold = fail == HandoffFailure.DISCONNECTED, at = event.at)
        return this
    }

    private fun handleDeadline(event: PhoneEvent): PhoneRun {
        val op = opForPhase() ?: return drop("phone-stale-timer", event.at)
        when (event) {
            is PhoneConnectDeadline -> {
                val p = st.phase as? PhoneConnecting ?: return drop("phone-stale-timer", event.at)
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-timer", event.at)
                if (event.at < p.connectDeadlineMs) return drop("phone-early-timer", event.at)
                st = st.copy(
                    phase = PhoneCantPlay(op, HandoffFailure.CONNECT_FAILED, op.tvName, true, op.request),
                    status = TvHandoffStatus.CantPlay(op.tvName, HandoffFailure.CONNECT_FAILED, op.tvName, true),
                    inFlight = emptyMap(),
                )
            }
            is PhoneConsentDeadline -> {
                val p = st.phase as? PhoneConsenting ?: return drop("phone-stale-timer", event.at)
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-timer", event.at)
                val d = p.consentDeadlineMs ?: return drop("phone-unarmed-timer", event.at)
                if (event.at < d) return drop("phone-early-timer", event.at)
                decline(p.requestId, op.origin, op.actorOpId, event.at)
                st = st.copy(phase = PhoneCantPlay(op, HandoffFailure.CONSENT_TIMEOUT),
                    status = TvHandoffStatus.CantPlay(op.tvName, HandoffFailure.CONSENT_TIMEOUT), inFlight = emptyMap())
            }
            is PhoneLaunchDeadline -> {
                val p = st.phase as? PhoneSending ?: return drop("phone-stale-timer", event.at)
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-timer", event.at)
                val d = p.launchDeadlineMs ?: return drop("phone-unarmed-timer", event.at)
                if (event.at < d) return drop("phone-early-timer", event.at)
                st = st.copy(phase = PhoneCantPlay(op, HandoffFailure.TIMEOUT),
                    status = TvHandoffStatus.CantPlay(op.tvName, HandoffFailure.TIMEOUT), inFlight = emptyMap())
            }
            is PhoneEffectDeadline -> {
                val pending = st.inFlight[event.effectId] ?: return drop("phone-stale-timer", event.at)
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-timer", event.at)
                if (event.at < pending.boundUntil) return drop("phone-early-timer", event.at)
                clear(event.effectId)
                val fail = if (pending.kind is PhoneInFlight.SendHandoff) HandoffFailure.DISCONNECTED else HandoffFailure.NOT_READY
                finishFailure(op, fail, null, hold = fail == HandoffFailure.DISCONNECTED, at = event.at)
            }
            else -> return drop("phone-stale-timer", event.at)
        }
        return this
    }

    fun apply(event: PhoneEvent): PhoneRun {
        when (event) {
            is PhoneContextChanged -> { contextChanged(event); return this }
            is PhoneForget -> {
                val eid = id()
                effects += PhoneRevokeBinding(eid, event.origin, event.actorOpId, event.peerId, event.at, event.at + ACTOR_EFFECT_BOUND_MS)
                val op = activeOp()
                if (op != null && op.peerId == event.peerId) {
                    st = st.copy(phase = PhoneCancelled(op), status = TvHandoffStatus.Declined, inFlight = emptyMap())
                }
                if (st.ctx?.origin()?.peerId == event.peerId) st = st.copy(ctx = null)
                return this
            }
            is PhoneSessionClosed -> {
                val connecting = st.phase as? PhoneConnecting
                if (connecting != null && event.origin != connecting.op.origin) {
                    // Connecting owns no old live session. Keep its operation and absolute deadline.
                    return drop("phone-connecting-old-close", event.at)
                }
                val ctx = st.ctx
                if (ctx == null || event.origin != ctx.origin()) return drop("phone-foreign-close", event.at)
                val opForClose = activeOp()
                if (opForClose != null && event.actorOpId != opForClose.actorOpId) return drop("phone-foreign-close", event.at)
                if (opForClose == null && event.actorOpId != 0L) return drop("phone-foreign-close", event.at)
                val old = ctx
                st = st.copy(ctx = old.copy(session = disconnectedCtx(old.session)))
                val op = activeOp()
                if (op != null) {
                    val phase = st.phase
                    when (phase) {
                        is PhonePlaying, is PhoneCancelled -> st = st.copy(phase = PhoneIdle, status = TvHandoffStatus.Idle, inFlight = emptyMap())
                        is PhoneCantPlay -> Unit
                        else -> finishFailure(op, HandoffFailure.DISCONNECTED, null, hold = true, at = event.at)
                    }
                }
                return this
            }
            is PhoneSend -> {
                if (event.actorOpId != 0L) return drop("phone-foreign-send", event.at)
                when (st.phase) {
                    PhoneIdle, is PhonePlaying, is PhoneCantPlay, is PhoneCancelled -> {
                        acceptNewSend(event); return this
                    }
                    is PhoneCheckBinding, is PhoneConsenting, is PhoneSending, is PhoneConnecting -> {
                        val op = activeOp()!!
                        if (event.origin != op.origin) return drop("phone-foreign-send", event.at)
                        return conflict(op, event.at)
                    }
                }
            }
            is PhoneWireQuote -> {
                val p = st.phase as? PhoneConsenting ?: return drop("phone-stale-quote", event.at)
                val op = p.op
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-quote", event.at)
                if (event.quote.requestId != p.requestId) return drop("phone-quote-req", event.at)
                val ctx = st.ctx
                if (ctx == null || !isLiveEligible(ctx.session) || ctx.session.localProfile != op.phoneProfile)
                    return drop("phone-quote-gate", event.at)
                if (p.subphase == PhoneConsentSubphase.SENDING_OFFER) {
                    val sendPending = st.inFlight.entries.firstOrNull { it.value.kind == PhoneInFlight.SendOffer }
                        ?: return drop("phone-quote-nopending", event.at)
                    val quote = event.quote
                    val qOk = quote.bindingId.isNotBlank() && quote.tvAccountKeyIndex >= 0 && quote.tvProfileName.isNotBlank()
                    if (!qOk) return drop("phone-quote-invalid", event.at)
                    clear(sendPending.key)
                    st = st.copy(phase = p.copy(subphase = PhoneConsentSubphase.PROMPT, quote = quote))
                } else if (p.subphase == PhoneConsentSubphase.WAIT_QUOTE) {
                    st = st.copy(phase = p.copy(subphase = PhoneConsentSubphase.PROMPT, quote = event.quote))
                } else return drop("phone-quote-late", event.at)
                return this
            }
            is PhoneWireDecision -> {
                val p = st.phase as? PhoneConsenting ?: return drop("phone-stale-dec", event.at)
                val op = p.op
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-dec", event.at)
                if (event.decision.requestId != p.requestId || p.quote == null) return drop("phone-dec-req", event.at)
                if (p.subphase != PhoneConsentSubphase.PROMPT)
                    return drop("phone-dec-state", event.at)
                val ctx = st.ctx
                if (ctx == null || !isLiveEligible(ctx.session) || ctx.session.localProfile != op.phoneProfile)
                    return drop("phone-dec-gate", event.at)
                if (!event.decision.approved) {
                    decline(p.requestId, op.origin, op.actorOpId, event.at)
                    st = st.copy(phase = PhoneCancelled(op), status = TvHandoffStatus.Declined, inFlight = emptyMap())
                    return this
                }
                if (event.decision.bindingId != p.quote.bindingId || p.tvApproved || p.subphase == PhoneConsentSubphase.PERSISTING)
                    return drop("phone-dec-late", event.at)
                val np = p.copy(tvApproved = true, tvDecision = event.decision)
                st = st.copy(phase = np)
                if (np.localApproved && np.phoneDecision != null) startPersist(np, event.at)
                return this
            }
            is PhoneWireStatus -> {
                val p = st.phase as? PhoneSending ?: return drop("phone-stale-status", event.at)
                val op = p.op
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("phone-foreign-status", event.at)
                if (p.handoffId == null || event.status.id != p.handoffId) return drop("phone-status-id", event.at)
                val f = gateFailure(op, requireHost = false)
                if (f != null) { finishFailure(op, f, null, hold = f == HandoffFailure.DISCONNECTED, at = event.at); return this }
                when (event.status.state) {
                    HandoffState.RECEIVED -> return this
                    HandoffState.STARTED -> {
                        st = st.copy(phase = PhonePlaying(op), status = TvHandoffStatus.Playing(op.tvName, op.drops), inFlight = emptyMap())
                    }
                    HandoffState.REJECTED -> {
                        val fail = when (event.status.reason) {
                            HandoffReason.not_ready -> HandoffFailure.NOT_READY
                            HandoffReason.profile_locked -> HandoffFailure.PROFILE_LOCKED
                            HandoffReason.profile_mismatch -> HandoffFailure.PROFILE_MISMATCH
                            HandoffReason.unsupported -> HandoffFailure.UNSUPPORTED
                            HandoffReason.busy -> HandoffFailure.BUSY
                            null -> HandoffFailure.NOT_READY
                        }
                        val detail = if (fail == HandoffFailure.PROFILE_MISMATCH) event.status.reasonDetail else null
                        st = st.copy(phase = PhoneCantPlay(op, fail, detail), status = TvHandoffStatus.CantPlay(op.tvName, fail, detail), inFlight = emptyMap())
                    }
                }
                return this
            }
            is PhoneEffectDone -> return handleDone(event)
            is PhoneEffectFailed -> return handleFailed(event)
            is PhoneConsentDeadline, is PhoneLaunchDeadline, is PhoneEffectDeadline, is PhoneConnectDeadline -> return handleDeadline(event)
            is PhoneAllow -> {
                val p = st.phase as? PhoneConsenting ?: return drop("phone-allow-state", event.at)
                val op = p.op
                if (!eventOwnsOp(event)) return drop("phone-foreign-allow", event.at)
                if (p.subphase != PhoneConsentSubphase.PROMPT || p.localApproved || p.quote == null)
                    return drop("phone-allow-state", event.at)
                if (!checkGate(op, event.at)) return this
                val q = p.quote
                val d = ProfileBindingDecision(p.requestId ?: "", approved = true, bindingId = q.bindingId)
                val eid = id()
                add(PhoneSendDecision(eid, op.origin, op.actorOpId, d, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
                    PendingEffect<PhoneInFlight>(PhoneInFlight.SendDecision, event.at + ACTOR_EFFECT_BOUND_MS))
                val np = p.copy(localApproved = true, phoneDecision = d)
                st = st.copy(phase = np, status = TvHandoffStatus.Sending(op.tvName, op.drops))
                if (np.tvApproved && np.tvDecision != null) startPersist(np, event.at)
                return this
            }
            is PhoneCancel -> {
                val phase = st.phase
                if (phase !is PhoneConsenting && phase !is PhoneConnecting && phase !is PhoneCheckBinding && phase !is PhoneSending)
                    return drop("phone-cancel-state", event.at)
                val op = activeOp() ?: return drop("phone-cancel-state", event.at)
                if (!eventOwnsOp(event)) return drop("phone-foreign-cancel", event.at)
                decline((phase as? PhoneConsenting)?.requestId, op.origin, op.actorOpId, event.at)
                st = st.copy(phase = PhoneCancelled(op), status = TvHandoffStatus.Declined, inFlight = emptyMap())
                return this
            }
            is PhonePlayHere -> {
                val p = st.phase as? PhoneCantPlay ?: return drop("phone-play-state", event.at)
                if (!eventOwnsOp(event)) return drop("phone-foreign-play", event.at)
                val held = p.heldRequest ?: return drop("phone-no-hold", event.at)
                val ctx = st.ctx
                val lp = ctx?.session?.localProfile
                val localOk = ctx == null || (lp != null && !lp.locked && ctx.session.localAuthorized)
                if (localOk) {
                    val eid = id()
                    effects += PhonePlayLocal(eid, p.op.origin, p.op.actorOpId, held, event.at, event.at + ACTOR_EFFECT_BOUND_MS)
                    st = st.copy(phase = PhoneIdle, status = TvHandoffStatus.Idle, inFlight = emptyMap())
                } else {
                    st = st.copy(phase = p.copy(failure = HandoffFailure.PHONE_PROFILE_LOCKED, canPlayHere = false, heldRequest = null),
                        status = TvHandoffStatus.CantPlay(p.op.tvName, HandoffFailure.PHONE_PROFILE_LOCKED), inFlight = emptyMap())
                }
                return this
            }
            is PhoneDismiss -> {
                when (st.phase) {
                    is PhonePlaying, is PhoneCantPlay, is PhoneCancelled -> {
                        if (!eventOwnsOp(event)) return drop("phone-foreign-dismiss", event.at)
                        st = st.copy(phase = PhoneIdle, status = TvHandoffStatus.Idle, inFlight = emptyMap())
                    }
                    else -> return drop("phone-dismiss-state", event.at)
                }
                return this
            }
        }
    }
}

internal enum class TvHostKind { MAIN, SETTINGS }
internal data class TvHostContext(
    val session: ProfileBindingSessionContext,
    val hostKind: TvHostKind = TvHostKind.MAIN,
    val sessionInstanceId: Long,
) {
    fun origin(): ActorOrigin = ActorOrigin(sessionInstanceId, session.authenticatedPeerId)
}

internal sealed interface TvInFlight : ActorInFlight {
    data object Lookup : TvInFlight
    data class NewId(val purpose: IdPurpose) : TvInFlight
    data object SendQuote : TvInFlight
    data object Persist : TvInFlight
    data object CacheWrite : TvInFlight
    data object TransitionSettings : TvInFlight
    data class Navigate(val navRef: String) : TvInFlight
    data class InvalidateToken(val navRef: String) : TvInFlight
}
internal data class TvPendingEffect(val kind: TvInFlight, val boundUntil: Long)
internal data class TvHandle(val origin: ActorOrigin, val actorOpId: Long)

internal data class TvConsentOperation(
    val actorOpId: Long,
    val requestId: String,
    val offer: ProfileBindingOffer,
    val phoneProfile: ProfileSnapshot,
    val tvProfile: ProfileSnapshot,
    val tvName: String,
    val origin: ActorOrigin,
)
internal data class TvReducerLaunchOperation(
    val actorOpId: Long,
    val handoff: Handoff,
    val origin: ActorOrigin,
)

internal sealed interface TvPhase
internal data object TvIdle : TvPhase
internal data class TvValidating(
    val handoff: Handoff, val actorOpId: Long, val origin: ActorOrigin, val lookupEffectId: String,
) : TvPhase
internal enum class TvConsentSubphase { NEW_BINDING_ID, SENDING_QUOTE, AWAITING_DECISIONS, PERSISTING }
internal data class TvConsenting(
    val op: TvConsentOperation,
    val subphase: TvConsentSubphase,
    val bindingId: String? = null,
    val promptRendered: Boolean = false,
    val promptResumed: Boolean = false,
    val phoneApproved: Boolean = false,
    val tvApproved: Boolean = false,
    val phoneDecision: ProfileBindingDecision? = null,
    val tvDecision: ProfileBindingDecision? = null,
    val consentDeadlineMs: Long,
) : TvPhase
internal data class TvAwaitHandoff(
    val op: TvConsentOperation,
    val binding: ProfileBinding,
    val consentDeadlineMs: Long,
) : TvPhase
internal data class TvLaunching(
    val op: TvReducerLaunchOperation,
    val binding: ProfileBinding,
    val navRef: String,
    val launchDeadlineMs: Long,
    val cacheDone: Boolean = false,
    val mainReady: Boolean = true,
    val navigateEmitted: Boolean = false,
    val ownTransitionPending: Boolean = false,
) : TvPhase
internal enum class TvEndReason { TIMEOUT, DISCONNECTED, PAUSE, PROFILE_LOCKED, PROFILE_MISMATCH, NOT_READY, FAILURE, DECLINED, CONSENT_TIMEOUT }
internal enum class TokenInvalidationOutcome { WON, NAVIGATING }
internal data class TvEnding(
    val op: TvReducerLaunchOperation,
    val binding: ProfileBinding,
    val navRef: String,
    val reason: TvEndReason,
    val outcome: TokenInvalidationOutcome? = null,
    val endingDeadlineMs: Long = Long.MAX_VALUE,
) : TvPhase
internal data class TvUnknown(
    val handoffId: String?, val origin: ActorOrigin?, val actorOpId: Long, val reason: TvEndReason? = null,
) : TvPhase
internal data class TvLaunched(val handoff: Handoff, val origin: ActorOrigin, val actorOpId: Long) : TvPhase
internal data class TvFailed(
    val handoffId: String? = null, val origin: ActorOrigin? = null,
    val actorOpId: Long = 0L, val failure: HandoffFailure? = null, val navRefCleared: Boolean = false,
) : TvPhase
internal data class TvEnded(
    val requestId: String? = null, val origin: ActorOrigin? = null,
    val actorOpId: Long = 0L, val reason: TvEndReason? = null,
) : TvPhase

internal data class TvActorState(
    val ctx: TvHostContext? = null,
    val phase: TvPhase = TvIdle,
    val inFlight: Map<String, TvPendingEffect> = emptyMap(),
    val effectSeq: Long = 0L,
    val nextOperationId: Long = 0L,
)

internal sealed interface TvEffect {
    val effectId: String
    val origin: ActorOrigin
    val actorOpId: Long
    val at: Long
    val boundUntil: Long
}
internal data class TvSafeLog(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val opLabel: String, val errorClass: String, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvLookupBinding(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val peerId: String, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvNewId(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val purpose: IdPurpose, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvSendQuote(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val quote: ProfileBindingQuote, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvSendDecision(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val decision: ProfileBindingDecision, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvPersistBinding(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val requestId: String, val bindingId: String,
    val phoneProfile: ProfileSnapshot, val tvProfile: ProfileSnapshot,
    val phoneDecision: ProfileBindingDecision, val tvDecision: ProfileBindingDecision,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvRevokeBinding(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val peerId: String, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvNewToken(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val navRef: String, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvInvalidateToken(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val navRef: String, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvClearNavToken(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val navRef: String, val discardTemporaryGenerator: Boolean,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvCacheWrite(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val handoff: Handoff, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvTransitionSettingsToMain(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvNavigate(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val navRef: String, val handoff: Handoff, override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvSendStatus(
    override val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val status: HandoffStatus, override val at: Long, override val boundUntil: Long,
) : TvEffect

internal sealed interface TvDone {
    data class Lookup(val binding: ProfileBinding?) : TvDone
    data class Id(val purpose: IdPurpose, val id: String) : TvDone
    data object QuoteSent : TvDone
    data object DecisionSent : TvDone
    data class PersistDone(val ok: Boolean) : TvDone
    data class CacheDone(val ok: Boolean) : TvDone
    data object HostMainReady : TvDone
    data class NavigateAccepted(val navRef: String) : TvDone
    data class NavigateRefused(val navRef: String) : TvDone
    data class TokensInvalidated(val navRef: String, val outcome: TokenInvalidationOutcome) : TvDone
}

internal sealed interface TvEvent {
    val origin: ActorOrigin
    val actorOpId: Long
    val at: Long
}
internal data class TvWireOffer(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val offer: ProfileBindingOffer, override val at: Long,
) : TvEvent
internal data class TvWireDecision(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val decision: ProfileBindingDecision, override val at: Long,
) : TvEvent
internal data class TvWireHandoff(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val handoff: Handoff, override val at: Long,
) : TvEvent
internal data class TvOk(val handle: TvHandle, override val at: Long) : TvEvent {
    override val origin: ActorOrigin get() = handle.origin
    override val actorOpId: Long get() = handle.actorOpId
}
internal data class TvCancel(val handle: TvHandle, override val at: Long) : TvEvent {
    override val origin: ActorOrigin get() = handle.origin
    override val actorOpId: Long get() = handle.actorOpId
}
internal data class TvPromptVisible(
    val handle: TvHandle, val resumed: Boolean, override val at: Long,
) : TvEvent {
    override val origin: ActorOrigin get() = handle.origin
    override val actorOpId: Long get() = handle.actorOpId
}
internal data class TvEffectDone(
    val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val done: TvDone, override val at: Long,
) : TvEvent
internal data class TvEffectFailed(
    val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    val errorClass: String, override val at: Long,
    val dispatchProvenNotRun: Boolean = false,
) : TvEvent
internal data class TvConsentDeadline(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : TvEvent
internal data class TvLaunchDeadline(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val handoffId: String, override val at: Long,
) : TvEvent
internal data class TvEffectDeadline(
    val effectId: String, override val origin: ActorOrigin, override val actorOpId: Long,
    override val at: Long,
) : TvEvent
internal data class TvContextChanged(
    val ctx: TvHostContext?, val oldOrigin: ActorOrigin, override val at: Long,
    override val actorOpId: Long = 0L,
) : TvEvent {
    override val origin: ActorOrigin get() = oldOrigin
}
internal data class TvSessionClosed(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : TvEvent
internal data class TvEndingDeadline(
    override val origin: ActorOrigin, override val actorOpId: Long, override val at: Long,
) : TvEvent
internal data class TvForget(
    override val origin: ActorOrigin, override val actorOpId: Long,
    val peerId: String, override val at: Long,
) : TvEvent

internal data class TvReduction(val state: TvActorState, val effects: List<TvEffect>)
internal object TvHandoffReducer {
    fun reduce(state: TvActorState, event: TvEvent): TvReduction =
        TvRun(state).apply(event).finish()
}

private class TvRun(initial: TvActorState) {
    private var st = initial
    private var seq = initial.effectSeq
    private val effects = ArrayList<TvEffect>()
    private fun id(): String { seq++; return "tv-$seq" }
    private fun nextOp(): Long { val n = st.nextOperationId + 1; st = st.copy(nextOperationId = n); return n }
    private fun add(e: TvEffect, pending: PendingEffect<TvInFlight>? = null) {
        effects += e
        if (pending != null) st = st.copy(inFlight = st.inFlight + (e.effectId to TvPendingEffect(pending.kind, pending.boundUntil)))
    }
    private fun clear(effectId: String) { st = st.copy(inFlight = st.inFlight - effectId) }
    fun finish() = TvReduction(st.copy(effectSeq = seq), effects)

    private data class OpRef(val origin: ActorOrigin, val actorOpId: Long, val phase: TvPhase)
    private fun activeOp(): OpRef? = when (val p = st.phase) {
        is TvValidating -> OpRef(p.origin, p.actorOpId, p)
        is TvConsenting -> OpRef(p.op.origin, p.op.actorOpId, p)
        is TvAwaitHandoff -> OpRef(p.op.origin, p.op.actorOpId, p)
        is TvLaunching -> OpRef(p.op.origin, p.op.actorOpId, p)
        is TvEnding -> OpRef(p.op.origin, p.op.actorOpId, p)
        else -> null
    }
    private fun currentOpId(): Long = activeOp()?.actorOpId
        ?: (st.phase as? TvUnknown)?.actorOpId
        ?: (st.phase as? TvFailed)?.actorOpId
        ?: (st.phase as? TvEnded)?.actorOpId
        ?: 0L
    private fun drop(label: String, at: Long): TvRun {
        val o = st.ctx?.origin() ?: ActorOrigin(0, "")
        val eid = id()
        effects += TvSafeLog(eid, o, currentOpId(), "drop", "Dropped", at, at)
        return this
    }
    private fun declineString(op: TvConsentOperation, at: Long, origin: ActorOrigin = op.origin, actorOpId: Long = op.actorOpId) {
        val eid = id()
        effects += TvSendDecision(eid, origin, actorOpId, ProfileBindingDecision(op.requestId, approved = false), at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun declineDecision(reqId: String, origin: ActorOrigin, actorOpId: Long, at: Long) {
        val eid = id()
        effects += TvSendDecision(eid, origin, actorOpId, ProfileBindingDecision(reqId, approved = false), at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun reject(origin: ActorOrigin, actorOpId: Long, handoffId: String, reason: HandoffReason, detail: String?, at: Long) {
        val eid = id()
        effects += TvSendStatus(eid, origin, actorOpId, HandoffStatus(handoffId, HandoffState.REJECTED, reason, detail), at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun busy(origin: ActorOrigin, actorOpId: Long, handoff: Handoff, at: Long) {
        reject(origin, actorOpId, handoff.id, HandoffReason.busy, null, at)
    }
    private fun sendStatus(origin: ActorOrigin, actorOpId: Long, status: HandoffStatus, at: Long) {
        val eid = id()
        effects += TvSendStatus(eid, origin, actorOpId, status, at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun revoke(origin: ActorOrigin, actorOpId: Long, peerId: String, at: Long) {
        val eid = id()
        effects += TvRevokeBinding(eid, origin, actorOpId, peerId, at, at + ACTOR_EFFECT_BOUND_MS)
    }
    private fun clearNav(origin: ActorOrigin, actorOpId: Long, navRef: String, discardTemp: Boolean, at: Long, keepGenerator: Boolean = false) {
        val eid = id()
        effects += TvClearNavToken(eid, origin, actorOpId, navRef, discardTemp, at, at + ACTOR_EFFECT_BOUND_MS)
        if (keepGenerator) Unit
    }
    private fun reasonFor(f: HandoffFailure): HandoffReason = when (f) {
        HandoffFailure.PROFILE_LOCKED -> HandoffReason.profile_locked
        HandoffFailure.PROFILE_MISMATCH -> HandoffReason.profile_mismatch
        HandoffFailure.UNSUPPORTED, HandoffFailure.BUSY -> HandoffReason.unsupported
        else -> HandoffReason.not_ready
    }
    private fun endReasonFor(f: HandoffFailure): TvEndReason = when (f) {
        HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
        HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
        HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
        else -> TvEndReason.NOT_READY
    }
    private fun gateFailure(origin: ActorOrigin, expectedProfile: ProfileSnapshot? = null): HandoffFailure? {
        val ctx = st.ctx ?: return HandoffFailure.DISCONNECTED
        val s = ctx.session
        if (ctx.origin() != origin) return HandoffFailure.DISCONNECTED
        if (!s.pinned || !s.authenticated) return HandoffFailure.DISCONNECTED
        val p = s.localProfile
        if (p == null || p.locked) return HandoffFailure.PROFILE_LOCKED
        if (!ProfileBindingBounds.isValidProfile(p)) return HandoffFailure.PROFILE_LOCKED
        if (expectedProfile != null && p != expectedProfile) return HandoffFailure.PROFILE_MISMATCH
        if (!s.playGranted) return HandoffFailure.NOT_READY
        if (!s.eligibleLocalHost || !s.localAuthorized) return HandoffFailure.NOT_READY
        return null
    }

    private fun startEnding(reason: TvEndReason, at: Long, revokePeer: String? = null) {
        val p = st.phase as? TvLaunching ?: return
        val keepNav = st.inFlight.filterValues { it.kind is TvInFlight.Navigate }
        st = st.copy(
            phase = TvEnding(p.op, p.binding, p.navRef, reason, endingDeadlineMs = at + ACTOR_EFFECT_BOUND_MS),
            inFlight = keepNav,
        )
        val eid = id()
        add(
            TvInvalidateToken(eid, p.op.origin, p.op.actorOpId, p.navRef, at, at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<TvInFlight>(TvInFlight.InvalidateToken(p.navRef), at + ACTOR_EFFECT_BOUND_MS),
        )
        if (revokePeer != null) revoke(p.op.origin, p.op.actorOpId, revokePeer, at)
    }
    private fun rejectUnlaunchedIfLive(op: TvReducerLaunchOperation, at: Long) {
        val ctx = st.ctx
        if (ctx != null && ctx.origin() == op.origin && ctx.session.pinned && ctx.session.authenticated) {
            reject(op.origin, op.actorOpId, op.handoff.id, HandoffReason.not_ready, null, at)
        }
    }
    private fun failEnding(p: TvEnding, at: Long, failure: HandoffFailure = HandoffFailure.NOT_READY) {
        clearNav(p.op.origin, p.op.actorOpId, p.navRef, discardTemp = true, at = at)
        st = st.copy(
            phase = TvFailed(p.op.handoff.id, p.op.origin, p.op.actorOpId, failure, navRefCleared = true),
            inFlight = emptyMap(),
        )
        rejectUnlaunchedIfLive(p.op, at)
    }
    private fun endEnding(p: TvEnding, at: Long) {
        clearNav(p.op.origin, p.op.actorOpId, p.navRef, discardTemp = true, at = at)
        val failed = p.reason == TvEndReason.FAILURE || p.reason == TvEndReason.TIMEOUT || p.reason == TvEndReason.NOT_READY
        st = if (failed) {
            st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, p.op.actorOpId, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
        } else {
            st.copy(phase = TvEnded(p.op.handoff.id, p.op.origin, p.op.actorOpId, p.reason), inFlight = emptyMap())
        }
        if (failed) rejectUnlaunchedIfLive(p.op, at)
    }
    private fun endPreLaunch(requestId: String?, opOrigin: ActorOrigin, actorOpId: Long, reason: TvEndReason, at: Long) {
        st = st.copy(
            phase = TvEnded(requestId, opOrigin, actorOpId, reason),
            inFlight = emptyMap(),
        )
    }
    private fun buildLaunch(handoff: Handoff, binding: ProfileBinding, origin: ActorOrigin, actorOpId: Long, at: Long) {
        val navRef = "nav-$actorOpId-${seq + 1}"
        val eidToken = id()
        effects += TvNewToken(eidToken, origin, actorOpId, navRef, at, at)
        sendStatus(origin, actorOpId, HandoffStatus(handoff.id, HandoffState.RECEIVED), at)
        val cacheId = id()
        add(TvCacheWrite(cacheId, origin, actorOpId, handoff, at, at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<TvInFlight>(TvInFlight.CacheWrite, at + ACTOR_EFFECT_BOUND_MS))
        val settings = st.ctx?.hostKind == TvHostKind.SETTINGS
        var mainReady = true
        if (settings) {
            val transId = id()
            add(TvTransitionSettingsToMain(transId, origin, actorOpId, at, at + ACTOR_EFFECT_BOUND_MS),
                PendingEffect<TvInFlight>(TvInFlight.TransitionSettings, at + ACTOR_EFFECT_BOUND_MS))
            mainReady = false
        }
        st = st.copy(
            phase = TvLaunching(
                op = TvReducerLaunchOperation(actorOpId, handoff, origin),
                binding = binding, navRef = navRef, launchDeadlineMs = at + PROFILE_PLAY_START_TIMEOUT_MS,
                cacheDone = false, mainReady = mainReady, navigateEmitted = false,
                ownTransitionPending = settings,
            ),
        )
    }
    private fun maybeNavigate(at: Long) {
        val p = st.phase as? TvLaunching ?: return
        if (p.navigateEmitted || !p.cacheDone || !p.mainReady) return
        val ctx = st.ctx ?: return
        if (ctx.hostKind != TvHostKind.MAIN || ctx.origin() != p.op.origin || !isLiveEligible(ctx.session)) return
        val sess = ctx.session
        if (sess.localProfile?.accountKeyIndex != p.binding.tvAccountKeyIndex ||
            sess.localProfile?.profileName != p.binding.tvProfileName) return
        val eid = id()
        add(TvNavigate(eid, p.op.origin, p.op.actorOpId, p.navRef, p.op.handoff, at, at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<TvInFlight>(TvInFlight.Navigate(p.navRef), at + ACTOR_EFFECT_BOUND_MS))
        st = st.copy(phase = p.copy(navigateEmitted = true))
    }
    private fun maybeStartTvPersist(c: TvConsenting, at: Long) {
        val pd = c.phoneDecision ?: return
        val td = c.tvDecision ?: return
        val b = c.bindingId ?: return
        if (!pd.approved || !td.approved || pd.bindingId != b || td.bindingId != b) return
        if (c.subphase != TvConsentSubphase.AWAITING_DECISIONS) return
        val eid = id()
        add(
            TvPersistBinding(eid, c.op.origin, c.op.actorOpId, c.op.requestId, b,
                c.op.phoneProfile, c.op.tvProfile, pd, td, at, at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<TvInFlight>(TvInFlight.Persist, at + ACTOR_EFFECT_BOUND_MS),
        )
        st = st.copy(phase = c.copy(subphase = TvConsentSubphase.PERSISTING))
    }

    private fun startHandoffValidation(event: TvWireHandoff, prior: TvPhase) {
        val ctx = st.ctx
        if (ctx == null || event.origin != ctx.origin() || event.actorOpId != 0L) { drop("tv-handoff-origin", event.at); return }
        val fail = gateFailure(event.origin)
        if (fail != null) {
            reject(event.origin, 0L, event.handoff.id, reasonFor(fail), null, event.at)
            if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) {
                revoke(event.origin, 0L, event.origin.peerId, event.at)
            }
            st = st.copy(phase = prior, inFlight = emptyMap())
            return
        }
        if (event.handoff.id.isBlank() || !HandoffValidation.isValidBindingId(event.handoff.profile.bindingId)) {
            reject(event.origin, 0L, event.handoff.id, HandoffReason.unsupported, null, event.at)
            st = st.copy(phase = prior, inFlight = emptyMap())
            return
        }
        val opId = nextOp()
        val eid = id()
        add(
            TvLookupBinding(eid, event.origin, opId, ctx.session.authenticatedPeerId, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<TvInFlight>(TvInFlight.Lookup, event.at + ACTOR_EFFECT_BOUND_MS),
        )
        st = st.copy(phase = TvValidating(event.handoff, opId, event.origin, eid))
    }

    private fun handleOffer(event: TvWireOffer) {
        val ctx = st.ctx
        if (ctx == null || event.origin != ctx.origin()) { drop("tv-offer-origin", event.at); return }
        val active = activeOp()
        val phase = st.phase
        val activePhase = phase is TvValidating || phase is TvConsenting || phase is TvAwaitHandoff || phase is TvLaunching || phase is TvEnding
        if (activePhase && active != null) {
            if (event.actorOpId != active.actorOpId) { drop("tv-offer-op", event.at); return }
            val req = event.offer.requestId
            if (phase is TvConsenting && req == phase.op.requestId) { drop("tv-offer-dup", event.at); return }
            val op = TvConsentOperation(active.actorOpId, req, event.offer,
                ProfileSnapshot(event.offer.phoneAccountKeyIndex, event.offer.phoneProfileName),
                ctx.session.localProfile ?: ProfileSnapshot(0, "TV"), ctx.session.localDeviceName, active.origin)
            declineString(op, event.at)
            return
        }
        if (event.actorOpId != 0L) { drop("tv-offer-op", event.at); return }
        val fail = gateFailure(event.origin)
        if (fail != null) {
            if (ctx.session.authenticated) declineDecision(event.offer.requestId, event.origin, 0L, event.at)
            return
        }
        if (!ProfileBindingBounds.isValidText(event.offer.requestId, ProfileBindingBounds.MAX_REQUEST_ID_BYTES) ||
            !ProfileBindingBounds.isValidText(event.offer.phoneProfileName, ProfileBindingBounds.MAX_PROFILE_NAME_BYTES)) {
            declineDecision(event.offer.requestId, event.origin, 0L, event.at)
            return
        }
        val tvProfile = ctx.session.localProfile ?: return
        val phoneProfile = ProfileSnapshot(event.offer.phoneAccountKeyIndex, event.offer.phoneProfileName)
        val opId = nextOp()
        val op = TvConsentOperation(opId, event.offer.requestId, event.offer, phoneProfile, tvProfile, ctx.session.localDeviceName, event.origin)
        val eid = id()
        add(
            TvNewId(eid, event.origin, opId, IdPurpose.BINDING_ID, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
            PendingEffect<TvInFlight>(TvInFlight.NewId(IdPurpose.BINDING_ID), event.at + ACTOR_EFFECT_BOUND_MS),
        )
        st = st.copy(phase = TvConsenting(op, TvConsentSubphase.NEW_BINDING_ID, consentDeadlineMs = event.at + PROFILE_CONSENT_TIMEOUT_MS))
    }

    private fun applyContext(newCtx: TvHostContext?, oldOrigin: ActorOrigin, at: Long) {
        val old = st.ctx
        st = st.copy(ctx = newCtx)
        val oldProfile = old?.session?.localProfile
        val newProfile = newCtx?.session?.localProfile
        val profileChanged = old != null && newCtx != null && oldProfile != newProfile
        if (profileChanged) {
            val o = newCtx?.origin() ?: oldOrigin
            revoke(o, currentOpId(), old?.session?.authenticatedPeerId ?: oldOrigin.peerId, at)
        }
        val phase = st.phase
        when (phase) {
            TvIdle -> Unit
            is TvValidating -> {
                val profileFail = if (profileChanged) {
                    if (newProfile == null || newProfile.locked) HandoffFailure.PROFILE_LOCKED else HandoffFailure.PROFILE_MISMATCH
                } else null
                val fail = gateFailure(phase.origin) ?: profileFail
                if (fail != null) {
                    if (fail != HandoffFailure.DISCONNECTED) {
                        reject(phase.origin, phase.actorOpId, phase.handoff.id, reasonFor(fail), null, at)
                    }
                    if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) {
                        val o = newCtx?.origin() ?: oldOrigin
                        if (!profileChanged) revoke(o, phase.actorOpId, oldOrigin.peerId, at)
                    }
                    st = st.copy(phase = TvFailed(phase.handoff.id, phase.origin, phase.actorOpId, fail), inFlight = emptyMap())
                }
            }
            is TvConsenting -> {
                val expectedProfile = phase.op.tvProfile
                val fail = if (newCtx == null) HandoffFailure.DISCONNECTED else {
                    val nc = newCtx
                    val ns = nc.session
                    val np = newProfile
                    when {
                        nc.origin() != phase.op.origin -> HandoffFailure.DISCONNECTED
                        !ns.pinned || !ns.authenticated -> HandoffFailure.DISCONNECTED
                        np == null || np.locked -> HandoffFailure.PROFILE_LOCKED
                        np != expectedProfile -> HandoffFailure.PROFILE_MISMATCH
                        !ns.playGranted || !ns.eligibleLocalHost || !ns.localAuthorized -> HandoffFailure.NOT_READY
                        else -> null
                    }
                }
                if (fail != null) {
                    val reason = endReasonFor(fail)
                    val live = newCtx != null && newCtx.origin() == phase.op.origin &&
                        newCtx.session.pinned && newCtx.session.authenticated
                    if (live) declineString(phase.op, at)
                    st = st.copy(phase = TvEnded(phase.op.requestId, phase.op.origin, phase.op.actorOpId, reason), inFlight = emptyMap())
                    if ((fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) && !profileChanged) {
                        val o = newCtx?.origin() ?: oldOrigin
                        revoke(o, phase.op.actorOpId, phase.op.origin.peerId, at)
                    }
                }
            }
            is TvAwaitHandoff -> {
                val expectedProfile = phase.binding.tvAccountKeyIndex to phase.binding.tvProfileName
                val fail = if (newCtx == null) HandoffFailure.DISCONNECTED else {
                    val nc = newCtx
                    val ns = nc.session
                    val np = newProfile
                    when {
                        nc.origin() != phase.op.origin -> HandoffFailure.DISCONNECTED
                        !ns.pinned || !ns.authenticated -> HandoffFailure.DISCONNECTED
                        np == null || np.locked -> HandoffFailure.PROFILE_LOCKED
                        np.accountKeyIndex != expectedProfile.first ||
                            np.profileName != expectedProfile.second -> HandoffFailure.PROFILE_MISMATCH
                        !ns.playGranted || !ns.eligibleLocalHost || !ns.localAuthorized -> HandoffFailure.NOT_READY
                        else -> null
                    }
                }
                if (fail != null) {
                    st = st.copy(phase = TvEnded(phase.op.requestId, phase.op.origin, phase.op.actorOpId, endReasonFor(fail)), inFlight = emptyMap())
                    if ((fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) && !profileChanged) {
                        val o = newCtx?.origin() ?: oldOrigin
                        revoke(o, phase.op.actorOpId, phase.op.origin.peerId, at)
                    }
                }
            }
            is TvLaunching -> {
                val controlled = old != null && newCtx != null &&
                    old.hostKind == TvHostKind.SETTINGS && newCtx.hostKind == TvHostKind.MAIN &&
                    newCtx.origin() == phase.op.origin &&
                    isLiveEligible(newCtx.session) &&
                    newProfile?.accountKeyIndex == phase.binding.tvAccountKeyIndex &&
                    newProfile.profileName == phase.binding.tvProfileName
                val same = old == newCtx
                if (phase.ownTransitionPending && !same) {
                    val nc = newCtx
                    val hostAllowed = nc != null && (
                        nc.hostKind == TvHostKind.SETTINGS ||
                            (nc.hostKind == TvHostKind.MAIN && nc.session.eligibleLocalHost)
                        )
                    val liveSame = nc != null && nc.origin() == phase.op.origin &&
                        nc.session.pinned && nc.session.authenticated && nc.session.playGranted &&
                        nc.session.localAuthorized && hostAllowed &&
                        newProfile?.accountKeyIndex == phase.binding.tvAccountKeyIndex &&
                        newProfile.profileName == phase.binding.tvProfileName
                    if (!liveSame) {
                        val reason = when {
                            nc == null || nc.origin() != phase.op.origin ||
                                !nc.session.pinned || !nc.session.authenticated -> TvEndReason.DISCONNECTED
                            newProfile == null || newProfile.locked -> TvEndReason.PROFILE_LOCKED
                            newProfile.accountKeyIndex != phase.binding.tvAccountKeyIndex ||
                                newProfile.profileName != phase.binding.tvProfileName -> TvEndReason.PROFILE_MISMATCH
                            else -> TvEndReason.NOT_READY
                        }
                        startEnding(reason, at)
                    } else {
                        val becameMain = nc.hostKind == TvHostKind.MAIN && nc.session.eligibleLocalHost
                        st = st.copy(phase = phase.copy(ownTransitionPending = !becameMain))
                        if (becameMain) maybeNavigate(at)
                    }
                } else if (controlled) {
                    maybeNavigate(at)
                } else if (!same) {
                    val fail = if (newCtx == null) HandoffFailure.DISCONNECTED else {
                        val nc = newCtx
                        val ns = nc.session
                        val np = newProfile
                        when {
                            nc.origin() != phase.op.origin -> HandoffFailure.DISCONNECTED
                            !ns.pinned || !ns.authenticated -> HandoffFailure.DISCONNECTED
                            np == null || np.locked -> HandoffFailure.PROFILE_LOCKED
                            np.accountKeyIndex != phase.binding.tvAccountKeyIndex ||
                                np.profileName != phase.binding.tvProfileName -> HandoffFailure.PROFILE_MISMATCH
                            !ns.playGranted || !ns.eligibleLocalHost || !ns.localAuthorized -> HandoffFailure.NOT_READY
                            else -> null
                        }
                    }
                    val reason = when (fail) {
                        HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                        HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                        HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                        else -> TvEndReason.PAUSE
                    }
                    startEnding(reason, at)
                }
            }
            is TvEnding -> Unit
            is TvLaunched -> {
                val invalid = newCtx == null || newCtx.origin() != phase.origin ||
                    !newCtx.session.pinned || !newCtx.session.authenticated ||
                    !isLiveEligible(newCtx.session) || newProfile != oldProfile
                if (invalid) st = st.copy(phase = TvIdle, inFlight = emptyMap())
            }
            is TvFailed, is TvEnded, is TvUnknown -> {
                if (newCtx == null || !newCtx.session.pinned || !newCtx.session.authenticated || !isLiveEligible(newCtx.session) || profileChanged) {
                    st = st.copy(phase = TvIdle, inFlight = emptyMap())
                }
            }
        }
    }

    private fun handleDone(event: TvEffectDone): TvRun {
        val done = event.done
        val phase = st.phase
        // Special nav/token completions: validate pending effect + origin + op + navRef exactly.
        if (done is TvDone.NavigateAccepted || done is TvDone.NavigateRefused) {
            val ref = if (done is TvDone.NavigateAccepted) done.navRef else (done as TvDone.NavigateRefused).navRef
            val launchPhase = when (phase) {
                is TvLaunching -> phase
                is TvEnding -> phase
                else -> null
            } ?: return drop("tv-stale-nav", event.at)
            val opOrigin = if (phase is TvLaunching) phase.op.origin else (phase as TvEnding).op.origin
            val opId = if (phase is TvLaunching) phase.op.actorOpId else (phase as TvEnding).op.actorOpId
            val navRef = if (phase is TvLaunching) phase.navRef else (phase as TvEnding).navRef
            if (event.origin != opOrigin || event.actorOpId != opId || ref != navRef) return drop("tv-foreign-nav", event.at)
            val pending = st.inFlight[event.effectId] ?: return drop("tv-stale-nav", event.at)
            val pk = pending.kind
            if (pk !is TvInFlight.Navigate || pk.navRef != navRef) return drop("tv-nav-kind", event.at)
            if (done is TvDone.NavigateAccepted) {
                clearNav(opOrigin, opId, navRef, discardTemp = false, at = event.at)
                val handoff = if (phase is TvLaunching) phase.op.handoff else (phase as TvEnding).op.handoff
                st = st.copy(phase = TvLaunched(handoff, opOrigin, opId), inFlight = emptyMap())
                val ctx = st.ctx
                if (ctx != null && ctx.origin() == opOrigin && isLiveEligible(ctx.session)) {
                    sendStatus(opOrigin, opId, HandoffStatus(handoff.id, HandoffState.STARTED), event.at)
                }
            } else {
                clearNav(opOrigin, opId, navRef, discardTemp = true, at = event.at)
                val launchOp = if (phase is TvLaunching) phase.op else (phase as TvEnding).op
                st = st.copy(phase = TvFailed(launchOp.handoff.id, opOrigin, opId, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
                rejectUnlaunchedIfLive(launchOp, event.at)
            }
            return this
        }
        if (done is TvDone.TokensInvalidated) {
            val p = phase as? TvEnding ?: return drop("tv-stale-tokens", event.at)
            if (event.origin != p.op.origin || event.actorOpId != p.op.actorOpId || done.navRef != p.navRef)
                return drop("tv-foreign-tokens", event.at)
            val pending = st.inFlight[event.effectId] ?: return drop("tv-stale-tokens", event.at)
            val pk = pending.kind
            if (pk !is TvInFlight.InvalidateToken || pk.navRef != p.navRef) return drop("tv-token-kind", event.at)
            if (done.outcome == TokenInvalidationOutcome.NAVIGATING) {
                val navPending = st.inFlight.values.any {
                    val k = it.kind
                    k is TvInFlight.Navigate && k.navRef == p.navRef
                }
                clear(event.effectId)
                if (!navPending) {
                    failEnding(p, event.at)
                } else {
                    st = st.copy(phase = p.copy(outcome = TokenInvalidationOutcome.NAVIGATING))
                }
            } else {
                endEnding(p, event.at)
            }
            return this
        }
        val pending = st.inFlight[event.effectId] ?: return drop("tv-stale-done", event.at)
        val op = activeOp() ?: return drop("tv-stale-done", event.at)
        if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("tv-foreign-done", event.at)
        val kind = pending.kind
        when (kind) {
            TvInFlight.Lookup -> {
                val d = done as? TvDone.Lookup ?: return drop("tv-kind-done", event.at)
                val p = st.phase as? TvValidating ?: return drop("tv-state-done", event.at)
                clear(event.effectId)
                val fail = gateFailure(p.origin)
                if (fail != null) {
                    if (fail != HandoffFailure.DISCONNECTED) reject(p.origin, p.actorOpId, p.handoff.id, reasonFor(fail), null, event.at)
                    if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) revoke(p.origin, p.actorOpId, p.origin.peerId, event.at)
                    st = st.copy(phase = TvIdle, inFlight = emptyMap())
                    return this
                }
                val ctx = st.ctx ?: return drop("tv-no-ctx", event.at)
                val gate = ProfileGate.evaluate(
                    ref = p.handoff.profile,
                    storedBinding = d.binding,
                    activeProfile = ctx.session.localProfile,
                    authenticatedPeerId = ctx.session.authenticatedPeerId,
                )
                if (!gate.approved) {
                    reject(p.origin, p.actorOpId, p.handoff.id, gate.wireReason ?: HandoffReason.profile_mismatch, gate.detail, event.at)
                    if (gate.wireReason == HandoffReason.profile_locked || gate.wireReason == HandoffReason.profile_mismatch) {
                        revoke(p.origin, p.actorOpId, p.origin.peerId, event.at)
                    }
                    st = st.copy(phase = TvIdle, inFlight = emptyMap())
                } else {
                    buildLaunch(p.handoff, d.binding!!, p.origin, p.actorOpId, event.at)
                }
            }
            is TvInFlight.NewId -> {
                val d = done as? TvDone.Id ?: return drop("tv-kind-done", event.at)
                if (d.purpose != IdPurpose.BINDING_ID || kind.purpose != IdPurpose.BINDING_ID) return drop("tv-purpose-done", event.at)
                val p = st.phase as? TvConsenting ?: return drop("tv-state-done", event.at)
                clear(event.effectId)
                if (!HandoffValidation.isValidBindingId(d.id)) {
                    declineString(p.op, event.at)
                    st = st.copy(phase = TvFailed(p.op.requestId, p.op.origin, p.op.actorOpId, HandoffFailure.NOT_READY), inFlight = emptyMap())
                } else {
                    val quote = ProfileBindingQuote(p.op.requestId, p.op.tvProfile.accountKeyIndex, p.op.tvProfile.profileName,
                        p.op.tvName, p.op.offer.phoneName, d.id)
                    val eid = id()
                    add(TvSendQuote(eid, p.op.origin, p.op.actorOpId, quote, event.at, event.at + ACTOR_EFFECT_BOUND_MS),
                        PendingEffect<TvInFlight>(TvInFlight.SendQuote, event.at + ACTOR_EFFECT_BOUND_MS))
                    st = st.copy(phase = p.copy(subphase = TvConsentSubphase.SENDING_QUOTE, bindingId = d.id))
                }
            }
            TvInFlight.SendQuote -> {
                if (done !is TvDone.QuoteSent) return drop("tv-kind-done", event.at)
                val p = st.phase as? TvConsenting ?: return drop("tv-state-done", event.at)
                clear(event.effectId)
                if (p.subphase != TvConsentSubphase.SENDING_QUOTE) return drop("tv-quote-late", event.at)
                st = st.copy(phase = p.copy(subphase = TvConsentSubphase.AWAITING_DECISIONS))
            }
            TvInFlight.Persist -> {
                val d = done as? TvDone.PersistDone ?: return drop("tv-kind-done", event.at)
                val p = st.phase as? TvConsenting ?: return drop("tv-state-done", event.at)
                clear(event.effectId)
                if (!d.ok) {
                    declineString(p.op, event.at)
                    st = st.copy(phase = TvFailed(p.op.requestId, p.op.origin, p.op.actorOpId, HandoffFailure.NOT_READY), inFlight = emptyMap())
                    return this
                }
                val ctx = st.ctx
                if (ctx == null || ctx.origin() != p.op.origin || !isLiveEligible(ctx.session) || ctx.session.localProfile != p.op.tvProfile) {
                    st = st.copy(phase = TvFailed(p.op.requestId, p.op.origin, p.op.actorOpId, HandoffFailure.PROFILE_MISMATCH), inFlight = emptyMap())
                    return this
                }
                val bId = p.bindingId ?: return drop("tv-no-binding", event.at)
                val binding = ProfileBinding(p.op.origin.peerId, p.op.phoneProfile.accountKeyIndex,
                    p.op.tvProfile.accountKeyIndex, p.op.phoneProfile.profileName, p.op.tvProfile.profileName, bId)
                val eid = id()
                effects += TvSendDecision(eid, p.op.origin, p.op.actorOpId,
                    ProfileBindingDecision(p.op.requestId, approved = true, bindingId = bId), event.at, event.at + ACTOR_EFFECT_BOUND_MS)
                st = st.copy(phase = TvAwaitHandoff(p.op, binding, p.consentDeadlineMs), inFlight = emptyMap())
            }
            TvInFlight.CacheWrite -> {
                val d = done as? TvDone.CacheDone ?: return drop("tv-kind-done", event.at)
                val p = st.phase as? TvLaunching ?: return drop("tv-state-done", event.at)
                clear(event.effectId)
                if (!d.ok) { startEnding(TvEndReason.FAILURE, event.at); return this }
                st = st.copy(phase = p.copy(cacheDone = true))
                maybeNavigate(event.at)
            }
            TvInFlight.TransitionSettings -> {
                if (done !is TvDone.HostMainReady) return drop("tv-kind-done", event.at)
                val p = st.phase as? TvLaunching ?: return drop("tv-state-done", event.at)
                clear(event.effectId)
                st = st.copy(phase = p.copy(mainReady = true))
                maybeNavigate(event.at)
            }
            is TvInFlight.Navigate, is TvInFlight.InvalidateToken -> return drop("tv-special-nav", event.at)
        }
        return this
    }

    private fun handleFailed(event: TvEffectFailed): TvRun {
        val phase = st.phase
        val pending = st.inFlight[event.effectId] ?: return drop("tv-stale-fail", event.at)
        val op = activeOp() ?: return drop("tv-stale-fail", event.at)
        if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("tv-foreign-fail", event.at)
        if (phase is TvEnding) {
            val k = pending.kind
            if (k is TvInFlight.Navigate && event.dispatchProvenNotRun) {
                failEnding(phase, event.at)
            } else {
                // Unknown navigation exception or token-invalidation exception reconciles; never assume Throwable = refusal.
                drop("tv-ending-fail-deferred", event.at)
            }
            return this
        }
        if (phase is TvLaunching && pending.kind is TvInFlight.Navigate) {
            val p = phase
            if (event.dispatchProvenNotRun) {
                clearNav(p.op.origin, p.op.actorOpId, p.navRef, discardTemp = true, at = event.at)
                st = st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, p.op.actorOpId, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
                rejectUnlaunchedIfLive(p.op, event.at)
            } else {
                startEnding(TvEndReason.TIMEOUT, event.at)
            }
            return this
        }
        when (phase) {
            is TvValidating -> {
                clear(event.effectId)
                reject(phase.origin, phase.actorOpId, phase.handoff.id, HandoffReason.not_ready, null, event.at)
                st = st.copy(phase = TvFailed(phase.handoff.id, phase.origin, phase.actorOpId, HandoffFailure.NOT_READY), inFlight = emptyMap())
            }
            is TvConsenting -> {
                clear(event.effectId)
                declineString(phase.op, event.at)
                st = st.copy(phase = TvFailed(phase.op.requestId, phase.op.origin, phase.op.actorOpId, HandoffFailure.NOT_READY), inFlight = emptyMap())
            }
            is TvAwaitHandoff -> {
                clear(event.effectId)
                st = st.copy(phase = TvEnded(phase.op.requestId, phase.op.origin, phase.op.actorOpId, TvEndReason.FAILURE), inFlight = emptyMap())
            }
            is TvLaunching -> {
                clear(event.effectId)
                startEnding(TvEndReason.FAILURE, event.at)
            }
            else -> drop("tv-state-fail", event.at)
        }
        return this
    }

    private fun handleDeadline(event: TvEvent): TvRun {
        val op = activeOp() ?: return drop("tv-stale-timer", event.at)
        if (st.phase is TvEnding && event is TvEffectDeadline) {
            // Committed/ending navigation reconciles only on token WON or proven refusal; effect timers never fail it.
            return drop("tv-ending-effect-deadline", event.at)
        }
        if (event is TvEndingDeadline) {
            val p = st.phase as? TvEnding ?: return drop("tv-stale-timer", event.at)
            if (event.origin != p.op.origin || event.actorOpId != p.op.actorOpId) return drop("tv-foreign-timer", event.at)
            if (event.at < p.endingDeadlineMs) return drop("tv-early-timer", event.at)
            st = st.copy(phase = TvUnknown(p.op.handoff.id, p.op.origin, p.op.actorOpId, p.reason), inFlight = emptyMap())
            return this
        }
        when (event) {
            is TvConsentDeadline -> {
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("tv-foreign-timer", event.at)
                when (val p = st.phase) {
                    is TvConsenting -> {
                        if (event.at < p.consentDeadlineMs) return drop("tv-early-timer", event.at)
                        declineString(p.op, event.at)
                        st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, p.op.actorOpId, TvEndReason.CONSENT_TIMEOUT), inFlight = emptyMap())
                    }
                    is TvAwaitHandoff -> {
                        if (event.at < p.consentDeadlineMs) return drop("tv-early-timer", event.at)
                        st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, p.op.actorOpId, TvEndReason.CONSENT_TIMEOUT), inFlight = emptyMap())
                    }
                    else -> return drop("tv-stale-timer", event.at)
                }
            }
            is TvLaunchDeadline -> {
                val p = st.phase as? TvLaunching ?: return drop("tv-stale-timer", event.at)
                if (event.origin != p.op.origin || event.actorOpId != p.op.actorOpId || event.handoffId != p.op.handoff.id)
                    return drop("tv-foreign-timer", event.at)
                if (event.at < p.launchDeadlineMs) return drop("tv-early-timer", event.at)
                startEnding(TvEndReason.TIMEOUT, event.at)
            }
            is TvEffectDeadline -> {
                val pending = st.inFlight[event.effectId] ?: return drop("tv-stale-timer", event.at)
                if (event.origin != op.origin || event.actorOpId != op.actorOpId) return drop("tv-foreign-timer", event.at)
                if (event.at < pending.boundUntil) return drop("tv-early-timer", event.at)
                if (st.phase is TvLaunching && pending.kind is TvInFlight.Navigate) {
                    startEnding(TvEndReason.TIMEOUT, event.at)
                    return this
                }
                return handleFailed(TvEffectFailed(event.effectId, event.origin, event.actorOpId, "EffectBound", event.at))
            }
            else -> return drop("tv-stale-timer", event.at)
        }
        return this
    }

    private fun handleDecision(event: TvWireDecision) {
        val phase = st.phase
        val p = phase as? TvConsenting ?: run { drop("tv-stale-dec", event.at); return }
        if (event.origin != p.op.origin || event.actorOpId != p.op.actorOpId) { drop("tv-foreign-dec", event.at); return }
        if (event.decision.requestId != p.op.requestId) { drop("tv-dec-req", event.at); return }
        if (p.subphase == TvConsentSubphase.PERSISTING || p.subphase == TvConsentSubphase.NEW_BINDING_ID) {
            drop("tv-dec-state", event.at); return
        }
        val ctx = st.ctx
        if (ctx == null || ctx.origin() != p.op.origin || !isLiveEligible(ctx.session) || ctx.session.localProfile != p.op.tvProfile) {
            drop("tv-dec-gate", event.at); return
        }
        if (!event.decision.approved) {
            declineString(p.op, event.at)
            st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, p.op.actorOpId, TvEndReason.DECLINED), inFlight = emptyMap())
            return
        }
        val bindingId = p.bindingId
        if (bindingId == null || event.decision.bindingId != bindingId) { drop("tv-dec-binding", event.at); return }
        if (p.subphase == TvConsentSubphase.SENDING_QUOTE) {
            val quotePending = st.inFlight.entries.firstOrNull { it.value.kind == TvInFlight.SendQuote }
            if (quotePending == null) { drop("tv-dec-nopending", event.at); return }
            clear(quotePending.key)
            if (p.phoneApproved) { drop("tv-dec-late", event.at); return }
            val np = p.copy(subphase = TvConsentSubphase.AWAITING_DECISIONS, phoneApproved = true, phoneDecision = event.decision)
            st = st.copy(phase = np)
            if (np.tvApproved && np.tvDecision != null) maybeStartTvPersist(np, event.at)
            return
        }
        if (p.phoneApproved) { drop("tv-dec-late", event.at); return }
        val np = p.copy(phoneApproved = true, phoneDecision = event.decision)
        st = st.copy(phase = np)
        if (np.tvApproved && np.tvDecision != null) maybeStartTvPersist(np, event.at)
    }

    private fun handleWireHandoff(event: TvWireHandoff) {
        val ctx = st.ctx
        if (ctx == null || event.origin != ctx.origin()) { drop("tv-handoff-origin", event.at); return }
        val phase = st.phase
        val active = activeOp()
        val activePhase = phase is TvValidating || phase is TvConsenting || phase is TvAwaitHandoff || phase is TvLaunching || phase is TvEnding
        if (!activePhase) {
            startHandoffValidation(event, phase)
            return
        }
        if (active == null || event.actorOpId != active.actorOpId) { drop("tv-handoff-op", event.at); return }
        when (phase) {
            is TvValidating -> {
                if (phase.handoff.id == event.handoff.id) drop("tv-handoff-dup", event.at)
                else busy(phase.origin, phase.actorOpId, event.handoff, event.at)
            }
            is TvConsenting -> busy(phase.op.origin, phase.op.actorOpId, event.handoff, event.at)
            is TvAwaitHandoff -> {
                if (event.handoff.profile.bindingId != phase.binding.bindingId) {
                    busy(phase.op.origin, phase.op.actorOpId, event.handoff, event.at)
                    return
                }
                val fail = gateFailure(phase.op.origin, phase.op.tvProfile)
                if (fail != null) {
                    reject(phase.op.origin, phase.op.actorOpId, event.handoff.id, reasonFor(fail), null, event.at)
                    if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) {
                        revoke(phase.op.origin, phase.op.actorOpId, phase.op.origin.peerId, event.at)
                    }
                    st = st.copy(phase = TvFailed(event.handoff.id, phase.op.origin, phase.op.actorOpId, fail), inFlight = emptyMap())
                    return
                }
                val gate = ProfileGate.evaluate(event.handoff.profile, phase.binding, ctx.session.localProfile, ctx.session.authenticatedPeerId)
                if (gate.approved) {
                    buildLaunch(event.handoff, phase.binding, phase.op.origin, phase.op.actorOpId, event.at)
                } else {
                    reject(phase.op.origin, phase.op.actorOpId, event.handoff.id, gate.wireReason ?: HandoffReason.profile_mismatch, gate.detail, event.at)
                    revoke(phase.op.origin, phase.op.actorOpId, phase.op.origin.peerId, event.at)
                    st = st.copy(phase = TvFailed(event.handoff.id, phase.op.origin, phase.op.actorOpId, HandoffFailure.PROFILE_MISMATCH), inFlight = emptyMap())
                }
            }
            is TvLaunching -> {
                if (phase.op.handoff.id == event.handoff.id) drop("tv-handoff-dup", event.at)
                else busy(phase.op.origin, phase.op.actorOpId, event.handoff, event.at)
            }
            is TvEnding -> {
                if (phase.op.handoff.id == event.handoff.id) drop("tv-handoff-dup", event.at)
                else busy(phase.op.origin, phase.op.actorOpId, event.handoff, event.at)
            }
            else -> Unit
        }
    }

    fun apply(event: TvEvent): TvRun {
        when (event) {
            is TvContextChanged -> { applyContext(event.ctx, event.oldOrigin, event.at); return this }
            is TvSessionClosed -> {
                val ctx = st.ctx
                if (ctx == null || event.origin != ctx.origin()) return drop("tv-foreign-close", event.at)
                val active = activeOp()
                if (active != null && event.actorOpId != active.actorOpId) return drop("tv-foreign-close", event.at)
                if (active == null && event.actorOpId != 0L) return drop("tv-foreign-close", event.at)
                val newCtx = ctx.copy(session = disconnectedCtx(ctx.session))
                applyContext(newCtx, ctx.origin(), event.at)
                return this
            }
            is TvForget -> {
                val active = activeOp()
                if (active != null && active.origin.peerId == event.peerId) {
                    when (val ph = st.phase) {
                        is TvLaunching -> startEnding(TvEndReason.DISCONNECTED, event.at, revokePeer = event.peerId)
                        is TvEnding -> {
                            // Ending owns the token fence; preserve its pending Navigate/InvalidateToken registration.
                            revoke(event.origin, event.actorOpId, event.peerId, event.at)
                        }
                        else -> {
                            revoke(event.origin, event.actorOpId, event.peerId, event.at)
                            val handoffId = (ph as? TvValidating)?.handoff?.id
                            st = st.copy(phase = TvEnded(handoffId, active.origin, active.actorOpId, TvEndReason.DISCONNECTED), inFlight = emptyMap())
                        }
                    }
                } else {
                    revoke(event.origin, event.actorOpId, event.peerId, event.at)
                }
                if (st.ctx?.origin()?.peerId == event.peerId) st = st.copy(ctx = null)
                return this
            }
            is TvWireOffer -> { handleOffer(event); return this }
            is TvWireDecision -> { handleDecision(event); return this }
            is TvWireHandoff -> { handleWireHandoff(event); return this }
            is TvPromptVisible -> {
                val p = st.phase as? TvConsenting ?: return drop("tv-prompt-state", event.at)
                if (!eventOwnsHandle(event)) return drop("tv-foreign-prompt", event.at)
                if (p.subphase != TvConsentSubphase.AWAITING_DECISIONS) return drop("tv-prompt-early", event.at)
                st = st.copy(phase = p.copy(promptRendered = true, promptResumed = event.resumed))
                return this
            }
            is TvOk -> {
                val p = st.phase as? TvConsenting ?: return drop("tv-ok-state", event.at)
                if (!eventOwnsHandle(event)) return drop("tv-foreign-ok", event.at)
                if (p.subphase != TvConsentSubphase.AWAITING_DECISIONS || !p.promptRendered || !p.promptResumed || p.tvApproved || p.bindingId == null)
                    return drop("tv-ok-state", event.at)
                val f = gateFailure(p.op.origin, p.op.tvProfile)
                if (f != null) {
                    val reason = endReasonFor(f)
                    declineString(p.op, event.at)
                    st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, p.op.actorOpId, reason), inFlight = emptyMap())
                    return this
                }
                val td = ProfileBindingDecision(p.op.requestId, approved = true, bindingId = p.bindingId)
                val np = p.copy(tvApproved = true, tvDecision = td)
                st = st.copy(phase = np)
                if (np.phoneApproved && np.phoneDecision != null) maybeStartTvPersist(np, event.at)
                return this
            }
            is TvCancel -> {
                val p = st.phase as? TvConsenting ?: return drop("tv-cancel-state", event.at)
                if (!eventOwnsHandle(event)) return drop("tv-foreign-cancel", event.at)
                declineString(p.op, event.at)
                st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, p.op.actorOpId, TvEndReason.DECLINED), inFlight = emptyMap())
                return this
            }
            is TvEffectDone -> return handleDone(event)
            is TvEffectFailed -> return handleFailed(event)
            is TvConsentDeadline, is TvLaunchDeadline, is TvEffectDeadline, is TvEndingDeadline -> return handleDeadline(event)
        }
    }
    private fun eventOwnsHandle(event: TvEvent): Boolean {
        val op = activeOp() ?: return false
        return event.origin == op.origin && event.actorOpId == op.actorOpId
    }
}
