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
    val peerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "ActorOrigin(peerPresent=${peerId.isNotBlank()}, generation=$sessionGeneration)"
}

internal fun originOf(ctx: ProfileBindingSessionContext): ActorOrigin =
    ActorOrigin(ctx.authenticatedPeerId, ctx.sessionToken, ctx.sessionGeneration)

internal fun originMatches(ctx: ProfileBindingSessionContext?, origin: ActorOrigin): Boolean =
    ctx != null && ctx.authenticatedPeerId == origin.peerId &&
        ctx.sessionToken == origin.sessionToken && ctx.sessionGeneration == origin.sessionGeneration

internal fun isLiveEligible(ctx: ProfileBindingSessionContext?): Boolean =
    ctx != null && ctx.isConsentEligible() && ctx.localProfile?.locked == false

internal fun disconnectedCtx(ctx: ProfileBindingSessionContext): ProfileBindingSessionContext =
    ctx.copy(
        pinned = false,
        authenticated = false,
        playGranted = false,
        eligibleLocalHost = false,
    )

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

internal data class PhoneReducerOperation(
    val operationId: String,
    val peerId: String,
    val tvName: String,
    val request: SendToTvRequest,
    val origin: ActorOrigin,
    val phoneProfile: ProfileSnapshot,
    val drops: List<DroppedSource> = emptyList(),
)

internal data class PhoneHandle(val operationId: String, val requestId: String? = null)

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
) : PhonePhase

internal enum class PhoneSendStage { NEW_HANDOFF_ID, SENDING_HANDOFF, WAITING_STATUS }
internal data class PhoneSending(
    val op: PhoneReducerOperation,
    val stage: PhoneSendStage,
    val handoffId: String? = null,
    val profileRef: ProfileBindingRef? = null,
    val launchDeadlineMs: Long? = null,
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
    val ctx: ProfileBindingSessionContext? = null,
    val phase: PhonePhase = PhoneIdle,
    val status: TvHandoffStatus = TvHandoffStatus.Idle,
    val inFlight: Map<String, PhoneInFlight> = emptyMap(),
    val effectSeq: Long = 0L,
)

internal sealed interface PhoneEffect {
    val effectId: String
    val origin: ActorOrigin
    val at: Long
    val boundUntil: Long
}

internal data class PhoneLookupBinding(
    override val effectId: String, override val origin: ActorOrigin, val peerId: String,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneNewId(
    override val effectId: String, override val origin: ActorOrigin, val purpose: IdPurpose,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneSendOffer(
    override val effectId: String, override val origin: ActorOrigin, val offer: ProfileBindingOffer,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneSendDecision(
    override val effectId: String, override val origin: ActorOrigin, val decision: ProfileBindingDecision,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhonePersistBinding(
    override val effectId: String, override val origin: ActorOrigin,
    val requestId: String, val bindingId: String,
    val phoneProfile: ProfileSnapshot, val tvProfile: ProfileSnapshot,
    val phoneDecision: ProfileBindingDecision, val tvDecision: ProfileBindingDecision,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneSendHandoff(
    override val effectId: String, override val origin: ActorOrigin,
    val request: SendToTvRequest, val handoffId: String, val profileRef: ProfileBindingRef,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhonePlayLocal(
    override val effectId: String, override val origin: ActorOrigin, val request: SendToTvRequest,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneRevokeBinding(
    override val effectId: String, override val origin: ActorOrigin, val peerId: String,
    override val at: Long, override val boundUntil: Long,
) : PhoneEffect
internal data class PhoneNotice(
    override val effectId: String, override val origin: ActorOrigin,
    val operationId: String, val text: String, override val at: Long, override val boundUntil: Long,
) : PhoneEffect

internal sealed interface PhoneDone {
    data class Lookup(val binding: ProfileBinding?) : PhoneDone
    data class Id(val purpose: IdPurpose, val id: String) : PhoneDone
    data class OfferSent(val sentAt: Long) : PhoneDone
    data object DecisionSent : PhoneDone
    data class PersistDone(val ok: Boolean) : PhoneDone
    data class HandoffSent(val handoffId: String, val sentAt: Long) : PhoneDone
    data object LocalPlayDone : PhoneDone
    data class RevokeDone(val removed: Boolean) : PhoneDone
}

internal sealed interface PhoneEvent {
    val at: Long
}

internal data class PhoneSend(
    val request: SendToTvRequest, val tvName: String, val peerId: String,
    val drops: List<DroppedSource> = emptyList(), override val at: Long,
) : PhoneEvent
internal data class PhoneAllow(val handle: PhoneHandle, override val at: Long) : PhoneEvent
internal data class PhoneCancel(val handle: PhoneHandle, override val at: Long) : PhoneEvent
internal data class PhonePlayHere(val handle: PhoneHandle, override val at: Long) : PhoneEvent
internal data class PhoneDismiss(override val at: Long) : PhoneEvent
internal data class PhoneWireQuote(
    val origin: ActorOrigin, val quote: ProfileBindingQuote, override val at: Long,
) : PhoneEvent
internal data class PhoneWireDecision(
    val origin: ActorOrigin, val decision: ProfileBindingDecision, override val at: Long,
) : PhoneEvent
internal data class PhoneWireStatus(
    val origin: ActorOrigin, val status: HandoffStatus, override val at: Long,
) : PhoneEvent
internal data class PhoneEffectDone(
    val effectId: String, val origin: ActorOrigin, val done: PhoneDone, override val at: Long,
) : PhoneEvent
internal data class PhoneEffectFailed(
    val effectId: String, val origin: ActorOrigin, val errorClass: String, override val at: Long,
) : PhoneEvent
internal data class PhoneConsentDeadline(val operationId: String, override val at: Long) : PhoneEvent
internal data class PhoneLaunchDeadline(val operationId: String, override val at: Long) : PhoneEvent
internal data class PhoneEffectDeadline(
    val effectId: String, val origin: ActorOrigin, override val at: Long,
) : PhoneEvent
internal data class PhoneContextChanged(
    val ctx: ProfileBindingSessionContext?, override val at: Long,
) : PhoneEvent
internal data class PhoneSessionClosed(override val at: Long) : PhoneEvent

internal data class PhoneReduction(val state: PhoneActorState, val effects: List<PhoneEffect>)

internal object PhoneHandoffReducer {
    fun reduce(state: PhoneActorState, event: PhoneEvent): PhoneReduction =
        PhoneReducerRun(state).apply(event).finish()
}

private class PhoneReducerRun(initial: PhoneActorState) {
    private var st = initial
    private var seq = initial.effectSeq
    private val effects = ArrayList<PhoneEffect>()
    private fun id(): String { seq++; return "phone-$seq" }
    private fun add(effect: PhoneEffect, inFlight: PhoneInFlight? = null) {
        effects += effect
        if (inFlight != null) st = st.copy(inFlight = st.inFlight + (effect.effectId to inFlight))
    }
    private fun clearEffect(effectId: String) { st = st.copy(inFlight = st.inFlight - effectId) }
    private fun setPhase(p: PhonePhase, status: TvHandoffStatus = st.status): PhoneReducerRun {
        st = st.copy(phase = p, status = status, inFlight = emptyMap()); return this
    }
    private fun originForActive(op: PhoneReducerOperation): ActorOrigin = op.origin
    private fun terminal(p: PhonePhase, status: TvHandoffStatus) = setPhase(p, status)
    private fun notice(op: PhoneReducerOperation, at: Long) {
        val eid = id()
        add(PhoneNotice(eid, op.origin, op.operationId, HandoffText.ALREADY_SENDING, at, at))
    }
    private fun revoke(origin: ActorOrigin, peerId: String, at: Long) {
        val eid = id()
        add(PhoneRevokeBinding(eid, origin, peerId, at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun lookup(op: PhoneReducerOperation, at: Long) {
        val eid = id()
        add(PhoneLookupBinding(eid, op.origin, op.peerId, at, at + ACTOR_EFFECT_BOUND_MS), PhoneInFlight.Lookup)
        st = st.copy(phase = PhoneCheckBinding(op, eid))
    }
    private fun newId(op: PhoneReducerOperation, purpose: IdPurpose, at: Long): String {
        val eid = id()
        add(PhoneNewId(eid, op.origin, purpose, at, at + ACTOR_EFFECT_BOUND_MS), PhoneInFlight.NewId(purpose))
        return eid
    }
    fun finish() = PhoneReduction(st.copy(effectSeq = seq), effects)

    private fun failureForGate(op: PhoneReducerOperation): HandoffFailure? {
        val ctx = st.ctx ?: return HandoffFailure.DISCONNECTED
        if (!originMatches(ctx, op.origin) || !ctx.pinned || !ctx.authenticated) return HandoffFailure.DISCONNECTED
        val p = ctx.localProfile ?: return HandoffFailure.PHONE_PROFILE_LOCKED
        if (p.locked) return HandoffFailure.PHONE_PROFILE_LOCKED
        if (p != op.phoneProfile) return HandoffFailure.PROFILE_MISMATCH
        if (!ctx.playGranted || !ctx.eligibleLocalHost || !ctx.localAuthorized) return HandoffFailure.NOT_READY
        return null
    }

    private fun finishActiveFailure(op: PhoneReducerOperation, failure: HandoffFailure, at: Long, hold: Boolean = true) {
        val held = if (hold && failure == HandoffFailure.DISCONNECTED) op.request else null
        val can = failure == HandoffFailure.DISCONNECTED
        val detail = null
        val status = TvHandoffStatus.CantPlay(op.tvName, failure, detail, can)
        val newEffects = ArrayList<PhoneEffect>()
        if (failure == HandoffFailure.DISCONNECTED || failure == HandoffFailure.PHONE_PROFILE_LOCKED || failure == HandoffFailure.PROFILE_MISMATCH) {
            val eid = id()
            newEffects += PhoneSendDecision(eid, op.origin, ProfileBindingDecision(requestIdFor(st.phase), approved = false), at, at + ACTOR_EFFECT_BOUND_MS)
        }
        setPhase(PhoneCantPlay(op, failure, detail, can, held), status)
        if (failure == HandoffFailure.PHONE_PROFILE_LOCKED || failure == HandoffFailure.PROFILE_MISMATCH) {
            revoke(op.origin, op.peerId, at)
        }
        effects += newEffects
    }

    private fun requestIdFor(phase: PhonePhase): String = when (phase) {
        is PhoneConsenting -> phase.requestId ?: ""
        else -> ""
    }

    private fun startSend(op: PhoneReducerOperation, profileRef: ProfileBindingRef, at: Long) {
        val eid = newId(op, IdPurpose.HANDOFF_ID, at)
        st = st.copy(
            phase = PhoneSending(op, PhoneSendStage.NEW_HANDOFF_ID, profileRef = profileRef),
            status = TvHandoffStatus.Sending(op.tvName, op.drops),
            inFlight = st.inFlight + (eid to PhoneInFlight.NewId(IdPurpose.HANDOFF_ID)),
        )
    }

    private fun startPersist(c: PhoneConsenting, at: Long) {
        val quote = c.quote ?: return
        val pd = c.phoneDecision ?: return
        val td = c.tvDecision ?: return
        val eid = id()
        add(
            PhonePersistBinding(
                effectId = eid, origin = c.op.origin, requestId = quote.requestId, bindingId = quote.bindingId,
                phoneProfile = c.op.phoneProfile,
                tvProfile = ProfileSnapshot(quote.tvAccountKeyIndex, quote.tvProfileName),
                phoneDecision = pd, tvDecision = td,
                at = at, boundUntil = at + ACTOR_EFFECT_BOUND_MS,
            ),
            PhoneInFlight.Persist,
        )
        st = st.copy(phase = c.copy(subphase = PhoneConsentSubphase.PERSISTING))
    }

    private fun acceptTerminalSend(event: PhoneSend) {
        val req = event.request
        val ctx = st.ctx
        fun reject(f: HandoffFailure, detail: String? = null, can: Boolean = false) {
            val op = PhoneReducerOperation(req.operationId, event.peerId, event.tvName, req,
                origin = ctx?.let(::originOf) ?: ActorOrigin("", "", 0),
                phoneProfile = ctx?.localProfile ?: ProfileSnapshot(0, "Phone", locked = true),
                drops = event.drops)
            val stt = TvHandoffStatus.CantPlay(event.tvName, f, detail, can && f == HandoffFailure.DISCONNECTED)
            setPhase(PhoneCantPlay(op, f, detail, can && f == HandoffFailure.DISCONNECTED, if (can && f == HandoffFailure.DISCONNECTED) req else null), stt)
        }
        if (req.links.isEmpty()) {
            reject(if (event.drops.isNotEmpty()) HandoffFailure.REQUIRES_PHONE else HandoffFailure.NO_LINKS)
            return
        }
        if (ctx == null) { reject(HandoffFailure.DISCONNECTED, can = true); return }
        val profile = ctx.localProfile
        if (profile?.locked == true) { reject(HandoffFailure.PHONE_PROFILE_LOCKED); return }
        if (profile == null || !ProfileBindingBounds.isValidProfile(profile)) { reject(HandoffFailure.PROFILE_MISMATCH, detail = null); return }
        if (ctx.authenticatedPeerId != event.peerId) { reject(HandoffFailure.NOT_READY); return }
        if (!ctx.pinned || !ctx.authenticated) { reject(HandoffFailure.DISCONNECTED, can = true); return }
        if (!ctx.playGranted || !ctx.eligibleLocalHost || !ctx.localAuthorized) { reject(HandoffFailure.NOT_READY); return }
        val op = PhoneReducerOperation(req.operationId, event.peerId, event.tvName, req, originOf(ctx), profile, event.drops)
        st = st.copy(phase = PhoneIdle, status = TvHandoffStatus.Idle, inFlight = emptyMap())
        lookup(op, event.at)
    }

    private fun handleContextChanged(event: PhoneEvent, newCtx: ProfileBindingSessionContext?) {
        val old = st.ctx
        if (event is PhoneSessionClosed) {
            st = st.copy(ctx = old?.let(::disconnectedCtx) ?: old)
        } else {
            st = st.copy(ctx = newCtx)
        }
        val active = when (val p = st.phase) {
            is PhoneCheckBinding -> p.op
            is PhoneConsenting -> p.op
            is PhoneSending -> p.op
            else -> null
        }
        if (active != null) {
            val failure = failureForGate(active)
            if (failure != null) finishActiveFailure(active, failure, event.at, hold = true)
            return
        }
        val profileInvalidated = old?.localProfile != null && old.localProfile != st.ctx?.localProfile
        val terminal = st.phase
        if (terminal is PhonePlaying) {
            if (event is PhoneSessionClosed || (st.ctx != null && !isLiveEligible(st.ctx))) {
                setPhase(PhoneIdle, TvHandoffStatus.Idle)
            }
            if (profileInvalidated && old != null) revoke(originOf(old), old.authenticatedPeerId, event.at)
            return
        }
        if (terminal is PhoneCantPlay) {
            val disconn = event is PhoneSessionClosed || st.ctx == null || !originMatches(st.ctx, terminal.op.origin) || !st.ctx!!.pinned || !st.ctx!!.authenticated
            if (disconn) {
                setPhase(terminal.copy(failure = HandoffFailure.DISCONNECTED, detail = null, canPlayHere = true))
            } else {
                val failure = failureForGate(terminal.op)
                if (failure != null) {
                    setPhase(terminal.copy(op = terminal.op, failure = failure, detail = null, canPlayHere = false, heldRequest = null),
                        TvHandoffStatus.CantPlay(terminal.op.tvName, failure))
                    if (failure == HandoffFailure.PHONE_PROFILE_LOCKED || failure == HandoffFailure.PROFILE_MISMATCH) revoke(terminal.op.origin, terminal.op.peerId, event.at)
                }
            }
            if (profileInvalidated) revoke(terminal.op.origin, terminal.op.peerId, event.at)
            return
        }
        if (terminal is PhoneCancelled) {
            if (event is PhoneSessionClosed || st.ctx == null) setPhase(PhoneIdle, TvHandoffStatus.Idle)
            if (profileInvalidated) revoke(terminal.op.origin, terminal.op.peerId, event.at)
            return
        }
        if (profileInvalidated) {
            val origin = st.ctx?.let(::originOf) ?: old?.let(::originOf)
            if (origin != null) revoke(origin, origin.peerId, event.at)
        }
    }

    private fun handleEffectDone(event: PhoneEffectDone) {
        val kind = st.inFlight[event.effectId] ?: return
        val phase = st.phase
        val op = when (phase) {
            is PhoneCheckBinding -> phase.op
            is PhoneConsenting -> phase.op
            is PhoneSending -> phase.op
            else -> null
        }
        if (op != null) {
            if (event.origin != op.origin) return
            val fail = failureForGate(op)
            if (fail != null) { finishActiveFailure(op, fail, event.at); return }
        }
        val done = event.done
        when (kind) {
            PhoneInFlight.Lookup -> {
                if (done !is PhoneDone.Lookup || phase !is PhoneCheckBinding) return
                clearEffect(event.effectId)
                val binding = done.binding
                val ctx = st.ctx
                val profile = ctx?.localProfile
                val validBinding = binding != null && ctx != null && profile != null &&
                    binding.peerId == ctx.authenticatedPeerId &&
                    binding.phoneAccountKeyIndex == profile.accountKeyIndex &&
                    binding.phoneProfileName == profile.profileName
                if (validBinding) {
                    val c = ctx!!
                    val b = binding!!
                    val ref = ProfileBindingRef(
                        peerId = c.localDeviceId,
                        phoneAccountKeyIndex = b.phoneAccountKeyIndex,
                        tvAccountKeyIndex = b.tvAccountKeyIndex,
                        bindingId = b.bindingId,
                    )
                    startSend(phase.op, ref, event.at)
                } else {
                    val eid = newId(phase.op, IdPurpose.CONSENT_REQUEST_ID, event.at)
                    st = st.copy(
                        phase = PhoneConsenting(phase.op, PhoneConsentSubphase.NEW_REQUEST_ID),
                    )
                }
            }
            is PhoneInFlight.NewId -> {
                if (done !is PhoneDone.Id || done.purpose != kind.purpose) return
                clearEffect(event.effectId)
                when (kind.purpose) {
                    IdPurpose.CONSENT_REQUEST_ID -> if (phase is PhoneConsenting) {
                        val ctx = st.ctx ?: return
                        val profile = ctx.localProfile ?: return
                        val offer = ProfileBindingOffer(done.id, profile.accountKeyIndex, profile.profileName, ctx.localDeviceName)
                        val eid = id()
                        add(PhoneSendOffer(eid, phase.op.origin, offer, event.at, event.at + ACTOR_EFFECT_BOUND_MS), PhoneInFlight.SendOffer)
                        st = st.copy(phase = phase.copy(subphase = PhoneConsentSubphase.SENDING_OFFER, requestId = done.id))
                    }
                    IdPurpose.HANDOFF_ID -> if (phase is PhoneSending && phase.profileRef != null) {
                        st = st.copy(phase = phase.copy(stage = PhoneSendStage.SENDING_HANDOFF, handoffId = done.id))
                        val eid = id()
                        add(PhoneSendHandoff(eid, phase.op.origin, phase.op.request, done.id, phase.profileRef, event.at, event.at + ACTOR_EFFECT_BOUND_MS), PhoneInFlight.SendHandoff(done.id))
                    }
                    IdPurpose.BINDING_ID -> Unit
                }
            }
            PhoneInFlight.SendOffer -> if (done is PhoneDone.OfferSent && phase is PhoneConsenting) {
                clearEffect(event.effectId)
                st = st.copy(phase = phase.copy(subphase = PhoneConsentSubphase.WAIT_QUOTE, consentDeadlineMs = done.sentAt + PROFILE_CONSENT_TIMEOUT_MS))
            }
            PhoneInFlight.SendDecision -> if (done is PhoneDone.DecisionSent) clearEffect(event.effectId)
            PhoneInFlight.Persist -> if (done is PhoneDone.PersistDone && phase is PhoneConsenting) {
                clearEffect(event.effectId)
                if (done.ok) {
                    val quote = phase.quote ?: return
                    val ctx = st.ctx ?: return
                    val profile = ctx.localProfile ?: return
                    if (!isLiveEligible(ctx)) return
                    val ref = ProfileBindingRef(ctx.localDeviceId, profile.accountKeyIndex, quote.tvAccountKeyIndex, quote.bindingId)
                    startSend(phase.op, ref, event.at)
                } else {
                    st = st.copy(phase = PhoneCantPlay(phase.op, HandoffFailure.NOT_READY), status = TvHandoffStatus.CantPlay(phase.op.tvName, HandoffFailure.NOT_READY), inFlight = emptyMap())
                    val eid = id()
                    add(PhoneSendDecision(eid, phase.op.origin, ProfileBindingDecision(phase.requestId ?: "", approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                }
            }
            is PhoneInFlight.SendHandoff -> if (done is PhoneDone.HandoffSent && phase is PhoneSending) {
                clearEffect(event.effectId)
                if (done.handoffId != phase.handoffId) return
                val deadline = phase.launchDeadlineMs ?: (done.sentAt + PROFILE_PLAY_START_TIMEOUT_MS)
                st = st.copy(phase = phase.copy(stage = PhoneSendStage.WAITING_STATUS, launchDeadlineMs = deadline))
            }
        }
    }

    private fun handleEffectFailed(event: PhoneEffectFailed) {
        val kind = st.inFlight[event.effectId] ?: return
        val phase = st.phase
        val op = when (phase) {
            is PhoneCheckBinding -> phase.op
            is PhoneConsenting -> phase.op
            is PhoneSending -> phase.op
            else -> null
        } ?: return
        if (event.origin != op.origin) return
        clearEffect(event.effectId)
        val failure = when (kind) {
            is PhoneInFlight.SendHandoff -> HandoffFailure.DISCONNECTED
            else -> HandoffFailure.NOT_READY
        }
        finishActiveFailure(op, failure, event.at, hold = failure == HandoffFailure.DISCONNECTED)
    }

    private fun handleDeadline(event: PhoneEvent) {
        when (event) {
            is PhoneConsentDeadline -> {
                val p = st.phase
                if (p is PhoneConsenting && p.op.operationId == event.operationId && p.consentDeadlineMs != null && event.at >= p.consentDeadlineMs!!) {
                    val eid = id()
                    add(PhoneSendDecision(eid, p.op.origin, ProfileBindingDecision(p.requestId ?: "", approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                    setPhase(PhoneCantPlay(p.op, HandoffFailure.CONSENT_TIMEOUT), TvHandoffStatus.CantPlay(p.op.tvName, HandoffFailure.CONSENT_TIMEOUT))
                }
            }
            is PhoneLaunchDeadline -> {
                val p = st.phase
                if (p is PhoneSending && p.op.operationId == event.operationId && p.launchDeadlineMs != null && event.at >= p.launchDeadlineMs!!) {
                    setPhase(PhoneCantPlay(p.op, HandoffFailure.TIMEOUT), TvHandoffStatus.CantPlay(p.op.tvName, HandoffFailure.TIMEOUT))
                }
            }
            is PhoneEffectDeadline -> {
                val kind = st.inFlight[event.effectId] ?: return
                val phase = st.phase
                val op = when (phase) {
                    is PhoneCheckBinding -> phase.op
                    is PhoneConsenting -> phase.op
                    is PhoneSending -> phase.op
                    else -> null
                } ?: return
                if (event.origin != op.origin) return
                clearEffect(event.effectId)
                val failure = when (kind) {
                    is PhoneInFlight.SendHandoff -> HandoffFailure.DISCONNECTED
                    else -> HandoffFailure.NOT_READY
                }
                finishActiveFailure(op, failure, event.at, hold = failure == HandoffFailure.DISCONNECTED)
            }
            else -> Unit
        }
    }

    fun apply(event: PhoneEvent): PhoneReducerRun {
        when (event) {
            is PhoneSend -> when (st.phase) {
                PhoneIdle, is PhonePlaying, is PhoneCantPlay, is PhoneCancelled -> acceptTerminalSend(event)
                else -> {
                    val p = st.phase
                    val op = when (p) {
                        is PhoneCheckBinding -> p.op
                        is PhoneConsenting -> p.op
                        is PhoneSending -> p.op
                        else -> null
                    }
                    if (op != null) notice(op, event.at)
                }
            }
            is PhoneContextChanged -> handleContextChanged(event, event.ctx)
            is PhoneSessionClosed -> handleContextChanged(event, null)
            is PhoneAllow -> {
                val p = st.phase
                if (p is PhoneConsenting && p.subphase == PhoneConsentSubphase.PROMPT && p.requestId != null &&
                    event.handle.operationId == p.op.operationId && event.handle.requestId == p.requestId &&
                    p.quote != null && !p.localApproved
                ) {
                    val fail = failureForGate(p.op)
                    if (fail != null) { finishActiveFailure(p.op, fail, event.at); return this }
                    val decision = ProfileBindingDecision(p.requestId, approved = true, bindingId = p.quote.bindingId)
                    val eid = id()
                    add(PhoneSendDecision(eid, p.op.origin, decision, event.at, event.at + ACTOR_EFFECT_BOUND_MS), PhoneInFlight.SendDecision)
                    var np = p.copy(localApproved = true, phoneDecision = decision)
                    st = st.copy(phase = np, status = TvHandoffStatus.Sending(p.op.tvName, p.op.drops))
                    if (np.tvApproved) startPersist(np, event.at)
                }
            }
            is PhoneCancel -> {
                val p = st.phase
                val op = when (p) {
                    is PhoneConsenting -> p.op
                    is PhoneSending -> p.op
                    is PhoneCheckBinding -> p.op
                    else -> null
                }
                if (op != null && event.handle.operationId == op.operationId) {
                    val reqId = (p as? PhoneConsenting)?.requestId
                    if (reqId != null) {
                        val eid = id()
                        add(PhoneSendDecision(eid, op.origin, ProfileBindingDecision(reqId, approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                    }
                    setPhase(PhoneCancelled(op), TvHandoffStatus.Declined)
                }
            }
            is PhonePlayHere -> {
                val p = st.phase
                val handleOk = p is PhoneCantPlay && event.handle.operationId == p.op.operationId && p.heldRequest != null
                if (handleOk) {
                    val cp = p as PhoneCantPlay
                    val ctx = st.ctx
                    val lp = ctx?.localProfile
                    val profileOk = ctx != null && lp == cp.op.phoneProfile && lp != null &&
                        !lp.locked && ctx.localAuthorized
                    if (profileOk) {
                        val eid = id()
                        add(PhonePlayLocal(eid, cp.op.origin, cp.heldRequest!!, event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                        setPhase(PhoneIdle, TvHandoffStatus.Idle)
                    } else {
                        setPhase(cp.copy(failure = HandoffFailure.PHONE_PROFILE_LOCKED, canPlayHere = false, heldRequest = null),
                            TvHandoffStatus.CantPlay(cp.op.tvName, HandoffFailure.PHONE_PROFILE_LOCKED))
                    }
                }
            }
            is PhoneDismiss -> when (val p = st.phase) {
                is PhonePlaying -> setPhase(PhoneIdle, TvHandoffStatus.Idle)
                is PhoneCantPlay -> setPhase(PhoneIdle, TvHandoffStatus.Idle)
                is PhoneCancelled -> setPhase(PhoneIdle, TvHandoffStatus.Idle)
                else -> Unit
            }
            is PhoneWireQuote -> {
                val p = st.phase
                if (p is PhoneConsenting && p.subphase == PhoneConsentSubphase.WAIT_QUOTE &&
                    event.origin == p.op.origin && event.quote.requestId == p.requestId
                ) {
                    val fail = failureForGate(p.op)
                    if (fail != null) finishActiveFailure(p.op, fail, event.at)
                    else st = st.copy(phase = p.copy(subphase = PhoneConsentSubphase.PROMPT, quote = event.quote))
                }
            }
            is PhoneWireDecision -> {
                val p = st.phase
                if (p is PhoneConsenting && event.origin == p.op.origin && p.quote != null &&
                    event.decision.requestId == p.requestId
                ) {
                    val fail = failureForGate(p.op)
                    if (fail != null) { finishActiveFailure(p.op, fail, event.at); return this }
                    if (!event.decision.approved) {
                        if (!p.tvApproved) {
                            val eid = id()
                            add(PhoneSendDecision(eid, p.op.origin, ProfileBindingDecision(p.requestId ?: "", approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                            setPhase(PhoneCancelled(p.op), TvHandoffStatus.Declined)
                        }
                    } else if (event.decision.bindingId == p.quote.bindingId && !p.tvApproved) {
                        val np = p.copy(tvApproved = true, tvDecision = event.decision)
                        st = st.copy(phase = np)
                        if (np.localApproved && np.phoneDecision != null) startPersist(np, event.at)
                    }
                }
            }
            is PhoneWireStatus -> {
                val p = st.phase
                if (p is PhoneSending && event.origin == p.op.origin && p.handoffId != null &&
                    event.status.id == p.handoffId
                ) {
                    val fail = failureForGate(p.op)
                    if (fail != null) { finishActiveFailure(p.op, fail, event.at); return this }
                    when (event.status.state) {
                        HandoffState.RECEIVED -> Unit
                        HandoffState.STARTED -> {
                            st = st.copy(phase = PhonePlaying(p.op), status = TvHandoffStatus.Playing(p.op.tvName, p.op.drops), inFlight = emptyMap())
                        }
                        HandoffState.REJECTED -> {
                            val f = when (event.status.reason) {
                                HandoffReason.not_ready -> HandoffFailure.NOT_READY
                                HandoffReason.profile_locked -> HandoffFailure.PROFILE_LOCKED
                                HandoffReason.profile_mismatch -> HandoffFailure.PROFILE_MISMATCH
                                HandoffReason.unsupported -> HandoffFailure.UNSUPPORTED
                                HandoffReason.busy -> HandoffFailure.BUSY
                                null -> HandoffFailure.NOT_READY
                            }
                            val detail = if (f == HandoffFailure.PROFILE_MISMATCH) event.status.reasonDetail else null
                            setPhase(PhoneCantPlay(p.op, f, detail), TvHandoffStatus.CantPlay(p.op.tvName, f, detail))
                        }
                    }
                }
            }
            is PhoneEffectDone -> handleEffectDone(event)
            is PhoneEffectFailed -> handleEffectFailed(event)
            is PhoneConsentDeadline, is PhoneLaunchDeadline, is PhoneEffectDeadline -> handleDeadline(event)
        }
        return this
    }
}

internal enum class TvHostKind { MAIN, SETTINGS }
internal data class TvHostContext(
    val session: ProfileBindingSessionContext,
    val hostKind: TvHostKind = TvHostKind.MAIN,
) {
    fun origin(): ActorOrigin = originOf(session)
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

internal data class TvHandle(val requestId: String)

internal data class TvConsentOperation(
    val requestId: String,
    val offer: ProfileBindingOffer,
    val phoneProfile: ProfileSnapshot,
    val tvProfile: ProfileSnapshot,
    val tvName: String,
    val origin: ActorOrigin,
    val tvHandle: TvHandle = TvHandle(requestId),
)

internal data class TvReducerLaunchOperation(
    val handoff: Handoff,
    val origin: ActorOrigin,
)

internal sealed interface TvPhase
internal data object TvIdle : TvPhase
internal data class TvValidating(
    val handoff: Handoff, val origin: ActorOrigin, val lookupEffectId: String,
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
) : TvPhase
internal enum class TvEndReason { TIMEOUT, DISCONNECTED, PAUSE, PROFILE_LOCKED, PROFILE_MISMATCH, NOT_READY, FAILURE, DECLINED, CONSENT_TIMEOUT }
internal enum class TokenInvalidationOutcome { WON, NAVIGATING }
internal data class TvEnding(
    val op: TvReducerLaunchOperation,
    val binding: ProfileBinding,
    val navRef: String,
    val reason: TvEndReason,
    val outcome: TokenInvalidationOutcome? = null,
) : TvPhase
internal data class TvLaunched(val handoff: Handoff, val origin: ActorOrigin) : TvPhase
internal data class TvFailed(
    val handoffId: String? = null, val origin: ActorOrigin? = null,
    val failure: HandoffFailure? = null, val navRefCleared: Boolean = false,
) : TvPhase
internal data class TvEnded(
    val requestId: String? = null, val origin: ActorOrigin? = null,
    val reason: TvEndReason? = null,
) : TvPhase

internal data class TvActorState(
    val ctx: TvHostContext? = null,
    val phase: TvPhase = TvIdle,
    val inFlight: Map<String, TvInFlight> = emptyMap(),
    val effectSeq: Long = 0L,
)

internal data class TvStatusResult(
    val status: HandoffStatus? = null,
    val notice: String? = null,
    val launched: Boolean = false,
)

internal sealed interface TvEffect {
    val effectId: String
    val origin: ActorOrigin
    val at: Long
    val boundUntil: Long
}
internal data class TvLookupBinding(
    override val effectId: String, override val origin: ActorOrigin, val peerId: String,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvNewId(
    override val effectId: String, override val origin: ActorOrigin, val purpose: IdPurpose,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvSendQuote(
    override val effectId: String, override val origin: ActorOrigin, val quote: ProfileBindingQuote,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvSendDecision(
    override val effectId: String, override val origin: ActorOrigin, val decision: ProfileBindingDecision,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvPersistBinding(
    override val effectId: String, override val origin: ActorOrigin,
    val requestId: String, val bindingId: String,
    val phoneProfile: ProfileSnapshot, val tvProfile: ProfileSnapshot,
    val phoneDecision: ProfileBindingDecision, val tvDecision: ProfileBindingDecision,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvRevokeBinding(
    override val effectId: String, override val origin: ActorOrigin, val peerId: String,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvNewToken(
    override val effectId: String, override val origin: ActorOrigin, val navRef: String,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvInvalidateToken(
    override val effectId: String, override val origin: ActorOrigin, val navRef: String,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvClearNavToken(
    override val effectId: String, override val origin: ActorOrigin, val navRef: String,
    val discardTemporaryGenerator: Boolean,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvCacheWrite(
    override val effectId: String, override val origin: ActorOrigin, val handoff: Handoff,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvTransitionSettingsToMain(
    override val effectId: String, override val origin: ActorOrigin,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvNavigate(
    override val effectId: String, override val origin: ActorOrigin,
    val navRef: String, val handoff: Handoff,
    override val at: Long, override val boundUntil: Long,
) : TvEffect
internal data class TvSendStatus(
    override val effectId: String, override val origin: ActorOrigin, val status: HandoffStatus,
    override val at: Long, override val boundUntil: Long,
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
    data class RevokeDone(val removed: Boolean) : TvDone
}

internal sealed interface TvEvent {
    val at: Long
}
internal data class TvWireOffer(
    val origin: ActorOrigin, val offer: ProfileBindingOffer, override val at: Long,
) : TvEvent
internal data class TvWireDecision(
    val origin: ActorOrigin, val decision: ProfileBindingDecision, override val at: Long,
) : TvEvent
internal data class TvWireHandoff(
    val origin: ActorOrigin, val handoff: Handoff, override val at: Long,
) : TvEvent
internal data class TvOk(val handle: TvHandle, override val at: Long) : TvEvent
internal data class TvCancel(val handle: TvHandle, override val at: Long) : TvEvent
internal data class TvPromptVisible(
    val handle: TvHandle, val resumed: Boolean, override val at: Long,
) : TvEvent
internal data class TvEffectDone(
    val effectId: String, val origin: ActorOrigin, val done: TvDone, override val at: Long,
) : TvEvent
internal data class TvEffectFailed(
    val effectId: String, val origin: ActorOrigin, val errorClass: String, override val at: Long,
) : TvEvent
internal data class TvConsentDeadline(val requestId: String, override val at: Long) : TvEvent
internal data class TvLaunchDeadline(val handoffId: String, override val at: Long) : TvEvent
internal data class TvEffectDeadline(
    val effectId: String, val origin: ActorOrigin, override val at: Long,
) : TvEvent
internal data class TvContextChanged(
    val ctx: TvHostContext?, override val at: Long,
) : TvEvent
internal data class TvSessionClosed(override val at: Long) : TvEvent

internal data class TvReduction(val state: TvActorState, val effects: List<TvEffect>)

internal object TvHandoffReducer {
    fun reduce(state: TvActorState, event: TvEvent): TvReduction =
        TvReducerRun(state).apply(event).finish()
}

private class TvReducerRun(initial: TvActorState) {
    private var st = initial
    private var seq = initial.effectSeq
    private val effects = ArrayList<TvEffect>()
    private fun id(): String { seq++; return "tv-$seq" }
    private fun add(effect: TvEffect, inFlight: TvInFlight? = null) {
        effects += effect
        if (inFlight != null) st = st.copy(inFlight = st.inFlight + (effect.effectId to inFlight))
    }
    private fun clearEffect(effectId: String) { st = st.copy(inFlight = st.inFlight - effectId) }
    private fun origin(): ActorOrigin? = st.ctx?.let { it.origin() }
    fun finish() = TvReduction(st.copy(effectSeq = seq), effects)

    private fun revoke(origin: ActorOrigin, peerId: String, at: Long) {
        val eid = id()
        add(TvRevokeBinding(eid, origin, peerId, at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun decline(op: TvConsentOperation, at: Long) {
        val eid = id()
        add(TvSendDecision(eid, op.origin, ProfileBindingDecision(op.requestId, approved = false), at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun busy(origin: ActorOrigin, handoff: Handoff, at: Long) {
        val eid = id()
        add(TvSendStatus(eid, origin, HandoffStatus(handoff.id, HandoffState.REJECTED, HandoffReason.busy), at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun reject(origin: ActorOrigin, handoffId: String, reason: HandoffReason, detail: String?, at: Long) {
        val eid = id()
        add(TvSendStatus(eid, origin, HandoffStatus(handoffId, HandoffState.REJECTED, reason, detail), at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun sendStatus(origin: ActorOrigin, status: HandoffStatus, at: Long) {
        val eid = id()
        add(TvSendStatus(eid, origin, status, at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun clearNav(origin: ActorOrigin, navRef: String, discardTemp: Boolean, at: Long) {
        val eid = id()
        add(TvClearNavToken(eid, origin, navRef, discardTemp, at, at + ACTOR_EFFECT_BOUND_MS))
    }
    private fun reasonFor(failure: HandoffFailure): HandoffReason = when (failure) {
        HandoffFailure.PROFILE_LOCKED -> HandoffReason.profile_locked
        HandoffFailure.PROFILE_MISMATCH -> HandoffReason.profile_mismatch
        HandoffFailure.UNSUPPORTED, HandoffFailure.REQUIRES_PHONE, HandoffFailure.NO_LINKS -> HandoffReason.unsupported
        HandoffFailure.BUSY -> HandoffReason.busy
        else -> HandoffReason.not_ready
    }

    private fun gateFailure(origin: ActorOrigin, requirePlay: Boolean = true): HandoffFailure? {
        val ctx = st.ctx ?: return HandoffFailure.DISCONNECTED
        val s = ctx.session
        if (s.authenticatedPeerId != origin.peerId || s.sessionToken != origin.sessionToken || s.sessionGeneration != origin.sessionGeneration) {
            return HandoffFailure.DISCONNECTED
        }
        if (!s.pinned || !s.authenticated) return HandoffFailure.DISCONNECTED
        val p = s.localProfile ?: return HandoffFailure.PROFILE_LOCKED
        if (p.locked) return HandoffFailure.PROFILE_LOCKED
        if (!ProfileBindingBounds.isValidProfile(p)) return HandoffFailure.PROFILE_LOCKED
        if (requirePlay && !s.playGranted) return HandoffFailure.NOT_READY
        if (!s.eligibleLocalHost || !s.localAuthorized) return HandoffFailure.NOT_READY
        return null
    }

    private fun endPreLaunch(reason: TvEndReason, at: Long, revokePeer: String? = null, originForRevoke: ActorOrigin? = null) {
        val p = st.phase
        val reqId = (p as? TvConsenting)?.op?.requestId ?: (p as? TvAwaitHandoff)?.op?.requestId ?: (p as? TvValidating)?.handoff?.id
        val orig = originForRevoke ?: origin() ?: (p as? TvValidating)?.origin ?: (p as? TvConsenting)?.op?.origin
        st = st.copy(phase = TvEnded(reqId, orig, reason), inFlight = emptyMap())
        if (revokePeer != null && orig != null) revoke(orig, revokePeer, at)
    }

    private fun startEnding(reason: TvEndReason, at: Long, revokePeer: String? = null) {
        val p = st.phase
        if (p !is TvLaunching) return
        val keepNavigate = st.inFlight.filterValues { it is TvInFlight.Navigate }
        val eid = id()
        add(TvInvalidateToken(eid, p.op.origin, p.navRef, at, at + ACTOR_EFFECT_BOUND_MS), TvInFlight.InvalidateToken(p.navRef))
        st = st.copy(
            phase = TvEnding(p.op, p.binding, p.navRef, reason),
            inFlight = keepNavigate + mapOf(eid to TvInFlight.InvalidateToken(p.navRef)),
        )
        if (revokePeer != null) revoke(p.op.origin, revokePeer, at)
    }

    private fun launchFromBound(handoff: Handoff, binding: ProfileBinding, origin: ActorOrigin, at: Long) {
        val navRef = "nav:${handoff.id}:${at}:${st.effectSeq + 1}"
        val eidToken = id()
        add(TvNewToken(eidToken, origin, navRef, at, at + ACTOR_EFFECT_BOUND_MS))
        sendStatus(origin, HandoffStatus(handoff.id, HandoffState.RECEIVED), at)
        val eidCache = id()
        add(TvCacheWrite(eidCache, origin, handoff, at, at + ACTOR_EFFECT_BOUND_MS), TvInFlight.CacheWrite)
        val hostSettings = st.ctx?.hostKind == TvHostKind.SETTINGS
        var transitionId: String? = null
        if (hostSettings) {
            val eidTransition = id()
            transitionId = eidTransition
            add(TvTransitionSettingsToMain(eidTransition, origin, at, at + ACTOR_EFFECT_BOUND_MS), TvInFlight.TransitionSettings)
        }
        st = st.copy(
            phase = TvLaunching(
                op = TvReducerLaunchOperation(handoff, origin), binding = binding, navRef = navRef,
                launchDeadlineMs = at + PROFILE_PLAY_START_TIMEOUT_MS,
                cacheDone = false, mainReady = !hostSettings, navigateEmitted = false,
            ),
            inFlight = st.inFlight + mapOf(
                eidCache to TvInFlight.CacheWrite,
            ) + if (hostSettings && transitionId != null) mapOf(transitionId to TvInFlight.TransitionSettings) else emptyMap(),
        )
    }

    private fun maybeNavigate(at: Long) {
        val p = st.phase as? TvLaunching ?: return
        if (p.navigateEmitted || !p.cacheDone || !p.mainReady) return
        val ctx = st.ctx ?: return
        if (ctx.hostKind != TvHostKind.MAIN || !isLiveEligible(ctx.session)) return
        val eid = id()
        add(TvNavigate(eid, p.op.origin, p.navRef, p.op.handoff, at, at + ACTOR_EFFECT_BOUND_MS), TvInFlight.Navigate(p.navRef))
        st = st.copy(phase = p.copy(navigateEmitted = true))
    }

    private fun handleOffer(origin: ActorOrigin, offer: ProfileBindingOffer, at: Long) {
        val ctx = st.ctx
        val fail = gateFailure(origin)
        val phase = st.phase
        if (phase !is TvIdle && phase !is TvLaunched && phase !is TvFailed && phase !is TvEnded) {
            when (phase) {
                is TvConsenting -> if (offer.requestId == phase.op.requestId) return else decline(phase.op.copy(requestId = offer.requestId), at)
                is TvAwaitHandoff -> decline(phase.op.copy(requestId = offer.requestId), at)
                is TvValidating -> { val eid = id(); add(TvSendDecision(eid, origin, ProfileBindingDecision(offer.requestId, false), at, at + ACTOR_EFFECT_BOUND_MS)) }
                is TvLaunching -> decline(TvConsentOperation(offer.requestId, offer, ProfileSnapshot(offer.phoneAccountKeyIndex, offer.phoneProfileName), ProfileSnapshot(0, "TV"), ctx?.session?.localDeviceName ?: "TV", origin), at)
                is TvEnding -> decline(TvConsentOperation(offer.requestId, offer, ProfileSnapshot(offer.phoneAccountKeyIndex, offer.phoneProfileName), ProfileSnapshot(0, "TV"), ctx?.session?.localDeviceName ?: "TV", origin), at)
                else -> Unit
            }
            return
        }
        if (fail != null || ctx == null) {
            if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) {
                val eid = id()
                add(TvSendDecision(eid, origin, ProfileBindingDecision(offer.requestId, false), at, at + ACTOR_EFFECT_BOUND_MS))
            } else if (st.ctx != null && st.ctx!!.session.authenticated) {
                val eid = id()
                add(TvSendDecision(eid, origin, ProfileBindingDecision(offer.requestId, false), at, at + ACTOR_EFFECT_BOUND_MS))
            }
            return
        }
        if (offer.requestId.isBlank() || offer.phoneProfileName.isBlank()) return
        val ctxS = ctx.session
        val tvProfile = ctxS.localProfile ?: return
        val phoneProfile = ProfileSnapshot(offer.phoneAccountKeyIndex, offer.phoneProfileName)
        val op = TvConsentOperation(offer.requestId, offer, phoneProfile, tvProfile, ctxS.localDeviceName, origin)
        val eid = id()
        add(TvNewId(eid, origin, IdPurpose.BINDING_ID, at, at + ACTOR_EFFECT_BOUND_MS), TvInFlight.NewId(IdPurpose.BINDING_ID))
        st = st.copy(
            phase = TvConsenting(op, TvConsentSubphase.NEW_BINDING_ID, consentDeadlineMs = at + PROFILE_CONSENT_TIMEOUT_MS),
        )
    }

    private fun startHandoffValidation(origin: ActorOrigin, handoff: Handoff, at: Long, prior: TvPhase? = null) {
        val fail = gateFailure(origin)
        if (fail != null) {
            val code = reasonFor(fail)
            val detail = null
            reject(origin, handoff.id, code, detail, at)
            if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) {
                revoke(origin, origin.peerId, at)
            }
            st = if (prior != null && (prior is TvLaunched || prior is TvFailed || prior is TvEnded)) st.copy(phase = prior!!) else st.copy(phase = TvIdle)
            return
        }
        if (handoff.id.isBlank() || handoff.profile.bindingId.isBlank()) {
            reject(origin, handoff.id, HandoffReason.unsupported, null, at)
            st = if (prior != null) st.copy(phase = prior) else st.copy(phase = TvIdle)
            return
        }
        val peer = st.ctx?.session?.authenticatedPeerId ?: origin.peerId
        val eid = id()
        add(TvLookupBinding(eid, origin, peer, at, at + ACTOR_EFFECT_BOUND_MS), TvInFlight.Lookup)
        st = st.copy(phase = TvValidating(handoff, origin, eid))
    }

    private fun maybeStartTvPersist(c: TvConsenting, at: Long) {
        val pd = c.phoneDecision ?: return
        val td = c.tvDecision ?: return
        if (!pd.approved || !td.approved) return
        val bindingId = c.bindingId ?: return
        if (pd.bindingId != bindingId || td.bindingId != bindingId) return
        val eid = id()
        add(
            TvPersistBinding(
                eid, c.op.origin, c.op.requestId, bindingId,
                c.op.phoneProfile, c.op.tvProfile, pd, td,
                at, at + ACTOR_EFFECT_BOUND_MS,
            ),
            TvInFlight.Persist,
        )
        st = st.copy(phase = c.copy(subphase = TvConsentSubphase.PERSISTING))
    }

    private fun contextGateUpdate(event: TvEvent, newCtx: TvHostContext?) {
        val old = st.ctx
        val origin = old?.origin()
        if (event is TvSessionClosed) {
            st = st.copy(ctx = old?.let { it.copy(session = disconnectedCtx(it.session)) })
        } else {
            st = st.copy(ctx = newCtx)
        }
        val profileInvalidated = old?.session?.localProfile != null && old.session.localProfile != st.ctx?.session?.localProfile
        if (profileInvalidated) {
            val o = origin ?: st.ctx?.origin()
            if (o != null && st.phase !is TvIdle) revoke(o, o.peerId, event.at)
            else if (o != null && st.phase is TvIdle) revoke(o, o.peerId, event.at)
        }
        when (val p = st.phase) {
            is TvValidating -> {
                val fail = gateFailure(p.origin)
                if (fail != null) {
                    reject(p.origin, p.handoff.id, reasonFor(fail), null, event.at)
                    st = st.copy(phase = TvIdle, inFlight = emptyMap())
                }
            }
            is TvConsenting -> {
                val fail = gateFailure(p.op.origin)
                if (fail != null) {
                    val reason = when (fail) {
                        HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                        HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                        HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                        else -> TvEndReason.NOT_READY
                    }
                    endPreLaunch(reason, event.at)
                }
            }
            is TvAwaitHandoff -> {
                val fail = gateFailure(p.op.origin)
                if (fail != null) {
                    val reason = when (fail) {
                        HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                        HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                        HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                        else -> TvEndReason.NOT_READY
                    }
                    endPreLaunch(reason, event.at)
                }
            }
            is TvLaunching -> {
                val newCtx = st.ctx
                val s = newCtx?.session
                val lp = s?.localProfile
                val o = p.op.origin
                val allowedControlled = old != null && newCtx != null &&
                    old.hostKind == TvHostKind.SETTINGS && newCtx.hostKind == TvHostKind.MAIN &&
                    s != null && s.authenticatedPeerId == o.peerId && s.sessionToken == o.sessionToken &&
                    s.sessionGeneration == o.sessionGeneration && s.pinned && s.authenticated &&
                    s.playGranted && s.eligibleLocalHost && s.localAuthorized &&
                    lp != null && !lp.locked &&
                    lp.accountKeyIndex == p.binding.tvAccountKeyIndex &&
                    lp.profileName == p.binding.tvProfileName
                val same = old == newCtx
                if (!allowedControlled && !same) {
                    val fail = gateFailure(o)
                    val reason = when (fail) {
                        HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                        HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                        HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                        else -> TvEndReason.PAUSE
                    }
                    startEnding(reason, event.at)
                }
            }
            is TvEnding -> {
                // already ending; no new nav gating here
            }
            is TvLaunched, is TvFailed, is TvEnded, TvIdle -> {
                if (event is TvSessionClosed || st.ctx == null || (st.ctx != null && !isLiveEligible(st.ctx!!.session))) {
                    if (st.phase !is TvIdle) st = st.copy(phase = TvIdle, inFlight = emptyMap())
                }
            }
        }
    }

    private fun handleEffectDone(event: TvEffectDone) {
        val done = event.done
        // Accepted navigation completion must never be dropped merely because end/disconnect won.
        if (done is TvDone.NavigateAccepted) {
            when (val p = st.phase) {
                is TvLaunching -> if (done.navRef == p.navRef && event.origin == p.op.origin) {
                    st = st.copy(phase = TvLaunched(p.op.handoff, p.op.origin), inFlight = emptyMap())
                    clearNav(p.op.origin, p.navRef, discardTemp = false, at = event.at)
                    if (st.ctx != null && isLiveEligible(st.ctx!!.session)) {
                        sendStatus(p.op.origin, HandoffStatus(p.op.handoff.id, HandoffState.STARTED), event.at)
                    }
                }
                is TvEnding -> if (done.navRef == p.navRef && event.origin == p.op.origin) {
                    st = st.copy(phase = TvLaunched(p.op.handoff, p.op.origin), inFlight = emptyMap())
                    clearNav(p.op.origin, p.navRef, discardTemp = false, at = event.at)
                    if (st.ctx != null && isLiveEligible(st.ctx!!.session)) {
                        sendStatus(p.op.origin, HandoffStatus(p.op.handoff.id, HandoffState.STARTED), event.at)
                    }
                }
                else -> Unit
            }
            return
        }
        if (done is TvDone.NavigateRefused) {
            when (val p = st.phase) {
                is TvLaunching -> if (done.navRef == p.navRef && event.origin == p.op.origin) {
                    clearNav(p.op.origin, p.navRef, discardTemp = true, at = event.at)
                    st = st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
                }
                is TvEnding -> if (done.navRef == p.navRef && event.origin == p.op.origin) {
                    clearNav(p.op.origin, p.navRef, discardTemp = true, at = event.at)
                    st = st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
                }
                else -> Unit
            }
            return
        }
        if (done is TvDone.TokensInvalidated) {
            val p = st.phase
            if (p is TvEnding && done.navRef == p.navRef && event.origin == p.op.origin) {
                if (done.outcome == TokenInvalidationOutcome.NAVIGATING) {
                    st = st.copy(phase = p.copy(outcome = TokenInvalidationOutcome.NAVIGATING), inFlight = st.inFlight - event.effectId)
                } else {
                    clearNav(p.op.origin, p.navRef, discardTemp = true, at = event.at)
                    val failed = p.reason == TvEndReason.FAILURE || p.reason == TvEndReason.TIMEOUT || p.reason == TvEndReason.NOT_READY
                    st = if (failed) {
                        st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
                    } else {
                        st.copy(phase = TvEnded(p.op.handoff.id, p.op.origin, p.reason), inFlight = emptyMap())
                    }
                }
            }
            return
        }
        val kind = st.inFlight[event.effectId] ?: return
        val p = st.phase
        val origin = when (p) {
            is TvValidating -> p.origin
            is TvConsenting -> p.op.origin
            is TvAwaitHandoff -> p.op.origin
            is TvLaunching -> p.op.origin
            else -> null
        } ?: return
        if (event.origin != origin) return
        when (kind) {
            TvInFlight.Lookup -> if (done is TvDone.Lookup && p is TvValidating) {
                clearEffect(event.effectId)
                val ctx = st.ctx
                val fail = gateFailure(p.origin)
                if (fail != null) {
                    reject(p.origin, p.handoff.id, reasonFor(fail), null, event.at)
                    if (fail == HandoffFailure.PROFILE_LOCKED || fail == HandoffFailure.PROFILE_MISMATCH) {
                        val o = origin() ?: p.origin
                        revoke(o, o.peerId, event.at)
                    }
                    st = st.copy(phase = TvIdle, inFlight = emptyMap())
                } else {
                    val gate = ProfileGate.evaluate(
                        ref = p.handoff.profile,
                        storedBinding = done.binding,
                        activeProfile = ctx?.session?.localProfile,
                        authenticatedPeerId = ctx?.session?.authenticatedPeerId ?: "",
                    )
                    if (!gate.approved) {
                        reject(p.origin, p.handoff.id, gate.wireReason ?: HandoffReason.profile_mismatch, gate.detail, event.at)
                        if (gate.wireReason == HandoffReason.profile_locked || gate.wireReason == HandoffReason.profile_mismatch) {
                            val o = origin() ?: p.origin
                            revoke(o, o.peerId, event.at)
                        }
                        st = st.copy(phase = TvIdle, inFlight = emptyMap())
                    } else {
                        val b = done.binding!!
                        val binding = if (b.peerId == (ctx?.session?.authenticatedPeerId ?: p.handoff.profile.peerId)) b
                        else b.copy(peerId = p.handoff.profile.peerId)
                        launchFromBound(p.handoff, binding, p.origin, event.at)
                    }
                }
            }
            is TvInFlight.NewId -> if (done is TvDone.Id && done.purpose == kind.purpose && done.purpose == IdPurpose.BINDING_ID && p is TvConsenting) {
                clearEffect(event.effectId)
                if (!HandoffValidation.isValidBindingId(done.id)) {
                    val eid = id()
                    add(TvSendDecision(eid, p.op.origin, ProfileBindingDecision(p.op.requestId, approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                    st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, TvEndReason.FAILURE), inFlight = emptyMap())
                } else {
                    val quote = ProfileBindingQuote(
                        p.op.requestId, p.op.tvProfile.accountKeyIndex, p.op.tvProfile.profileName,
                        p.op.tvName, p.op.offer.phoneName, done.id,
                    )
                    val eid = id()
                    add(TvSendQuote(eid, p.op.origin, quote, event.at, event.at + ACTOR_EFFECT_BOUND_MS), TvInFlight.SendQuote)
                    st = st.copy(phase = p.copy(subphase = TvConsentSubphase.SENDING_QUOTE, bindingId = done.id))
                }
            }
            TvInFlight.SendQuote -> if (done is TvDone.QuoteSent && p is TvConsenting) {
                clearEffect(event.effectId)
                st = st.copy(phase = p.copy(subphase = TvConsentSubphase.AWAITING_DECISIONS))
            }
            TvInFlight.Persist -> if (done is TvDone.PersistDone && p is TvConsenting) {
                clearEffect(event.effectId)
                if (done.ok) {
                    val bindingId = p.bindingId!!
                    val binding = ProfileBinding(
                        peerId = st.ctx?.session?.authenticatedPeerId ?: p.op.origin.peerId,
                        phoneAccountKeyIndex = p.op.phoneProfile.accountKeyIndex,
                        tvAccountKeyIndex = p.op.tvProfile.accountKeyIndex,
                        phoneProfileName = p.op.phoneProfile.profileName,
                        tvProfileName = p.op.tvProfile.profileName,
                        bindingId = bindingId,
                    )
                    // Ack only after durable persist was observed as current.
                    val eid = id()
                    add(TvSendDecision(eid, p.op.origin, ProfileBindingDecision(p.op.requestId, approved = true, bindingId = bindingId), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                    st = st.copy(phase = TvAwaitHandoff(p.op, binding, p.consentDeadlineMs), inFlight = st.inFlight - event.effectId)
                } else {
                    val eid = id()
                    add(TvSendDecision(eid, p.op.origin, ProfileBindingDecision(p.op.requestId, approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                    st = st.copy(phase = TvFailed(p.op.requestId, p.op.origin, HandoffFailure.NOT_READY), inFlight = emptyMap())
                }
            }
            TvInFlight.CacheWrite -> if (done is TvDone.CacheDone && p is TvLaunching) {
                clearEffect(event.effectId)
                if (done.ok) {
                    st = st.copy(phase = p.copy(cacheDone = true))
                    maybeNavigate(event.at)
                } else {
                    startEnding(TvEndReason.FAILURE, event.at)
                }
            }
            TvInFlight.TransitionSettings -> if (done is TvDone.HostMainReady && p is TvLaunching) {
                clearEffect(event.effectId)
                st = st.copy(phase = p.copy(mainReady = true))
                maybeNavigate(event.at)
            }
            is TvInFlight.Navigate -> if (p is TvLaunching) {
                if (done is TvDone.NavigateAccepted && done.navRef == p.navRef) {
                    st = st.copy(phase = TvLaunched(p.op.handoff, p.op.origin), inFlight = emptyMap())
                    clearNav(p.op.origin, p.navRef, discardTemp = false, at = event.at)
                    if (st.ctx != null && isLiveEligible(st.ctx!!.session)) {
                        sendStatus(p.op.origin, HandoffStatus(p.op.handoff.id, HandoffState.STARTED), event.at)
                    }
                } else if (done is TvDone.NavigateRefused && done.navRef == p.navRef) {
                    clearNav(p.op.origin, p.navRef, discardTemp = true, at = event.at)
                    st = st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
                }
            }
            else -> Unit
        }
    }

    private fun handleEffectFailed(event: TvEffectFailed) {
        val p = st.phase
        if (p is TvEnding) {
            val kind = st.inFlight[event.effectId] ?: return
            if (kind is TvInFlight.Navigate || kind is TvInFlight.InvalidateToken) {
                clearNav(p.op.origin, p.navRef, discardTemp = true, at = event.at)
                st = st.copy(phase = TvFailed(p.op.handoff.id, p.op.origin, HandoffFailure.NOT_READY, navRefCleared = true), inFlight = emptyMap())
            }
            return
        }
        val kind = st.inFlight[event.effectId] ?: return
        val origin = when (p) {
            is TvValidating -> p.origin
            is TvConsenting -> p.op.origin
            is TvAwaitHandoff -> p.op.origin
            is TvLaunching -> p.op.origin
            else -> null
        } ?: return
        if (event.origin != origin) return
        clearEffect(event.effectId)
        when (p) {
            is TvValidating -> {
                reject(p.origin, p.handoff.id, HandoffReason.not_ready, null, event.at)
                st = st.copy(phase = TvFailed(p.handoff.id, p.origin, HandoffFailure.NOT_READY), inFlight = emptyMap())
            }
            is TvConsenting -> {
                val eid = id()
                add(TvSendDecision(eid, p.op.origin, ProfileBindingDecision(p.op.requestId, approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                st = st.copy(phase = TvFailed(p.op.requestId, p.op.origin, HandoffFailure.NOT_READY), inFlight = emptyMap())
            }
            is TvAwaitHandoff -> {
                st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, TvEndReason.FAILURE), inFlight = emptyMap())
            }
            is TvLaunching -> {
                if (kind is TvInFlight.Navigate) {
                    startEnding(TvEndReason.TIMEOUT, event.at)
                } else {
                    startEnding(TvEndReason.FAILURE, event.at)
                }
            }
            else -> Unit
        }
    }

    private fun handleDeadline(event: TvEvent) {
        when (event) {
            is TvConsentDeadline -> {
                val p = st.phase
                if (p is TvConsenting && p.op.requestId == event.requestId && event.at >= p.consentDeadlineMs) {
                    val eid = id()
                    add(TvSendDecision(eid, p.op.origin, ProfileBindingDecision(p.op.requestId, approved = false), event.at, event.at + ACTOR_EFFECT_BOUND_MS))
                    st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, TvEndReason.CONSENT_TIMEOUT), inFlight = emptyMap())
                } else if (p is TvAwaitHandoff && p.op.requestId == event.requestId && event.at >= p.consentDeadlineMs) {
                    st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, TvEndReason.CONSENT_TIMEOUT), inFlight = emptyMap())
                }
            }
            is TvLaunchDeadline -> {
                val p = st.phase
                if (p is TvLaunching && p.op.handoff.id == event.handoffId && event.at >= p.launchDeadlineMs) {
                    startEnding(TvEndReason.TIMEOUT, event.at)
                }
            }
            is TvEffectDeadline -> {
                if (st.inFlight.containsKey(event.effectId)) {
                    handleEffectFailed(TvEffectFailed(event.effectId, event.origin, "EffectBound", event.at))
                }
            }
            else -> Unit
        }
    }

    fun apply(event: TvEvent): TvReducerRun {
        if ((event is TvWireOffer || event is TvWireDecision || event is TvWireHandoff)) {
            val incoming = when (event) {
                is TvWireOffer -> event.origin
                is TvWireDecision -> event.origin
                is TvWireHandoff -> event.origin
                else -> null
            }!!
            val current = st.ctx?.origin()
            if (current == null || current != incoming) return this
        }
        when (event) {
            is TvWireOffer -> handleOffer(event.origin, event.offer, event.at)
            is TvContextChanged -> contextGateUpdate(event, event.ctx)
            is TvSessionClosed -> contextGateUpdate(event, null)
            is TvWireDecision -> {
                val p = st.phase
                if (p is TvConsenting && event.origin == p.op.origin &&
                    event.decision.requestId == p.op.requestId && p.subphase != TvConsentSubphase.PERSISTING &&
                    p.subphase != TvConsentSubphase.NEW_BINDING_ID && p.subphase != TvConsentSubphase.SENDING_QUOTE
                ) {
                    val fail = gateFailure(p.op.origin)
                    if (fail != null) {
                        val reason = when (fail) {
                            HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                            HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                            HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                            else -> TvEndReason.NOT_READY
                        }
                        endPreLaunch(reason, event.at)
                        return this
                    }
                    if (!event.decision.approved) {
                        if (!p.phoneApproved && p.tvApproved) {
                            decline(TvConsentOperation(p.op.requestId, p.op.offer, p.op.phoneProfile, p.op.tvProfile, p.op.tvName, p.op.origin, p.op.tvHandle), event.at)
                        }
                        st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, TvEndReason.DECLINED), inFlight = emptyMap())
                    } else if (event.decision.bindingId == p.bindingId && !p.phoneApproved) {
                        val np = p.copy(phoneApproved = true, phoneDecision = event.decision)
                        st = st.copy(phase = np)
                        if (np.tvApproved && np.tvDecision != null) maybeStartTvPersist(np, event.at)
                    }
                }
            }
            is TvOk -> {
                val p = st.phase
                if (p is TvConsenting && event.handle.requestId == p.op.requestId &&
                    p.promptRendered && p.promptResumed && !p.tvApproved
                ) {
                    val fail = gateFailure(p.op.origin)
                    if (fail != null) {
                        val reason = when (fail) {
                            HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                            HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                            HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                            else -> TvEndReason.NOT_READY
                        }
                        endPreLaunch(reason, event.at)
                        return this
                    }
                    val td = ProfileBindingDecision(p.op.requestId, approved = true, bindingId = p.bindingId)
                    val np = p.copy(tvApproved = true, tvDecision = td)
                    st = st.copy(phase = np)
                    if (np.phoneApproved && np.phoneDecision != null) maybeStartTvPersist(np, event.at)
                }
            }
            is TvCancel -> {
                val p = st.phase
                if (p is TvConsenting && event.handle.requestId == p.op.requestId) {
                    decline(p.op, event.at)
                    st = st.copy(phase = TvEnded(p.op.requestId, p.op.origin, TvEndReason.DECLINED), inFlight = emptyMap())
                }
            }
            is TvPromptVisible -> {
                val p = st.phase
                if (p is TvConsenting && event.handle.requestId == p.op.requestId && p.subphase == TvConsentSubphase.AWAITING_DECISIONS) {
                    st = st.copy(phase = p.copy(promptRendered = true, promptResumed = event.resumed))
                }
            }
            is TvWireHandoff -> {
                val p = st.phase
                val currentActive = p is TvValidating || p is TvConsenting || p is TvAwaitHandoff || p is TvLaunching || p is TvEnding
                if (currentActive) {
                    val o = when (p) {
                        is TvValidating -> p.handoff.id.takeIf { it == event.handoff.id }
                        is TvAwaitHandoff -> null
                        else -> null
                    }
                    if (o != null) { /* duplicate same id ignored */ }
                    else if (p is TvAwaitHandoff && event.handoff.profile.bindingId == p.binding.bindingId) {
                        val fail = gateFailure(p.op.origin)
                        if (fail != null) {
                            val reason = when (fail) {
                                HandoffFailure.PROFILE_LOCKED -> TvEndReason.PROFILE_LOCKED
                                HandoffFailure.PROFILE_MISMATCH -> TvEndReason.PROFILE_MISMATCH
                                HandoffFailure.DISCONNECTED -> TvEndReason.DISCONNECTED
                                else -> TvEndReason.NOT_READY
                            }
                            endPreLaunch(reason, event.at)
                        } else {
                            val gate = ProfileGate.evaluate(
                                event.handoff.profile, p.binding,
                                st.ctx?.session?.localProfile, st.ctx?.session?.authenticatedPeerId ?: "",
                            )
                            if (gate.approved) {
                                launchFromBound(event.handoff, p.binding, event.origin, event.at)
                            } else {
                                reject(event.origin, event.handoff.id, gate.wireReason ?: HandoffReason.profile_mismatch, gate.detail, event.at)
                                st = st.copy(phase = TvFailed(event.handoff.id, event.origin, HandoffFailure.PROFILE_MISMATCH), inFlight = emptyMap())
                            }
                        }
                    } else if (p is TvAwaitHandoff || p is TvLaunching || p is TvConsenting || p is TvValidating || p is TvEnding) {
                        val busyOrigin = st.ctx?.let { it.origin() } ?: event.origin
                        busy(busyOrigin, event.handoff, event.at)
                    }
                } else {
                    startHandoffValidation(event.origin, event.handoff, event.at, prior = p)
                }
            }
            is TvEffectDone -> handleEffectDone(event)
            is TvEffectFailed -> handleEffectFailed(event)
            is TvConsentDeadline, is TvLaunchDeadline, is TvEffectDeadline -> handleDeadline(event)
        }
        return this
    }
}
