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
import org.junit.Assert.assertNull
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
        peer: String = tvId,
    ) = PhoneReducerContext(
        ProfileBindingSessionContext(
            authenticatedPeerId = peer, localDeviceId = phoneId, sessionToken = "token-1",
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
        PhoneReducerOperation(actorId, req.operationId, c.session.authenticatedPeerId, "Living Room TV", req, c.origin(), phoneProfile, drops)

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
        val ref = ProfileBindingRef(2, 4, bindingId)
        return listOf(
            fixture("Idle", PhoneIdle, TvHandoffStatus.Idle, actorOpId = 0L),
            fixture("CheckBinding", PhoneCheckBinding(o, "phone-1"), TvHandoffStatus.Sending("Living Room TV"),
                inFlight = mapOf("phone-1" to pending(PhoneInFlight.Lookup))),
            fixture("ConsentingNewId", consent(c, PhoneConsentSubphase.NEW_REQUEST_ID, requestIdValue = null, deadline = null),
                TvHandoffStatus.Sending("Living Room TV"), inFlight = mapOf("phone-1" to pending(PhoneInFlight.NewId(IdPurpose.CONSENT_REQUEST_ID)))),
            fixture("ConsentingSendOffer", consent(c, PhoneConsentSubphase.SENDING_OFFER, deadline = 61_000L)
                .copy(offerIssuedAtMs = 1_000L), TvHandoffStatus.Sending("Living Room TV"),
                inFlight = mapOf("phone-1" to pending(PhoneInFlight.SendOffer)), deadline = 61_000L),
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
        is PhoneConnecting -> "Connecting"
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
        is PhoneConnectAttempt -> "ConnectAttempt"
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

    private val fixtures = buildFixtures()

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
        assertEquals(61_000L, consent.consentDeadlineMs)
        assertTrue(early.state.inFlight.isEmpty())
        val late = PhoneHandoffReducer.reduce(early.state, PhoneEffectDone("phone-1", origin, 1L, PhoneDone.OfferSent(5_000L), 5_000L))
        assertEquals(early.state.phase, late.state.phase)
        assertEquals(61_000L, (late.state.phase as PhoneConsenting).consentDeadlineMs)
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
    @Test
    fun consent_deadline_starts_at_first_offer_issue_and_early_quote_preserves_it() {
        val f = fixtures.first { it.name == "ConsentingNewId" }
        val c = f.state.ctx!!
        val origin = c.origin()
        val issued = PhoneHandoffReducer.reduce(
            f.state,
            PhoneEffectDone("phone-1", origin, 1L, PhoneDone.Id(IdPurpose.CONSENT_REQUEST_ID, "req-new"), 1_000L),
        )
        val offer = issued.effects.single() as PhoneSendOffer
        val cons = issued.state.phase as PhoneConsenting
        assertEquals(PhoneConsentSubphase.SENDING_OFFER, cons.subphase)
        assertEquals("req-new", cons.requestId)
        assertEquals(1_000L, cons.offerIssuedAtMs)
        assertNull(cons.offerSentAtMs)
        assertEquals(61_000L, cons.consentDeadlineMs)
        assertEquals(11_000L, offer.boundUntil)
        val quoteAt1200 = PhoneWireQuote(origin, 1L, quote().copy(requestId = "req-new"), 1_200L)
        val early = PhoneHandoffReducer.reduce(issued.state, quoteAt1200)
        val earlyCons = early.state.phase as PhoneConsenting
        assertEquals(PhoneConsentSubphase.PROMPT, earlyCons.subphase)
        assertEquals(1_000L, earlyCons.offerIssuedAtMs)
        assertNull(earlyCons.offerSentAtMs)
        assertEquals(61_000L, earlyCons.consentDeadlineMs)
        assertTrue(early.effects.isEmpty())
        assertTrue(early.state.inFlight.isEmpty())
        val lateDone = PhoneHandoffReducer.reduce(
            early.state,
            PhoneEffectDone(offer.effectId, origin, 1L, PhoneDone.OfferSent(1_500L), 1_500L),
        )
        assertEquals(earlyCons, lateDone.state.phase)
        assertEquals(listOf("SafeLog"), lateDone.effects.map(::eTag))
        // Normal order: actual sent event records sentAt but never resets the issued deadline.
        val sent = PhoneHandoffReducer.reduce(
            issued.state,
            PhoneEffectDone(offer.effectId, origin, 1L, PhoneDone.OfferSent(1_500L), 1_500L),
        )
        val sentCons = sent.state.phase as PhoneConsenting
        assertEquals(PhoneConsentSubphase.WAIT_QUOTE, sentCons.subphase)
        assertEquals(1_000L, sentCons.offerIssuedAtMs)
        assertEquals(1_500L, sentCons.offerSentAtMs)
        assertEquals(61_000L, sentCons.consentDeadlineMs)
        val lateDup = PhoneHandoffReducer.reduce(
            sent.state,
            PhoneEffectDone(offer.effectId, origin, 1L, PhoneDone.OfferSent(5_000L), 5_000L),
        )
        assertEquals(sentCons, lateDup.state.phase)
        assertEquals(listOf("SafeLog"), lateDup.effects.map(::eTag))
    }

    private fun pstate(
        c: PhoneReducerContext = ctx(), phase: PhonePhase = PhoneIdle,
        status: TvHandoffStatus = TvHandoffStatus.Idle,
        inFlight: Map<String, PendingEffect<PhoneInFlight>> = emptyMap(),
        seq: Long = 50L, nextOp: Long = 10L,
    ) = PhoneActorState(c, phase, status, inFlight, seq, nextOp)

    private fun assertBoundEffect(e: PhoneRevokeBinding, peer: String, at: Long, c: PhoneReducerContext, opId: Long) {
        assertEquals(c.origin(), e.origin)
        assertEquals(opId, e.actorOpId)
        assertEquals(peer, e.peerId)
        assertEquals(at, e.at)
        assertEquals(at + ACTOR_EFFECT_BOUND_MS, e.boundUntil)
    }

    @Test
    fun rule01_idle_send_mints_local_op_immediate_sending_and_exact_lookup() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin()
        val initial = pstate(c, PhoneIdle, TvHandoffStatus.Idle, seq = 50L, nextOp = 6L)
        val r = PhoneHandoffReducer.reduce(initial, PhoneSend(rq, "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = 100L))
        val cb = r.state.phase as PhoneCheckBinding
        assertEquals(7L, cb.op.actorOpId)
        assertEquals("op-R", cb.op.uiOperationId)
        assertEquals(tvId, cb.op.peerId)
        assertEquals("Living Room TV", cb.op.tvName)
        assertSame(rq, cb.op.request)
        assertEquals(origin, cb.op.origin)
        assertEquals(phoneProfile, cb.op.phoneProfile)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), r.state.status)
        assertEquals(listOf(PhoneLookupBinding("phone-51", origin, 7L, tvId, 100L, 10_100L)), r.effects)
        assertEquals(mapOf("phone-51" to pending(PhoneInFlight.Lookup, 10_100L)), r.state.inFlight)
        assertTrue(r.effects.none { it is PhoneSendOffer || it is PhoneSendHandoff })
    }

    @Test
    fun rule02_second_active_send_emits_exact_notice_and_preserves_first() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val pending = mapOf("e-pending" to pending(PhoneInFlight.Persist, 20_000L))
        val before = pstate(c, PhoneConsenting(
            op7, PhoneConsentSubphase.PROMPT, "req-R", quote().copy(requestId = "req-R"),
            localApproved = true, consentDeadlineMs = 61_000L,
            phoneDecision = ProfileBindingDecision("req-R", true, bindingId),
        ), TvHandoffStatus.Sending("Living Room TV"), pending, seq = 50L, nextOp = 10L)
        val r = PhoneHandoffReducer.reduce(before,
            PhoneSend(request("op-R2"), "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = 200L))
        assertEquals(before.phase, r.state.phase)
        assertEquals(before.status, r.state.status)
        assertEquals(before.ctx, r.state.ctx)
        assertEquals(before.inFlight, r.state.inFlight)
        assertEquals(before.nextOperationId, r.state.nextOperationId)
        assertEquals(before.effectSeq + 1L, r.state.effectSeq)
        assertEquals(listOf(PhoneNotice("phone-51", origin, 7L, HandoffText.ALREADY_SENDING, 200L, 200L)), r.effects)
    }

    @Test
    fun rule03_foreign_callbacks_and_timers_only_safe_log_fixed_op() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val foreignOrigin = origin.copy(sessionInstanceId = 2L)
        val before = pstate(c, PhoneSending(op7, PhoneSendStage.SENDING_HANDOFF, "handoff-1",
            ProfileBindingRef(2, 4, bindingId)), TvHandoffStatus.Sending("Living Room TV"),
            mapOf("e-pending" to pending(PhoneInFlight.SendHandoff("handoff-1"), 11_000L)), seq = 50L, nextOp = 10L)
        val events = listOf(
            "foreign origin quote" to PhoneWireQuote(foreignOrigin, 7L, quote(), 20_000L),
            "foreign op decision" to PhoneWireDecision(origin, 8L, ProfileBindingDecision(requestId, true, bindingId), 20_000L),
            "foreign done" to PhoneEffectDone("e-pending", origin, 8L, PhoneDone.HandoffSent("handoff-1", 10L), 20_000L),
            "foreign failed" to PhoneEffectFailed("e-pending", foreignOrigin, 7L, "E", 20_000L),
            "foreign timer" to PhoneLaunchDeadline(origin, 8L, 20_000L),
            "foreign close" to PhoneSessionClosed(foreignOrigin, 7L, 20_000L),
        )
        for ((label, ev) in events) {
            val r = PhoneHandoffReducer.reduce(before, ev)
            assertEquals(label, before.copy(effectSeq = before.effectSeq + 1L), r.state)
            assertEquals(label, listOf(PhoneSafeLog("phone-51", origin, 7L, "drop", "Dropped", 20_000L, 20_000L)), r.effects)
        }
    }

    @Test
    fun rule04_early_quote_preserves_offer_issued_deadline_and_late_offer_done_noops() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val newId = pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.NEW_REQUEST_ID, null),
            TvHandoffStatus.Sending("Living Room TV"),
            mapOf("phone-1" to pending(PhoneInFlight.NewId(IdPurpose.CONSENT_REQUEST_ID), 11_000L)), seq = 50L, nextOp = 10L)
        val issued = PhoneHandoffReducer.reduce(newId,
            PhoneEffectDone("phone-1", origin, 7L, PhoneDone.Id(IdPurpose.CONSENT_REQUEST_ID, "req-R"), 1_000L))
        val offer = issued.effects.single() as PhoneSendOffer
        assertEquals(11_000L, offer.boundUntil)
        assertEquals(61_000L, (issued.state.phase as PhoneConsenting).consentDeadlineMs)
        assertEquals(1_000L, (issued.state.phase as PhoneConsenting).offerIssuedAtMs)
        val q = quote().copy(requestId = "req-R", phoneName = "Pixel 9")
        val early = PhoneHandoffReducer.reduce(issued.state, PhoneWireQuote(origin, 7L, q, 2_000L))
        val cons = early.state.phase as PhoneConsenting
        assertEquals(PhoneConsentSubphase.PROMPT, cons.subphase)
        assertEquals(q, cons.quote)
        assertEquals(bindingId, cons.quote?.bindingId)
        assertEquals(61_000L, cons.consentDeadlineMs)
        assertEquals(1_000L, cons.offerIssuedAtMs)
        assertTrue(early.state.inFlight.isEmpty())
        assertTrue(early.effects.none { it is PhonePersistBinding })
        val late = PhoneHandoffReducer.reduce(early.state,
            PhoneEffectDone(offer.effectId, origin, 7L, PhoneDone.OfferSent(5_000L), 5_000L))
        assertEquals(cons, late.state.phase)
        assertEquals(61_000L, (late.state.phase as PhoneConsenting).consentDeadlineMs)
        assertEquals("SafeLog", eTag(late.effects.single()))
    }

    @Test
    fun rule05_normal_offer_sent_deadline_absolute_early_timer_noop_expiry_once() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val issued = pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.SENDING_OFFER, "req-R",
            consentDeadlineMs = 61_000L, offerIssuedAtMs = 1_000L, offerSentAtMs = null),
            TvHandoffStatus.Sending("Living Room TV"), mapOf("e-offer" to pending(PhoneInFlight.SendOffer, 11_000L)))
        val ordered = PhoneHandoffReducer.reduce(issued,
            PhoneEffectDone("e-offer", origin, 7L, PhoneDone.OfferSent(1_000L), 1_500L))
        val wait = ordered.state.phase as PhoneConsenting
        assertEquals(PhoneConsentSubphase.WAIT_QUOTE, wait.subphase)
        assertEquals(61_000L, wait.consentDeadlineMs)
        assertEquals(1_000L, wait.offerSentAtMs)
        val q = quote().copy(requestId = "req-R")
        val quoted = PhoneHandoffReducer.reduce(ordered.state, PhoneWireQuote(origin, 7L, q, 5_000L))
        assertEquals(61_000L, (quoted.state.phase as PhoneConsenting).consentDeadlineMs)
        val tapped = PhoneHandoffReducer.reduce(quoted.state, PhoneAllow(PhoneHandle(origin, 7L), 5_500L))
        assertEquals(61_000L, (tapped.state.phase as PhoneConsenting).consentDeadlineMs)
        assertEquals(1, tapped.effects.count { it is PhoneSendDecision && it.decision.approved })
        val dup = PhoneHandoffReducer.reduce(tapped.state,
            PhoneEffectDone("e-offer", origin, 7L, PhoneDone.OfferSent(9_000L), 9_000L))
        assertEquals(61_000L, (dup.state.phase as PhoneConsenting).consentDeadlineMs)
        val early = PhoneHandoffReducer.reduce(quoted.state, PhoneConsentDeadline(origin, 7L, 60_999L))
        assertEquals(quoted.state.phase, early.state.phase)
        assertEquals(60_999L, early.effects.single().at)
        assertEquals("SafeLog", eTag(early.effects.single()))
        val expired = PhoneHandoffReducer.reduce(quoted.state, PhoneConsentDeadline(origin, 7L, 61_000L))
        val cp = expired.state.phase as PhoneCantPlay
        assertEquals(HandoffFailure.CONSENT_TIMEOUT, cp.failure)
        assertTrue(expired.state.inFlight.isEmpty())
        assertEquals(TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.CONSENT_TIMEOUT), expired.state.status)
        val decision = expired.effects.single() as PhoneSendDecision
        assertEquals(ProfileBindingDecision("req-R", false), decision.decision)
        assertEquals(61_000L, decision.at)
        assertEquals(71_000L, decision.boundUntil)
    }

    @Test
    fun rule06_phone_approvals_either_order_single_decision_single_persist_after_both() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val q = quote().copy(requestId = "req-R")
        val base = pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.PROMPT, "req-R", q, consentDeadlineMs = 61_000L),
            TvHandoffStatus.Sending("Living Room TV"), emptyMap(), seq = 50L, nextOp = 10L)
        val handle = PhoneHandle(origin, 7L)
        val allow = PhoneHandoffReducer.reduce(base, PhoneAllow(handle, 1_000L))
        val decision = allow.effects.single() as PhoneSendDecision
        assertEquals(PhoneSendDecision("phone-51", origin, 7L,
            ProfileBindingDecision("req-R", true, bindingId), 1_000L, 11_000L), decision)
        assertTrue(allow.state.phase is PhoneConsenting)
        assertTrue(allow.effects.none { it is PhonePersistBinding })
        val tvDec = ProfileBindingDecision("req-R", true, bindingId)
        val persisted = PhoneHandoffReducer.reduce(allow.state, PhoneWireDecision(origin, 7L, tvDec, 1_100L))
        val persist = persisted.effects.single() as PhonePersistBinding
        assertEquals(PhonePersistBinding("phone-52", origin, 7L, "req-R", bindingId,
            phoneProfile, tvProfile,
            ProfileBindingDecision("req-R", true, bindingId), tvDec, 1_100L, 11_100L), persist)
        assertTrue(persisted.state.phase is PhoneConsenting)
        assertEquals(PhoneConsentSubphase.PERSISTING, (persisted.state.phase as PhoneConsenting).subphase)
        val dup = PhoneHandoffReducer.reduce(persisted.state, PhoneWireDecision(origin, 7L, tvDec, 1_200L))
        assertTrue(dup.effects.single() is PhoneSafeLog)
        val dupAllow = PhoneHandoffReducer.reduce(persisted.state, PhoneAllow(handle, 1_201L))
        assertTrue(dupAllow.effects.single() is PhoneSafeLog)
        assertTrue(dupAllow.effects.none { it is PhonePersistBinding || it is PhoneSendDecision || it is PhoneSendHandoff })
        // Reverse: TV decision first -> no persist until Allow.
        val tvFirst = PhoneHandoffReducer.reduce(base, PhoneWireDecision(origin, 7L, tvDec, 1_000L))
        assertTrue(tvFirst.effects.isEmpty())
        assertEquals(PhoneConsentSubphase.PROMPT, (tvFirst.state.phase as PhoneConsenting).subphase)
        val both = PhoneHandoffReducer.reduce(tvFirst.state, PhoneAllow(handle, 1_100L))
        assertEquals(1, both.effects.count { it is PhoneSendDecision })
        assertEquals(1, both.effects.count { it is PhonePersistBinding })
        assertEquals(PhoneSendDecision("phone-51", origin, 7L,
            ProfileBindingDecision("req-R", true, bindingId), 1_100L, 11_100L),
            both.effects.filterIsInstance<PhoneSendDecision>().single())
        assertEquals(PhonePersistBinding("phone-52", origin, 7L, "req-R", bindingId,
            phoneProfile, tvProfile,
            ProfileBindingDecision("req-R", true, bindingId), tvDec, 1_100L, 11_100L),
            both.effects.filterIsInstance<PhonePersistBinding>().single())
    }


    @Test
    fun rule09_any_phone_profile_switch_ends_op_revokes_exact_peer_no_late_ack_or_send() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val q = quote().copy(requestId = "req-R")
        val localDec = ProfileBindingDecision("req-R", true, bindingId)
        val base = pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.PERSISTING, "req-R", q,
            localApproved = true, tvApproved = true, phoneDecision = localDec, tvDecision = localDec,
            consentDeadlineMs = 61_000L), TvHandoffStatus.Sending("Living Room TV"),
            mapOf("e-persist" to pending(PhoneInFlight.Persist, 11_000L)), seq = 50L, nextOp = 10L)
        for (locked in listOf(true, false)) {
            val newCtx = c.copy(session = c.session.copy(localProfile = if (locked) phoneProfile.copy(locked = true) else ProfileSnapshot(9, "Other")))
            val r = PhoneHandoffReducer.reduce(base, PhoneContextChanged(newCtx, origin, 20_000L, 7L))
            val cp = r.state.phase as PhoneCantPlay
            assertEquals(if (locked) HandoffFailure.PHONE_PROFILE_LOCKED else HandoffFailure.PROFILE_MISMATCH, cp.failure)
            assertTrue(r.state.inFlight.isEmpty())
            val revoke = r.effects.filterIsInstance<PhoneRevokeBinding>().single()
            assertBoundEffect(revoke, tvId, 20_000L, newCtx, 7L)
            assertTrue(r.effects.none { it is PhoneSendHandoff || (it is PhoneSendDecision && it.decision.approved) })
            val late = PhoneHandoffReducer.reduce(r.state,
                PhoneEffectDone("e-persist", origin, 7L, PhoneDone.PersistDone(true), 20_001L))
            assertTrue(late.effects.single() is PhoneSafeLog)
            assertTrue(late.effects.none { it is PhoneSendHandoff || (it is PhoneSendDecision && it.decision.approved) })
            val lateDecision = PhoneHandoffReducer.reduce(r.state,
                PhoneWireDecision(origin, 7L, ProfileBindingDecision("req-R", true, bindingId), 20_002L))
            assertTrue(lateDecision.effects.single() is PhoneSafeLog)
        }
    }

    @Test
    fun rule10_phone_disconnect_every_active_phase_holds_original_request_and_clears_inflight() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val q = quote().copy(requestId = "req-R")
        val ref = ProfileBindingRef(2, 4, bindingId)
        val decisions = ProfileBindingDecision("req-R", true, bindingId)
        val states = listOf(
            pstate(c, PhoneCheckBinding(op7, "e"), TvHandoffStatus.Sending("Living Room TV"),
                mapOf("e" to pending(PhoneInFlight.Lookup)), seq = 50L, nextOp = 10L),
            pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.NEW_REQUEST_ID, null, consentDeadlineMs = 61_000L),
                TvHandoffStatus.Sending("Living Room TV"), mapOf("e" to pending(PhoneInFlight.NewId(IdPurpose.CONSENT_REQUEST_ID))), seq = 50L, nextOp = 10L),
            pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.WAIT_QUOTE, "req-R", consentDeadlineMs = 61_000L),
                TvHandoffStatus.Sending("Living Room TV"), emptyMap(), seq = 50L, nextOp = 10L),
            pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.SENDING_OFFER, "req-R", consentDeadlineMs = 61_000L),
                TvHandoffStatus.Sending("Living Room TV"), mapOf("e" to pending(PhoneInFlight.SendOffer)), seq = 50L, nextOp = 10L),
            pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.PROMPT, "req-R", q, consentDeadlineMs = 61_000L),
                TvHandoffStatus.Sending("Living Room TV"), emptyMap(), seq = 50L, nextOp = 10L),
            pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.PERSISTING, "req-R", q, localApproved = true, tvApproved = true,
                phoneDecision = decisions, tvDecision = decisions, consentDeadlineMs = 61_000L),
                TvHandoffStatus.Sending("Living Room TV"), mapOf("e" to pending(PhoneInFlight.Persist)), seq = 50L, nextOp = 10L),
            pstate(c, PhoneSending(op7, PhoneSendStage.NEW_HANDOFF_ID, null, ref),
                TvHandoffStatus.Sending("Living Room TV"), mapOf("e" to pending(PhoneInFlight.NewId(IdPurpose.HANDOFF_ID))), seq = 50L, nextOp = 10L),
            pstate(c, PhoneSending(op7, PhoneSendStage.SENDING_HANDOFF, "handoff-1", ref),
                TvHandoffStatus.Sending("Living Room TV"), mapOf("e" to pending(PhoneInFlight.SendHandoff("handoff-1"))), seq = 50L, nextOp = 10L),
            pstate(c, PhoneSending(op7, PhoneSendStage.WAITING_STATUS, "handoff-1", ref, 100_000L),
                TvHandoffStatus.Sending("Living Room TV"), emptyMap(), seq = 50L, nextOp = 10L),
        )
        for (before in states) {
            val closed = PhoneHandoffReducer.reduce(before, PhoneSessionClosed(origin, 7L, 20_000L))
            val cp = closed.state.phase as PhoneCantPlay
            assertEquals(HandoffFailure.DISCONNECTED, cp.failure)
            assertTrue(cp.canPlayHere)
            assertSame(rq, cp.heldRequest)
            assertTrue(closed.state.inFlight.isEmpty())
            assertEquals(TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, null, true), closed.state.status)
            assertTrue(closed.effects.none { it is PhonePlayLocal })
            val again = PhoneHandoffReducer.reduce(closed.state, PhoneSessionClosed(origin, 7L, 20_001L))
            assertEquals(closed.state, again.state)
            assertTrue(again.effects.isEmpty())
            assertTrue(again.effects.none { it is PhonePlayLocal })
        }
    }

    @Test
    fun rule17_phone_status_received_then_started_before_handoff_done_and_late_events() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val ref = ProfileBindingRef(2, 4, bindingId)
        val start = pstate(c, PhoneSending(op7, PhoneSendStage.SENDING_HANDOFF, "handoff-1", ref),
            TvHandoffStatus.Sending("Living Room TV"),
            mapOf("e-send" to pending(PhoneInFlight.SendHandoff("handoff-1"), 11_000L)), seq = 50L, nextOp = 10L)
        val received = PhoneHandoffReducer.reduce(start,
            PhoneWireStatus(origin, 7L, HandoffStatus("handoff-1", HandoffState.RECEIVED), 20_000L))
        assertEquals(start, received.state)
        assertTrue(received.effects.isEmpty())
        val started = PhoneHandoffReducer.reduce(start,
            PhoneWireStatus(origin, 7L, HandoffStatus("handoff-1", HandoffState.STARTED), 20_001L))
        assertEquals(PhonePlaying(op7), started.state.phase)
        assertEquals(TvHandoffStatus.Playing("Living Room TV", emptyList()), started.state.status)
        assertTrue(started.state.inFlight.isEmpty())
        assertTrue(started.effects.isEmpty())
        val lateEvents = listOf(
            PhoneEffectDone("e-send", origin, 7L, PhoneDone.HandoffSent("handoff-1", 20_002L), 20_002L),
            PhoneWireStatus(origin, 7L, HandoffStatus("handoff-1", HandoffState.REJECTED, HandoffReason.busy), 20_003L),
            PhoneEffectFailed("e-send", origin, 7L, "E", 20_004L),
            PhoneLaunchDeadline(origin, 7L, 20_005L),
        )
        for (ev in lateEvents) {
            val r = PhoneHandoffReducer.reduce(started.state, ev)
            assertEquals(started.state.copy(effectSeq = started.state.effectSeq + 1L), r.state)
            assertEquals(listOf(PhoneSafeLog("phone-51", origin, 7L, "drop", "Dropped", ev.at, ev.at)), r.effects)
        }
    }

    @Test
    fun rule18_phone_forget_peer_ends_only_matching_op_and_revokes_exact_peer() {
        val rq = request("op-R"); val originA = ctx().origin()
        val cA = ctx(); val opA = op(cA, 7L, rq)
        val activeA = pstate(cA, PhoneSending(opA, PhoneSendStage.SENDING_HANDOFF, "handoff-1",
            ProfileBindingRef(2, 4, bindingId)), TvHandoffStatus.Sending("Living Room TV"),
            mapOf("e" to pending(PhoneInFlight.SendHandoff("handoff-1"))), seq = 50L, nextOp = 10L)
        val forgotten = PhoneHandoffReducer.reduce(activeA, PhoneForget(originA, 7L, tvId, 20_000L))
        assertTrue(forgotten.state.phase is PhoneCancelled)
        assertEquals(TvHandoffStatus.Declined, forgotten.state.status)
        assertTrue(forgotten.state.inFlight.isEmpty())
        assertEquals(null, forgotten.state.ctx)
        val revokeA = forgotten.effects.single() as PhoneRevokeBinding
        assertEquals(originA, revokeA.origin)
        assertEquals(7L, revokeA.actorOpId)
        assertEquals(tvId, revokeA.peerId)
        assertEquals(20_000L, revokeA.at)
        assertEquals(30_000L, revokeA.boundUntil)
        // Old handle is dead (drop); new connection requires fresh context/consent path.
        val oldHandle = PhoneHandoffReducer.reduce(forgotten.state, PhoneAllow(PhoneHandle(originA, 7L), 20_001L))
        assertTrue(oldHandle.effects.single() is PhoneSafeLog)
        val newCtx = cA.copy(sessionInstanceId = 2L)
        val reconnected = PhoneHandoffReducer.reduce(forgotten.state, PhoneContextChanged(newCtx, originA, 20_100L, 7L))
        val fresh = PhoneHandoffReducer.reduce(reconnected.state,
            PhoneSend(rq, "Living Room TV", tvId, origin = newCtx.origin(), actorOpId = 0L, at = 20_200L))
        assertTrue("new connection begins consent lookup, not old send", fresh.state.phase is PhoneCheckBinding && fresh.effects.single() is PhoneLookupBinding)
        val oldHandleAfter = PhoneHandoffReducer.reduce(reconnected.state, PhoneConsentDeadline(originA, 7L, 20_201L))
        assertTrue(oldHandleAfter.effects.single() is PhoneSafeLog)
        // Other peer active state is untouched except the explicit Revoke(peerA) log/effect.
        val cB = ctx(peer = "peer-B"); val opB = op(cB, 7L, rq)
        val activeB = pstate(cB, PhoneSending(opB, PhoneSendStage.SENDING_HANDOFF, "handoff-1",
            ProfileBindingRef(2, 4, bindingId)), TvHandoffStatus.Sending("Living Room TV"),
            mapOf("e" to pending(PhoneInFlight.SendHandoff("handoff-1"))), seq = 50L, nextOp = 10L)
        val foreign = PhoneHandoffReducer.reduce(activeB, PhoneForget(originA, 7L, tvId, 20_000L))
        assertEquals(activeB.copy(effectSeq = activeB.effectSeq + 1L), foreign.state)
        val revokeB = foreign.effects.single() as PhoneRevokeBinding
        assertEquals(tvId, revokeB.peerId)
        assertEquals(cB.origin(), activeB.ctx?.origin())
        assertFalse(foreign.effects.any { it is PhoneRevokeBinding && it.peerId == "peer-B" })
    }

    @Test
    fun rule19_phone_terminal_fresh_send_and_explicit_play_here_hold() {
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val rq2 = request("op-R2")
        for (phase in listOf(PhonePlaying(op7), PhoneCantPlay(op7, HandoffFailure.BUSY), PhoneCancelled(op7))) {
            val before = pstate(c, phase, TvHandoffStatus.Playing("Old TV"), seq = 50L, nextOp = 7L)
            val sent = PhoneHandoffReducer.reduce(before,
                PhoneSend(rq2, "Living Room TV", tvId, origin = origin, actorOpId = 0L, at = 100L))
            val cb = sent.state.phase as PhoneCheckBinding
            assertTrue(cb.op.actorOpId > 7L)
            assertEquals(TvHandoffStatus.Sending("Living Room TV"), sent.state.status)
            assertEquals(listOf(PhoneLookupBinding("phone-51", origin, cb.op.actorOpId, tvId, 100L, 10_100L)), sent.effects)
            val stale = PhoneHandoffReducer.reduce(sent.state, PhoneAllow(PhoneHandle(origin, 7L), 101L))
            assertEquals(sent.state.copy(effectSeq = sent.state.effectSeq + 1L), stale.state)
            assertTrue(stale.effects.single() is PhoneSafeLog)
        }
        val hold = pstate(c, PhoneCantPlay(op7, HandoffFailure.DISCONNECTED, null, true, rq),
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, null, true), seq = 50L, nextOp = 10L)
        val played = PhoneHandoffReducer.reduce(hold, PhonePlayHere(PhoneHandle(origin, 7L), 200L))
        assertTrue(played.state.phase is PhoneIdle)
        assertEquals(TvHandoffStatus.Idle, played.state.status)
        assertEquals(listOf(PhonePlayLocal("phone-51", origin, 7L, rq, 200L, 10_200L)), played.effects)
        val again = PhoneHandoffReducer.reduce(played.state, PhonePlayHere(PhoneHandle(origin, 7L), 201L))
        assertTrue(again.effects.single() is PhoneSafeLog)
        assertTrue(again.effects.none { it is PhonePlayLocal })
    }

    @Test
    fun seeded_random_phone_sequence_invariants_only() {
        val rng = java.util.Random(0x5EEDF00DL)
        val c = ctx(); val rq = request("op-R"); val origin = c.origin(); val op7 = op(c, 7L, rq)
        val ref = ProfileBindingRef(2, 4, bindingId)
        var state = pstate(c, PhoneConsenting(op7, PhoneConsentSubphase.PROMPT, "req-R",
            quote().copy(requestId = "req-R"), consentDeadlineMs = 61_000L),
            TvHandoffStatus.Sending("Living Room TV"), emptyMap(), seq = 50L, nextOp = 10L)
        val handle = PhoneHandle(origin, 7L)
        var sawPlaying = false
        var time = 20_000L
        repeat(250) {
            time += 1_000L
            val activeOpId = when (val p = state.phase) {
                is PhoneCheckBinding -> p.op.actorOpId
                is PhoneConsenting -> p.op.actorOpId
                is PhoneSending -> p.op.actorOpId
                is PhoneConnecting -> p.op.actorOpId
                is PhonePlaying -> p.op.actorOpId
                is PhoneCantPlay -> p.op.actorOpId
                is PhoneCancelled -> p.op.actorOpId
                PhoneIdle -> 0L
            }
            val pendingId = state.inFlight.keys.firstOrNull() ?: "none"
            val events = listOf(
                PhoneAllow(handle, time),
                PhoneWireQuote(origin, activeOpId, quote().copy(requestId = "req-R"), time),
                PhoneWireDecision(origin, activeOpId, ProfileBindingDecision("req-R", true, bindingId), time),
                PhoneWireStatus(origin, activeOpId, HandoffStatus("handoff-1", HandoffState.STARTED), time),
                PhoneWireStatus(origin, activeOpId, HandoffStatus("handoff-1", HandoffState.REJECTED, HandoffReason.busy), time),
                PhoneEffectDone(pendingId, origin, activeOpId, PhoneDone.PersistDone(true), time),
                PhoneEffectDone(pendingId, origin, activeOpId, PhoneDone.OfferSent(time), time),
                PhoneEffectFailed(pendingId, origin, activeOpId, "E", time),
                PhoneConsentDeadline(origin, activeOpId, time),
                PhoneLaunchDeadline(origin, activeOpId, time),
                PhoneEffectDeadline(pendingId, origin, activeOpId, time),
                PhoneContextChanged(c.copy(session = c.session.copy(localProfile = ProfileSnapshot(9, "Other"))), origin, time, activeOpId),
                PhoneSessionClosed(origin, activeOpId, time),
                PhoneDismiss(origin, activeOpId, time),
            )
            val chosen = events[rng.nextInt(events.size)]
            val r = PhoneHandoffReducer.reduce(state, chosen)
            if (sawPlaying && r.state.phase is PhoneCantPlay) error("failure after Playing")
            if (r.state.phase is PhonePlaying) sawPlaying = true
            if (r.state.phase is PhonePlaying || r.state.phase is PhoneCantPlay || r.state.phase is PhoneCancelled) {
                assertTrue("terminal inFlight empty at $it", r.state.inFlight.isEmpty())
            }
            assertTrue(r.effects.all { it.boundUntil >= it.at })
            state = r.state
        }
        // Drain: any live session close reaches terminal with empty inFlight.
        val closeOp = when (val p = state.phase) {
            is PhoneCheckBinding -> p.op.actorOpId
            is PhoneConsenting -> p.op.actorOpId
            is PhoneSending -> p.op.actorOpId
            is PhoneConnecting -> p.op.actorOpId
            else -> 0L
        }
        if (closeOp != 0L) {
            val closedOrigin = state.ctx?.origin() ?: origin
            state = PhoneHandoffReducer.reduce(state, PhoneSessionClosed(closedOrigin, closeOp, time + 1_000L)).state
        }
        assertTrue(state.phase !is PhoneCheckBinding && state.phase !is PhoneConsenting && state.phase !is PhoneSending)
        assertTrue(state.inFlight.isEmpty())
    }

    @Test
    fun stale_old_session_close_while_connecting_preserves_deadline_and_resumes_same_operation() {
        val oldCtx = ctx(instance = 1L)
        val initial = PhoneActorState(ctx = oldCtx, nextOperationId = 5L)
        val sendReq = request("op-connecting-close")
        val send = PhoneHandoffReducer.reduce(
            initial,
            PhoneSend(
                request = sendReq,
                tvName = "Living Room TV",
                peerId = tvId,
                targetReady = false,
                targetPaired = true,
                origin = oldCtx.origin(),
                actorOpId = 0L,
                at = 1_000L,
            ),
        )
        val connecting = send.state.phase as PhoneConnecting
        val connState = send.state
        val connOp = connecting.op
        assertEquals(11_000L, connecting.connectDeadlineMs)
        assertEquals(sendReq.operationId, connOp.uiOperationId)
        val attempt = send.effects.single() as PhoneConnectAttempt
        assertEquals(11_000L, attempt.deadlineMs)
        assertTrue(send.state.inFlight.isEmpty())

        // Old-session close queued after new Connecting (old origin, active op id stamped at enqueue):
        // must not kill the connecting operation or clear its original absolute deadline/in-flight.
        val staleClose = PhoneHandoffReducer.reduce(
            connState,
            PhoneSessionClosed(oldCtx.origin(), connOp.actorOpId, 11_500L),
        )
        assertTrue(staleClose.state.phase is PhoneConnecting)
        val preserved = staleClose.state.phase as PhoneConnecting
        assertEquals(connOp, preserved.op)
        assertEquals(connecting.connectDeadlineMs, preserved.connectDeadlineMs)
        assertEquals(connState.inFlight, staleClose.state.inFlight)
        assertEquals(connState.status, staleClose.state.status)

        // Fresh session context starts the SAME operation (same actor op id) on the new origin.
        val freshCtx = ctx(instance = 2L)
        val fresh = PhoneHandoffReducer.reduce(
            staleClose.state,
            PhoneContextChanged(freshCtx, oldCtx.origin(), 10_000L, connOp.actorOpId),
        )
        val check = fresh.state.phase as PhoneCheckBinding
        assertEquals(connOp.actorOpId, check.op.actorOpId)
        assertEquals(sendReq.operationId, check.op.uiOperationId)
        assertEquals(freshCtx.origin(), check.op.origin)
        val lookup = fresh.effects.single() as PhoneLookupBinding
        assertEquals(connOp.actorOpId, lookup.actorOpId)
        assertEquals(freshCtx.origin(), lookup.origin)
        assertTrue(fresh.state.inFlight.containsKey(lookup.effectId))

        val lookupDone = PhoneHandoffReducer.reduce(
            fresh.state,
            PhoneEffectDone(lookup.effectId, freshCtx.origin(), connOp.actorOpId, PhoneDone.Lookup(binding()), 10_001L),
        )
        val newId = lookupDone.effects.single() as PhoneNewId
        assertEquals(connOp.actorOpId, newId.actorOpId)
        assertEquals(IdPurpose.HANDOFF_ID, newId.purpose)
        val newIdDone = PhoneHandoffReducer.reduce(
            lookupDone.state,
            PhoneEffectDone(newId.effectId, freshCtx.origin(), connOp.actorOpId,
                PhoneDone.Id(IdPurpose.HANDOFF_ID, "handoff-1"), 10_002L),
        )
        val sendHandoff = newIdDone.effects.single() as PhoneSendHandoff
        assertEquals(connOp.actorOpId, sendHandoff.actorOpId)
        val handoffDone = PhoneHandoffReducer.reduce(
            newIdDone.state,
            PhoneEffectDone(sendHandoff.effectId, freshCtx.origin(), connOp.actorOpId,
                PhoneDone.HandoffSent("handoff-1", 10_003L), 10_003L),
        )
        val playing = PhoneHandoffReducer.reduce(
            handoffDone.state,
            PhoneWireStatus(freshCtx.origin(), connOp.actorOpId,
                HandoffStatus("handoff-1", HandoffState.STARTED), 10_004L),
        )
        val playingOp = playing.state.phase as PhonePlaying
        assertEquals(connOp.actorOpId, playingOp.op.actorOpId)
        assertEquals(sendReq.operationId, playingOp.op.uiOperationId)
        assertEquals(freshCtx.origin(), playingOp.op.origin)
        assertTrue(playing.state.status is TvHandoffStatus.Playing)
    }


}
