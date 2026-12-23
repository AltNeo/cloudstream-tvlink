package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHandoffReducerTest {
    private val phoneId = "phone-1"
    private val tvId = "tv-1"
    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val requestId = "req-1"
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")
    private val baseRequest = request("op-1")

    private fun ctx(
        profile: ProfileSnapshot? = phoneProfile,
        auth: Boolean = true, pinned: Boolean = true, grant: Boolean = true,
        eligible: Boolean = true, authorized: Boolean = true, instance: Long = 1L,
    ) = PhoneReducerContext(
        ProfileBindingSessionContext(
            authenticatedPeerId = tvId, localDeviceId = phoneId, sessionToken = "token-1",
            sessionGeneration = 1L, pinned = pinned, authenticated = auth, playGranted = grant,
            eligibleLocalHost = eligible, localAuthorized = authorized, localProfile = profile,
            localDeviceName = "Pixel 9",
        ),
        instance,
    )

    private fun episode() = ResultEpisode(
        headerName = "Placeholder Show", name = null, poster = null, episode = 1, seasonIndex = null,
        season = null, data = "placeholder", apiName = "PlaceholderProvider", id = 1001, index = 0,
        position = 0L, duration = 0L, score = null, description = null, isFiller = null,
        tvType = TvType.Movie, parentId = 2001, videoWatchState = VideoWatchState.None,
    )

    @Suppress("DEPRECATION")
    private fun link() = ExtractorLink(
        source = "PlaceholderProvider", name = "Direct", url = "https://media.example/video.mp4",
        referer = "https://media.example/page", quality = 720, headers = mapOf("X-Keep" to "v"),
        type = ExtractorLinkType.VIDEO,
    )

    private fun request(id: String = "op-1", links: List<ExtractorLink> = listOf(link())) =
        SendToTvRequest(episode(), links, emptyList(), id)

    private fun binding() = ProfileBinding(tvId, 2, 4, phoneProfile.profileName, tvProfile.profileName, bindingId)
    private fun quote() = ProfileBindingQuote(requestId, 4, tvProfile.profileName, "Living Room TV", "Pixel 9", bindingId)

    private fun op(c: PhoneReducerContext = ctx(), actorId: Long = 1L, req: SendToTvRequest = baseRequest,
                   drops: List<DroppedSource> = emptyList()) =
        PhoneReducerOperation(actorId, req.operationId, tvId, "Living Room TV", req, c.origin(), phoneProfile, drops)

    private fun pending(kind: PhoneInFlight, bound: Long = 11_000L) = PendingEffect<PhoneInFlight>(kind, bound)

    private fun consent(
        c: PhoneReducerContext, sub: PhoneConsentSubphase, requestIdValue: String? = requestId,
        quoteValue: ProfileBindingQuote? = null, local: Boolean = false, tv: Boolean = false,
        deadline: Long? = 60_000L,
    ): PhoneConsenting {
        val o = op(c)
        return PhoneConsenting(
            o, sub, requestIdValue, quoteValue, local, tv,
            if (local) ProfileBindingDecision(requestId, true, bindingId) else null,
            if (tv) ProfileBindingDecision(requestId, true, bindingId) else null,
            deadline,
        )
    }

    private data class Fixture(
        val name: String, val state: PhoneActorState, val actorOpId: Long,
        val pendingId: String? = null, val pendingKind: PhoneInFlight? = null,
        val consentDeadline: Long? = null, val launchDeadline: Long? = null,
    )

    private fun fixture(name: String, phase: PhonePhase, status: TvHandoffStatus, c: PhoneReducerContext = ctx(),
                        actorOpId: Long = 1L, inFlight: Map<String, PendingEffect<PhoneInFlight>> = emptyMap(),
                        deadline: Long? = null, launch: Long? = null, nextOp: Long = 10L): Fixture {
        val first = inFlight.entries.firstOrNull()
        return Fixture(name, PhoneActorState(c, phase, status, inFlight, 50L, nextOp), actorOpId,
            first?.key, first?.value?.kind, deadline, launch)
    }

    private fun buildFixtures(): List<Fixture> {
        val c = ctx(); val o = op(c)
        val quote = quote()
        val ref = ProfileBindingRef(phoneId, 2, 4, bindingId)
        return listOf(
            fixture("Idle", PhoneIdle, TvHandoffStatus.Idle, actorOpId = 0L),
            fixture("CheckBinding", PhoneCheckBinding(o, "phone-1"), TvHandoffStatus.Sending("Living Room TV"),
                inFlight = mapOf("phone-1" to pending(PhoneInFlight.Lookup))),
            fixture("ConsentingNewId", consent(c, PhoneConsentSubphase.NEW_REQUEST_ID, requestIdValue = null, deadline = null),
                TvHandoffStatus.Sending("Living Room TV"), inFlight = mapOf("phone-1" to pending(PhoneInFlight.NewId(IdPurpose.CONSENT_REQUEST_ID)))),
            fixture("ConsentingSendOffer", consent(c, PhoneConsentSubphase.SENDING_OFFER, deadline = null),
                TvHandoffStatus.Sending("Living Room TV"), inFlight = mapOf("phone-1" to pending(PhoneInFlight.SendOffer))),
            fixture("ConsentingWaitQuote", consent(c, PhoneConsentSubphase.WAIT_QUOTE),
                TvHandoffStatus.Sending("Living Room TV"), deadline = 60_000L),
            fixture("ConsentingPromptAwaitAllow", consent(c, PhoneConsentSubphase.PROMPT, quoteValue = quote),
                TvHandoffStatus.Sending("Living Room TV"), deadline = 60_000L),
            fixture("ConsentingPromptWaitTv", consent(c, PhoneConsentSubphase.PROMPT, quoteValue = quote, local = true),
                TvHandoffStatus.Sending("Living Room TV"), deadline = 60_000L),
            fixture("ConsentingPersist", consent(c, PhoneConsentSubphase.PERSISTING, quoteValue = quote, local = true, tv = true),
                TvHandoffStatus.Sending("Living Room TV"), inFlight = mapOf("phone-1" to pending(PhoneInFlight.Persist)), deadline = 60_000L),
            fixture("SendingNewId", PhoneSending(o, PhoneSendStage.NEW_HANDOFF_ID, profileRef = ref),
                TvHandoffStatus.Sending("Living Room TV"), inFlight = mapOf("phone-1" to pending(PhoneInFlight.NewId(IdPurpose.HANDOFF_ID)))),
            fixture("SendingHandoff", PhoneSending(o, PhoneSendStage.SENDING_HANDOFF, "handoff-1", ref),
                TvHandoffStatus.Sending("Living Room TV"), inFlight = mapOf("phone-1" to pending(PhoneInFlight.SendHandoff("handoff-1")))),
            fixture("SendingWait", PhoneSending(o, PhoneSendStage.WAITING_STATUS, "handoff-1", ref, 100_000L),
                TvHandoffStatus.Sending("Living Room TV"), launch = 100_000L),
            fixture("Playing", PhonePlaying(o), TvHandoffStatus.Playing("Living Room TV")),
            fixture("CantPlayHold", PhoneCantPlay(o, HandoffFailure.DISCONNECTED, null, true, baseRequest),
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, null, true)),
            fixture("CantPlayNoHold", PhoneCantPlay(o, HandoffFailure.BUSY), TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY)),
            fixture("Cancelled", PhoneCancelled(o), TvHandoffStatus.Declined),
        )
    }

    private fun pTag(p: PhonePhase): String = when (p) {
        PhoneIdle -> "Idle"
        is PhoneCheckBinding -> "CheckBinding"
        is PhoneConsenting -> "Consenting:${p.subphase.name}"
        is PhoneSending -> "Sending:${p.stage.name}"
        is PhonePlaying -> "Playing"
        is PhoneCantPlay -> "CantPlay:${p.failure.name}:hold=${p.heldRequest != null}:can=${p.canPlayHere}"
        is PhoneCancelled -> "Cancelled"
    }
    private fun sTag(s: TvHandoffStatus): String = when (s) {
        TvHandoffStatus.Idle -> "Idle"
        is TvHandoffStatus.Sending -> "Sending"
        is TvHandoffStatus.Playing -> "Playing"
        TvHandoffStatus.Declined -> "Declined"
        is TvHandoffStatus.CantPlay -> "CantPlay:${s.failure.name}:can=${s.canPlayHere}"
    }
    private fun eTag(e: PhoneEffect): String = when (e) {
        is PhoneSafeLog -> "SafeLog"
        is PhoneNotice -> "Notice:${e.text}"
        is PhoneLookupBinding -> "Lookup"
        is PhoneNewId -> "NewId:${e.purpose.name}"
        is PhoneSendOffer -> "Offer"
        is PhoneSendDecision -> "Decision:${e.decision.approved}"
        is PhonePersistBinding -> "Persist"
        is PhoneSendHandoff -> "Handoff"
        is PhonePlayLocal -> "PlayLocal"
        is PhoneRevokeBinding -> "Revoke"
    }

    private val allEventNames = listOf(
        "SendValid", "SendEmpty", "SendDrops", "AllowCurrent", "AllowStaleOrigin", "AllowStaleOp",
        "CancelCurrent", "CancelStaleOp", "PlayHereCurrent", "PlayHereStale", "DismissCurrent",
        "QuoteValid", "QuoteBadOrigin", "QuoteWrongReq", "DecisionApproved", "DecisionDeclined",
        "DecisionWrongBinding", "DecisionBadOrigin", "StatusReceived", "StatusStarted", "StatusRejected",
        "StatusWrongId", "StatusBadOrigin", "DoneCurrent", "DoneWrongKind", "DoneLookupNone",
        "DonePersistFalse", "DoneIdWrongPurpose", "DoneStaleId", "DoneForeignOrigin",
        "FailedCurrent", "FailedForeignOrigin", "FailedStale", "ConsentDeadline", "ConsentDeadlineEarly",
        "LaunchDeadline", "LaunchDeadlineEarly", "EffectDeadlineCurrent", "EffectDeadlineEarly",
        "EffectDeadlineStale", "CtxSame", "ProfileLocked", "ProfileSwitch", "SessionClosed",
        "GrantLoss", "Selector", "Pause",
    )

    private fun eventsFor(f: Fixture): List<Pair<String, PhoneEvent>> {
        val c = f.state.ctx ?: ctx()
        val origin = c.origin()
        val badOrigin = origin.copy(sessionInstanceId = origin.sessionInstanceId + 9)
        val id = f.actorOpId
        val badId = id + 99
        val h = PhoneHandle(origin, id)
        val q = quote()
        val pendingId = f.pendingId ?: "missing"
        val bound = f.state.inFlight[pendingId]?.boundUntil ?: 11_000L
        val pendingDone: PhoneDone = when (val k = f.pendingKind) {
            PhoneInFlight.Lookup -> PhoneDone.Lookup(binding())
            is PhoneInFlight.NewId -> PhoneDone.Id(k.purpose, when (k.purpose) {
                IdPurpose.CONSENT_REQUEST_ID -> "req-new"
                IdPurpose.HANDOFF_ID -> "handoff-1"
                IdPurpose.BINDING_ID -> bindingId
            })
            PhoneInFlight.SendOffer -> PhoneDone.OfferSent(5_000L)
            PhoneInFlight.SendDecision -> PhoneDone.DecisionSent
            PhoneInFlight.Persist -> PhoneDone.PersistDone(true)
            is PhoneInFlight.SendHandoff -> PhoneDone.HandoffSent(k.handoffId, 5_000L)
            null -> PhoneDone.Lookup(null)
        }
        val wrongDone: PhoneDone = if (f.pendingKind is PhoneInFlight.Lookup) PhoneDone.Id(IdPurpose.CONSENT_REQUEST_ID, "x")
            else PhoneDone.Lookup(null)
        fun ev(name: String, event: PhoneEvent) = name to event
        val at = 20_000L
        val events = arrayListOf(
            ev("SendValid", PhoneSend(request("new-a"), "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = at)),
            ev("SendEmpty", PhoneSend(request("new-b", emptyList()), "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = at)),
            ev("SendDrops", PhoneSend(request("new-c", emptyList()), "Living Room TV", tvId, listOf(DroppedSource("s", 1)), origin = origin, actorOpId = 0L, at = at)),
            ev("AllowCurrent", PhoneAllow(h, at)),
            ev("AllowStaleOrigin", PhoneAllow(PhoneHandle(badOrigin, id), at)),
            ev("AllowStaleOp", PhoneAllow(PhoneHandle(origin, badId), at)),
            ev("CancelCurrent", PhoneCancel(h, at)),
            ev("CancelStaleOp", PhoneCancel(PhoneHandle(origin, badId), at)),
            ev("PlayHereCurrent", PhonePlayHere(h, at)),
            ev("PlayHereStale", PhonePlayHere(PhoneHandle(badOrigin, id), at)),
            ev("DismissCurrent", PhoneDismiss(origin, id, at)),
            ev("QuoteValid", PhoneWireQuote(origin, id, q, at)),
            ev("QuoteBadOrigin", PhoneWireQuote(badOrigin, id, q, at)),
            ev("QuoteWrongReq", PhoneWireQuote(origin, id, q.copy(requestId = "other"), at)),
            ev("DecisionApproved", PhoneWireDecision(origin, id, ProfileBindingDecision(requestId, true, bindingId), at)),
            ev("DecisionDeclined", PhoneWireDecision(origin, id, ProfileBindingDecision(requestId, false), at)),
            ev("DecisionWrongBinding", PhoneWireDecision(origin, id, ProfileBindingDecision(requestId, true, "2".repeat(32)), at)),
            ev("DecisionBadOrigin", PhoneWireDecision(badOrigin, id, ProfileBindingDecision(requestId, true, bindingId), at)),
            ev("StatusReceived", PhoneWireStatus(origin, id, HandoffStatus("handoff-1", HandoffState.RECEIVED), at)),
            ev("StatusStarted", PhoneWireStatus(origin, id, HandoffStatus("handoff-1", HandoffState.STARTED), at)),
            ev("StatusRejected", PhoneWireStatus(origin, id, HandoffStatus("handoff-1", HandoffState.REJECTED, HandoffReason.busy), at)),
            ev("StatusWrongId", PhoneWireStatus(origin, id, HandoffStatus("other", HandoffState.STARTED), at)),
            ev("StatusBadOrigin", PhoneWireStatus(badOrigin, id, HandoffStatus("handoff-1", HandoffState.STARTED), at)),
            ev("DoneCurrent", PhoneEffectDone(pendingId, origin, id, pendingDone, at)),
            ev("DoneWrongKind", PhoneEffectDone(pendingId, origin, id, wrongDone, at)),
            ev("DoneLookupNone", PhoneEffectDone(if (f.pendingKind is PhoneInFlight.Lookup) pendingId else "missing", origin, id, PhoneDone.Lookup(null), at)),
            ev("DonePersistFalse", PhoneEffectDone(if (f.pendingKind == PhoneInFlight.Persist) pendingId else "missing", origin, id, PhoneDone.PersistDone(false), at)),
            ev("DoneIdWrongPurpose", PhoneEffectDone(pendingId, origin, id, PhoneDone.Id(IdPurpose.BINDING_ID, "x"), at)),
            ev("DoneStaleId", PhoneEffectDone("stale", origin, id, pendingDone, at)),
            ev("DoneForeignOrigin", PhoneEffectDone(pendingId, badOrigin, id, pendingDone, at)),
            ev("FailedCurrent", PhoneEffectFailed(pendingId, origin, id, "IOException", at)),
            ev("FailedForeignOrigin", PhoneEffectFailed(pendingId, badOrigin, id, "IOException", at)),
            ev("FailedStale", PhoneEffectFailed("stale", origin, id, "IOException", at)),
            ev("ConsentDeadline", PhoneConsentDeadline(origin, id, (f.consentDeadline ?: 60_000L) + 1_000L)),
            ev("ConsentDeadlineEarly", PhoneConsentDeadline(origin, id, (f.consentDeadline ?: 61_000L) - 1L)),
            ev("LaunchDeadline", PhoneLaunchDeadline(origin, id, (f.launchDeadline ?: 100_000L) + 1_000L)),
            ev("LaunchDeadlineEarly", PhoneLaunchDeadline(origin, id, (f.launchDeadline ?: 101_000L) - 1L)),
            ev("EffectDeadlineCurrent", PhoneEffectDeadline(pendingId, origin, id, bound + 1L)),
            ev("EffectDeadlineEarly", PhoneEffectDeadline(pendingId, origin, id, bound - 1L)),
            ev("EffectDeadlineStale", PhoneEffectDeadline("stale", origin, id, bound + 1L)),
            ev("CtxSame", PhoneContextChanged(c, origin, at, id)),
            ev("ProfileLocked", PhoneContextChanged(c.copy(session = c.session.copy(localProfile = phoneProfile.copy(locked = true))), origin, at, id)),
            ev("ProfileSwitch", PhoneContextChanged(c.copy(session = c.session.copy(localProfile = ProfileSnapshot(3, "Other"))), origin, at, id)),
            ev("SessionClosed", PhoneSessionClosed(origin, id, at)),
            ev("GrantLoss", PhoneContextChanged(c.copy(session = c.session.copy(playGranted = false)), origin, at, id)),
            ev("Selector", PhoneContextChanged(c.copy(session = c.session.copy(eligibleLocalHost = false)), origin, at, id)),
            ev("Pause", PhoneContextChanged(c.copy(session = c.session.copy(localAuthorized = false)), origin, at, id)),
        )
        assertEquals(allEventNames.toSet(), events.map { it.first }.toSet())
        return events
    }

    private data class Exp(val phase: String? = null, val status: String? = null, val effects: List<String> = emptyList())
    private val expected = HashMap<String, Exp>()
    private val fixtures = buildFixtures()
    private fun exp(state: String, event: String, phase: String? = null, status: String? = null, vararg effects: String) {
        expected["$state|$event"] = Exp(phase, status, effects.toList())
    }

    private fun buildExpected() {
        val all = fixtures.map { it.name }
        for (s in all) for (e in allEventNames) expected["$s|$e"] = Exp(null, null, listOf("SafeLog"))
        // CtxSame never logs a drop.
        for (s in all) exp(s, "CtxSame")
        // Send paths.
        val terminal = listOf("Idle", "Playing", "CantPlayHold", "CantPlayNoHold", "Cancelled")
        val active = listOf("CheckBinding", "ConsentingNewId", "ConsentingSendOffer", "ConsentingWaitQuote",
            "ConsentingPromptAwaitAllow", "ConsentingPromptWaitTv", "ConsentingPersist", "SendingNewId",
            "SendingHandoff", "SendingWait")
        for (s in terminal) {
            exp(s, "SendValid", "CheckBinding", "Sending", "Lookup")
            exp(s, "SendEmpty", "CantPlay:NO_LINKS:hold=false:can=false", "CantPlay:NO_LINKS:can=false")
            exp(s, "SendDrops", "CantPlay:REQUIRES_PHONE:hold=false:can=false", "CantPlay:REQUIRES_PHONE:can=false")
        }
        for (s in active) for (e in listOf("SendValid", "SendEmpty", "SendDrops")) exp(s, e, null, null, "Notice:${HandoffText.ALREADY_SENDING}")
        // Consent behavior.
        val consentStates = fixtures.filter { it.state.phase is PhoneConsenting }.map { it.name }
        for (s in consentStates) {
            val p = fixtures.first { it.name == s }.state.phase as PhoneConsenting
            val reqId = p.requestId
            val cancelEff = if (reqId != null) arrayOf("Decision:false") else emptyArray()
            exp(s, "CancelCurrent", "Cancelled", "Declined", *cancelEff)
            if (p.subphase == PhoneConsentSubphase.PROMPT) {
                if (!p.localApproved) exp(s, "AllowCurrent", null, "Sending", "Decision:true")
                exp(s, "DecisionDeclined", "Cancelled", "Declined", "Decision:false")
            }
        }
        exp("ConsentingSendOffer", "QuoteValid", "Consenting:PROMPT", "Sending")
        exp("ConsentingWaitQuote", "QuoteValid", "Consenting:PROMPT", "Sending")
        exp("ConsentingPromptWaitTv", "DecisionApproved", "Consenting:PERSISTING", "Sending", "Persist")
        exp("ConsentingPromptAwaitAllow", "DecisionApproved")
        // Sending statuses.
        for (s in listOf("SendingHandoff", "SendingWait")) {
            exp(s, "StatusReceived")
            exp(s, "StatusStarted", "Playing", "Playing")
            exp(s, "StatusRejected", "CantPlay:BUSY:hold=true:can=false".replace("hold=true:can=false", "hold=false:can=false"), "CantPlay:BUSY:can=false")
        }
        // Done paths.
        exp("CheckBinding", "DoneCurrent", "Sending:NEW_HANDOFF_ID", "Sending", "NewId:HANDOFF_ID")
        exp("ConsentingNewId", "DoneCurrent", "Consenting:SENDING_OFFER", "Sending", "Offer")
        exp("ConsentingSendOffer", "DoneCurrent", "Consenting:WAIT_QUOTE", "Sending")
        exp("ConsentingPersist", "DoneCurrent", "Sending:NEW_HANDOFF_ID", "Sending", "NewId:HANDOFF_ID")
        exp("SendingNewId", "DoneCurrent", "Sending:SENDING_HANDOFF", "Sending", "Handoff")
        exp("SendingHandoff", "DoneCurrent", "Sending:WAITING_STATUS", "Sending")
        exp("CheckBinding", "DoneLookupNone", "Consenting:NEW_REQUEST_ID", "Sending", "NewId:CONSENT_REQUEST_ID")
        exp("ConsentingPersist", "DonePersistFalse", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false", "Decision:false")
        // Active failure / deadline current.
        val pendingFixtures = fixtures.filter { it.pendingId != null }
        for (f in pendingFixtures) {
            if (f.name == "SendingHandoff") {
                exp(f.name, "FailedCurrent", "CantPlay:DISCONNECTED:hold=true:can=true", "CantPlay:DISCONNECTED:can=true")
                exp(f.name, "EffectDeadlineCurrent", "CantPlay:DISCONNECTED:hold=true:can=true", "CantPlay:DISCONNECTED:can=true")
            } else {
                exp(f.name, "FailedCurrent", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
                exp(f.name, "EffectDeadlineCurrent", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
            }
        }
        // Consenting deadlines.
        for (s in listOf("ConsentingWaitQuote", "ConsentingPromptAwaitAllow", "ConsentingPromptWaitTv", "ConsentingPersist")) {
            exp(s, "ConsentDeadline", "CantPlay:CONSENT_TIMEOUT:hold=false:can=false", "CantPlay:CONSENT_TIMEOUT:can=false", "Decision:false")
        }
        exp("SendingWait", "LaunchDeadline", "CantPlay:TIMEOUT:hold=false:can=false", "CantPlay:TIMEOUT:can=false")
        // Dismiss/play here.
        for (s in listOf("Playing", "CantPlayHold", "CantPlayNoHold", "Cancelled")) exp(s, "DismissCurrent", "Idle", "Idle")
        exp("CantPlayHold", "PlayHereCurrent", "Idle", "Idle", "PlayLocal")
        // Context changes.
        for (s in all) exp(s, "CtxSame")
        for (s in active) {
            val reqId = (fixtures.first { it.name == s }.state.phase as? PhoneConsenting)?.requestId
            val decline = if (reqId != null) "Decision:false" else null
            val lockedEff = if (decline != null) arrayOf("Decision:false", "Revoke") else arrayOf("Revoke")
            val switchEff = if (decline != null) arrayOf("Decision:false", "Revoke") else arrayOf("Revoke")
            exp(s, "ProfileLocked", "CantPlay:PHONE_PROFILE_LOCKED:hold=false:can=false", "CantPlay:PHONE_PROFILE_LOCKED:can=false", *lockedEff)
            exp(s, "ProfileSwitch", "CantPlay:PROFILE_MISMATCH:hold=false:can=false", "CantPlay:PROFILE_MISMATCH:can=false", *switchEff)
            val disEff = if (decline != null) arrayOf("Decision:false") else emptyArray()
            exp(s, "SessionClosed", "CantPlay:DISCONNECTED:hold=true:can=true", "CantPlay:DISCONNECTED:can=true", *disEff)
            exp(s, "GrantLoss", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
            exp(s, "Selector", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
            exp(s, "Pause", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
        }
        exp("Idle", "ProfileLocked", "Idle", "Idle", "Revoke")
        exp("Idle", "ProfileSwitch", "Idle", "Idle", "Revoke")
        exp("Idle", "SessionClosed", "Idle", "Idle")
        exp("Idle", "GrantLoss"); exp("Idle", "Selector"); exp("Idle", "Pause")
        for (s in listOf("Playing", "Cancelled")) {
            exp(s, "ProfileLocked", "Idle", "Idle", "Revoke")
            exp(s, "ProfileSwitch", "Idle", "Idle", "Revoke")
            exp(s, "SessionClosed", "Idle", "Idle")
            exp(s, "GrantLoss", "Idle", "Idle")
            exp(s, "Selector", "Idle", "Idle")
            exp(s, "Pause", "Idle", "Idle")
        }
        for (s in listOf("CantPlayHold", "CantPlayNoHold")) {
            exp(s, "ProfileLocked", "CantPlay:PHONE_PROFILE_LOCKED:hold=false:can=false", "CantPlay:PHONE_PROFILE_LOCKED:can=false", "Revoke")
            exp(s, "ProfileSwitch", "CantPlay:PROFILE_MISMATCH:hold=false:can=false", "CantPlay:PROFILE_MISMATCH:can=false", "Revoke")
            exp(s, "SessionClosed", if (s == "CantPlayHold") "CantPlay:DISCONNECTED:hold=true:can=true" else "CantPlay:DISCONNECTED:hold=false:can=true",
                "CantPlay:DISCONNECTED:can=true")
            exp(s, "GrantLoss", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
            exp(s, "Selector", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
            exp(s, "Pause", "CantPlay:NOT_READY:hold=false:can=false", "CantPlay:NOT_READY:can=false")
        }
    }

    @Test
    fun matrix_explicit_expected_state_event_data_matches_all_pairs() {
        buildExpected()
        val names = fixtures.map { it.name }
        val covered = names.flatMap { s -> allEventNames.map { e -> "$s|$e" } }.toSet()
        assertEquals("missing expected cells", covered, expected.keys)
        for (f in fixtures) {
            val events = eventsFor(f)
            for ((name, event) in events) {
                val e = expected["${f.name}|$name"] ?: error("missing cell ${f.name}|$name")
                val r = PhoneHandoffReducer.reduce(f.state, event)
                val actualPhase = pTag(r.state.phase)
                val actualStatus = sTag(r.state.status)
                val actualEffects = r.effects.map(::eTag)
                if (e.phase == null) assertEquals("${f.name}|$name phase", pTag(f.state.phase), actualPhase)
                else assertEquals("${f.name}|$name phase", e.phase, actualPhase)
                if (e.status == null) assertEquals("${f.name}|$name status", sTag(f.state.status), actualStatus)
                else assertEquals("${f.name}|$name status", e.status, actualStatus)
                assertEquals("${f.name}|$name effects", e.effects, actualEffects)
                // Invariant checks supplement explicit cells.
                assertEquals("unique effect ids ${f.name}|$name", r.effects.map { it.effectId }.distinct().size, r.effects.size)
                assertTrue("bounds ${f.name}|$name", r.effects.all { it.boundUntil >= it.at })
                assertTrue("seq ${f.name}|$name", r.state.effectSeq >= f.state.effectSeq)
            }
        }
    }

    @Test
    fun request_identity_preserved_in_held_play_here_offer() {
        val hold = fixtures.first { it.name == "CantPlayHold" }.state.phase as PhoneCantPlay
        assertSame(baseRequest, hold.heldRequest)
        val c = ctx(); val origin = c.origin()
        val closed = PhoneHandoffReducer.reduce(fixtures.first { it.name == "CantPlayHold" }.state,
            PhoneSessionClosed(origin, 1L, 20_000L))
        val after = closed.state.phase as PhoneCantPlay
        assertSame("held request must preserve captured original instance", baseRequest, after.heldRequest)
        assertTrue(closed.effects.none { it is PhonePlayLocal })
    }

    @Test
    fun early_quote_before_offer_sent_advances_and_late_offer_done_never_resets_deadline() {
        val f = fixtures.first { it.name == "ConsentingSendOffer" }
        val origin = ctx().origin()
        val early = PhoneHandoffReducer.reduce(f.state, PhoneWireQuote(origin, 1L, quote(), 2_000L))
        val consent = early.state.phase as PhoneConsenting
        assertEquals(PhoneConsentSubphase.PROMPT, consent.subphase)
        assertEquals(quote(), consent.quote)
        assertEquals(62_000L, consent.consentDeadlineMs)
        assertTrue(early.state.inFlight.isEmpty())
        val late = PhoneHandoffReducer.reduce(early.state, PhoneEffectDone("phone-1", origin, 1L, PhoneDone.OfferSent(5_000L), 5_000L))
        assertEquals(early.state.phase, late.state.phase)
        assertEquals(62_000L, (late.state.phase as PhoneConsenting).consentDeadlineMs)
        assertEquals(listOf("SafeLog"), late.effects.map(::eTag))
    }

    @Test
    fun profile_switch_locked_or_unlocked_ends_consent_and_late_persist_cannot_ack_send_launch() {
        for (locked in listOf(true, false)) {
            val f = fixtures.first { it.name == "ConsentingPersist" }
            val c = ctx()
            val newCtx = c.copy(session = c.session.copy(
                localProfile = if (locked) phoneProfile.copy(locked = true) else ProfileSnapshot(3, "Other"),
            ))
            val changed = PhoneHandoffReducer.reduce(f.state, PhoneContextChanged(newCtx, c.origin(), 20_000L))
            val cp = changed.state.phase as PhoneCantPlay
            assertEquals(if (locked) HandoffFailure.PHONE_PROFILE_LOCKED else HandoffFailure.PROFILE_MISMATCH, cp.failure)
            assertTrue(changed.state.inFlight.isEmpty())
            assertTrue(changed.effects.any { it is PhoneRevokeBinding })
            assertTrue(changed.effects.none { it is PhoneSendHandoff })
            val late = PhoneHandoffReducer.reduce(changed.state,
                PhoneEffectDone("phone-1", c.origin(), 1L, PhoneDone.PersistDone(true), 20_001L))
            assertEquals(changed.state.phase, late.state.phase)
            assertEquals(listOf("SafeLog"), late.effects.map(::eTag))
            assertTrue(late.effects.none { it is PhoneSendHandoff || it is PhoneSendDecision })
            val next = PhoneHandoffReducer.reduce(changed.state,
                PhoneSend(request("next-op"), "Living Room TV", tvId, origin = c.origin(), actorOpId = 0L, at = 20_002L))
            if (locked) {
                assertEquals(HandoffFailure.PHONE_PROFILE_LOCKED, (next.state.phase as PhoneCantPlay).failure)
            } else {
                val cb = next.state.phase as PhoneCheckBinding
                assertTrue(cb.op.actorOpId != 1L)
                assertEquals(TvHandoffStatus.Sending("Living Room TV"), next.state.status)
                assertEquals(listOf("Lookup"), next.effects.map(::eTag))
            }
        }
    }

    @Test
    fun new_send_publishes_new_operation_sending_immediately_and_busy_preserves_first() {
        val playing = fixtures.first { it.name == "Playing" }.state
        val c = ctx(); val origin = c.origin()
        val sent = PhoneHandoffReducer.reduce(playing,
            PhoneSend(request("new-op"), "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = 100L))
        val cb = sent.state.phase as PhoneCheckBinding
        assertEquals("new-op", cb.op.uiOperationId)
        assertTrue(cb.op.actorOpId > 0L)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), sent.state.status)
        assertEquals(listOf("Lookup"), sent.effects.map(::eTag))
        // Busy second send preserves active op/prompt/deadline/in-flight, notice only.
        val active = fixtures.first { it.name == "ConsentingPromptAwaitAllow" }.state
        val busy = PhoneHandoffReducer.reduce(active,
            PhoneSend(request("second"), "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = 100L))
        assertEquals(active.phase, busy.state.phase)
        assertEquals(active.status, busy.state.status)
        assertEquals(active.ctx, busy.state.ctx)
        assertEquals(active.inFlight, busy.state.inFlight)
        assertEquals(active.nextOperationId, busy.state.nextOperationId)
        assertEquals(listOf("Notice:${HandoffText.ALREADY_SENDING}"), busy.effects.map(::eTag))
    }

    @Test
    fun deadlines_are_absolute_bounded_and_early_ignored_no_reset() {
        val f = fixtures.first { it.name == "ConsentingWaitQuote" }
        val origin = ctx().origin()
        val early = PhoneHandoffReducer.reduce(f.state, PhoneConsentDeadline(origin, 1L, 59_999L))
        assertEquals(f.state.phase, early.state.phase)
        assertEquals(60_000L, (early.state.phase as PhoneConsenting).consentDeadlineMs)
        assertEquals(listOf("SafeLog"), early.effects.map(::eTag))
        val expiry = PhoneHandoffReducer.reduce(f.state, PhoneConsentDeadline(origin, 1L, 60_000L))
        assertEquals(HandoffFailure.CONSENT_TIMEOUT, (expiry.state.phase as PhoneCantPlay).failure)
        val send = fixtures.first { it.name == "SendingHandoff" }.state
        val effEarly = PhoneHandoffReducer.reduce(send, PhoneEffectDeadline("phone-1", origin, 1L, 10_999L))
        assertEquals(send.phase, effEarly.state.phase)
        assertEquals(listOf("SafeLog"), effEarly.effects.map(::eTag))
        val effLate = PhoneHandoffReducer.reduce(send, PhoneEffectDeadline("phone-1", origin, 1L, 11_000L))
        assertEquals(HandoffFailure.DISCONNECTED, (effLate.state.phase as PhoneCantPlay).failure)
        // Stale id / epoch / foreign failure cannot terminate current op.
        for (bad in listOf(
            PhoneEffectDeadline("stale", origin, 1L, 99_000L),
            PhoneEffectFailed("phone-1", origin.copy(sessionInstanceId = 9L), 1L, "E", 20_000L),
            PhoneEffectFailed("phone-1", origin, 99L, "E", 20_000L),
        )) {
            val r = PhoneHandoffReducer.reduce(send, bad)
            assertEquals(send.phase, r.state.phase)
            assertEquals(listOf("SafeLog"), r.effects.map(::eTag))
        }
    }

    @Test
    fun explicit_play_here_requires_bound_handle_hold_and_fresh_local_profile() {
        val c = ctx(); val origin = c.origin()
        val hold = fixtures.first { it.name == "CantPlayHold" }.state
        val dead = PhoneHandoffReducer.reduce(hold, PhonePlayHere(PhoneHandle(origin, 99L), 1_000L))
        assertEquals(hold.phase, dead.state.phase)
        assertEquals(listOf("SafeLog"), dead.effects.map(::eTag))
        val played = PhoneHandoffReducer.reduce(hold, PhonePlayHere(PhoneHandle(origin, 1L), 1_000L))
        assertTrue(played.state.phase is PhoneIdle)
        assertEquals(listOf("PlayLocal"), played.effects.map(::eTag))
        val lockedCtx = c.copy(session = c.session.copy(localProfile = phoneProfile.copy(locked = true)))
        val locked = PhoneHandoffReducer.reduce(hold.copy(ctx = lockedCtx), PhonePlayHere(PhoneHandle(origin, 1L), 1_000L))
        assertEquals(HandoffFailure.PHONE_PROFILE_LOCKED, (locked.state.phase as PhoneCantPlay).failure)
        assertTrue(locked.effects.none { it is PhonePlayLocal })
    }

    @Test
    fun repeated_wire_ids_across_new_operation_epoch_cannot_target_new_op() {
        val playing = fixtures.first { it.name == "Playing" }.state
        val origin = ctx().origin()
        val sent = PhoneHandoffReducer.reduce(playing,
            PhoneSend(request("op-1"), "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = 100L))
        val newOp = (sent.state.phase as PhoneCheckBinding).op
        assertTrue(newOp.actorOpId != 1L)
        val staleData = PhoneEffectFailed("phone-1", origin, 1L, "E", 101L)
        val r = PhoneHandoffReducer.reduce(sent.state, staleData)
        assertEquals(sent.state.phase, r.state.phase)
        assertEquals(listOf("SafeLog"), r.effects.map(::eTag))
        val staleHandle = PhoneAllow(PhoneHandle(origin, 1L), 101L)
        val r2 = PhoneHandoffReducer.reduce(sent.state, staleHandle)
        assertEquals(sent.state.phase, r2.state.phase)
        assertEquals(listOf("SafeLog"), r2.effects.map(::eTag))
        assertNotNull(newOp.actorOpId)
        assertFalse(r.state.inFlight.isEmpty())
    }
}
