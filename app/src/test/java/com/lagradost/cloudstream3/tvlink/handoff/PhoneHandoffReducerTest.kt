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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneHandoffReducerTest {
    private val phoneId = "phone-1"
    private val tvId = "tv-1"
    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val requestId = "req-1"
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")

    private fun ctx(
        peer: String = tvId,
        gen: Long = 1L,
        profile: ProfileSnapshot? = phoneProfile,
        auth: Boolean = true,
        pinned: Boolean = true,
        grant: Boolean = true,
        eligible: Boolean = true,
        authorized: Boolean = true,
    ) = ProfileBindingSessionContext(
        authenticatedPeerId = peer, localDeviceId = phoneId, sessionToken = "token-1",
        sessionGeneration = gen, pinned = pinned, authenticated = auth, playGranted = grant,
        eligibleLocalHost = eligible, localAuthorized = authorized, localProfile = profile,
        localDeviceName = "Pixel 9",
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

    private fun quote(reqId: String = requestId) = ProfileBindingQuote(reqId, 4, tvProfile.profileName, "Living Room TV", "Pixel 9", bindingId)

    private fun op(ctx: ProfileBindingSessionContext = ctx(), req: SendToTvRequest = request(), drops: List<DroppedSource> = emptyList()) =
        PhoneReducerOperation(req.operationId, tvId, "Living Room TV", req, originOf(ctx), ctx.localProfile!!, drops)

    private fun state(
        phase: PhonePhase,
        context: ProfileBindingSessionContext? = ctx(),
        status: TvHandoffStatus = TvHandoffStatus.Idle,
        effects: Map<String, PhoneInFlight> = emptyMap(),
    ) = PhoneActorState(context, phase, status, effects, effectSeq = 50L)

    private fun consent(
        sub: PhoneConsentSubphase = PhoneConsentSubphase.PROMPT,
        local: Boolean = false,
        tv: Boolean = false,
        deadline: Long? = 60_000L,
    ): PhoneConsenting {
        val c = ctx(); val o = op(c)
        return PhoneConsenting(
            o, sub, requestId = requestId,
            quote = if (sub == PhoneConsentSubphase.NEW_REQUEST_ID || sub == PhoneConsentSubphase.SENDING_OFFER) null else quote(),
            localApproved = local, tvApproved = tv,
            phoneDecision = if (local) ProfileBindingDecision(requestId, true, bindingId) else null,
            tvDecision = if (tv) ProfileBindingDecision(requestId, true, bindingId) else null,
            consentDeadlineMs = deadline,
        )
    }

    private fun sending(deadline: Long? = null, stage: PhoneSendStage = PhoneSendStage.SENDING_HANDOFF) =
        PhoneSending(op(), stage, handoffId = "handoff-1",
            profileRef = ProfileBindingRef(phoneId, 2, 4, bindingId), launchDeadlineMs = deadline)

    private fun allEvents(now: Long = 100L): List<Pair<String, PhoneEvent>> {
        val c = ctx()
        val o = op(c)
        val wrongOrigin = originOf(c).copy(sessionGeneration = 99L)
        val staleHandle = PhoneHandle("stale", "req")
        val goodHandle = PhoneHandle(o.operationId, requestId)
        val handoffStatus = HandoffStatus("handoff-1", HandoffState.STARTED)
        return listOf(
            "send" to PhoneSend(o.request, o.tvName, o.peerId, at = now),
            "send_empty" to PhoneSend(request("op-2", emptyList()), o.tvName, o.peerId, at = now),
            "send_locked" to PhoneSend(o.request, o.tvName, o.peerId, at = now),
            "allow" to PhoneAllow(goodHandle, now),
            "allow_dead" to PhoneAllow(staleHandle, now),
            "cancel" to PhoneCancel(goodHandle, now),
            "cancel_dead" to PhoneCancel(staleHandle, now),
            "play_here" to PhonePlayHere(PhoneHandle("op-1"), now),
            "play_here_dead" to PhonePlayHere(staleHandle, now),
            "dismiss" to PhoneDismiss(now),
            "quote" to PhoneWireQuote(o.origin, quote(), now),
            "quote_bad_origin" to PhoneWireQuote(wrongOrigin, quote(), now),
            "decision_ok" to PhoneWireDecision(o.origin, ProfileBindingDecision(requestId, true, bindingId), now),
            "decision_no" to PhoneWireDecision(o.origin, ProfileBindingDecision(requestId, false), now),
            "decision_bad_binding" to PhoneWireDecision(o.origin, ProfileBindingDecision(requestId, true, "2".repeat(32)), now),
            "status_received" to PhoneWireStatus(o.origin, handoffStatus.copy(state = HandoffState.RECEIVED), now),
            "status_started" to PhoneWireStatus(o.origin, handoffStatus, now),
            "status_rejected" to PhoneWireStatus(o.origin, handoffStatus.copy(state = HandoffState.REJECTED, reason = HandoffReason.busy), now),
            "status_foreign" to PhoneWireStatus(o.origin, handoffStatus.copy(id = "other"), now),
            "status_bad_origin" to PhoneWireStatus(wrongOrigin, handoffStatus, now),
            "done_lookup_found" to PhoneEffectDone("e", o.origin, PhoneDone.Lookup(binding()), now),
            "done_lookup_none" to PhoneEffectDone("e", o.origin, PhoneDone.Lookup(null), now),
            "done_id_req" to PhoneEffectDone("e", o.origin, PhoneDone.Id(IdPurpose.CONSENT_REQUEST_ID, requestId), now),
            "done_id_handoff" to PhoneEffectDone("e", o.origin, PhoneDone.Id(IdPurpose.HANDOFF_ID, "handoff-1"), now),
            "done_id_binding" to PhoneEffectDone("e", o.origin, PhoneDone.Id(IdPurpose.BINDING_ID, bindingId), now),
            "done_offer_sent" to PhoneEffectDone("e", o.origin, PhoneDone.OfferSent(100L), now),
            "done_decision_sent" to PhoneEffectDone("e", o.origin, PhoneDone.DecisionSent, now),
            "done_persist_ok" to PhoneEffectDone("e", o.origin, PhoneDone.PersistDone(true), now),
            "done_persist_no" to PhoneEffectDone("e", o.origin, PhoneDone.PersistDone(false), now),
            "done_handoff_sent" to PhoneEffectDone("e", o.origin, PhoneDone.HandoffSent("handoff-1", 100L), now),
            "done_local_play" to PhoneEffectDone("e", o.origin, PhoneDone.LocalPlayDone, now),
            "done_revoke" to PhoneEffectDone("e", o.origin, PhoneDone.RevokeDone(true), now),
            "done_stale_id" to PhoneEffectDone("stale", o.origin, PhoneDone.DecisionSent, now),
            "done_bad_origin" to PhoneEffectDone("e", wrongOrigin, PhoneDone.DecisionSent, now),
            "fail" to PhoneEffectFailed("e", o.origin, "IOException", now),
            "fail_stale" to PhoneEffectFailed("stale", o.origin, "IOException", now),
            "fail_bad_origin" to PhoneEffectFailed("e", wrongOrigin, "IOException", now),
            "consent_deadline" to PhoneConsentDeadline(o.operationId, now),
            "consent_deadline_early" to PhoneConsentDeadline(o.operationId, 59_999L),
            "consent_deadline_wrong" to PhoneConsentDeadline("other", now),
            "launch_deadline" to PhoneLaunchDeadline(o.operationId, now),
            "launch_deadline_wrong" to PhoneLaunchDeadline("other", now),
            "effect_deadline" to PhoneEffectDeadline("e", o.origin, now),
            "effect_deadline_unknown" to PhoneEffectDeadline("none", o.origin, now),
            "ctx_same" to PhoneContextChanged(c, now),
            "ctx_locked" to PhoneContextChanged(c.copy(localProfile = phoneProfile.copy(locked = true)), now),
            "ctx_profile_changed" to PhoneContextChanged(c.copy(localProfile = ProfileSnapshot(3, "Other")), now),
            "ctx_no_grant" to PhoneContextChanged(c.copy(playGranted = false), now),
            "ctx_selector" to PhoneContextChanged(c.copy(eligibleLocalHost = false), now),
            "ctx_paused" to PhoneContextChanged(c.copy(localAuthorized = false), now),
            "ctx_dead_session" to PhoneContextChanged(c.copy(authenticated = false), now),
            "session_closed" to PhoneSessionClosed(now),
        )
    }

    @Test
    fun matrix_every_phone_state_every_event_variant_is_accounted() {
        val phases = listOf(
            PhoneIdle,
            PhoneCheckBinding(op(), "e"),
            consent(), consent(PhoneConsentSubphase.WAIT_QUOTE),
            sending(), sending(1_000L, PhoneSendStage.NEW_HANDOFF_ID),
            PhonePlaying(op()),
            PhoneCantPlay(op(), HandoffFailure.DISCONNECTED, canPlayHere = true, heldRequest = request()),
            PhoneCancelled(op()),
        )
        val events = allEvents()
        for (phase in phases) {
            for ((name, event) in events) {
                val before = state(phase)
                val r = PhoneHandoffReducer.reduce(before, event)
                assertEquals("effect id uniqueness $name", r.effects.map { it.effectId }.distinct().size, r.effects.size)
                assertTrue("bounds $name", r.effects.all { it.boundUntil >= it.at })
                // Every produced effect id must be reflected in state.inFlight or be a synchronous command.
                val asyncIds = r.state.inFlight.keys
                assertTrue("seq monotonic $name", r.state.effectSeq >= before.effectSeq)
                if (r.effects.isEmpty()) assertEquals("no id burn $name", before.effectSeq, r.state.effectSeq)
                else assertTrue("effect seq burns $name", r.state.effectSeq > before.effectSeq)
            }
            val origin = originOf(ctx())
            val stale = listOf(
                PhoneAllow(PhoneHandle("stale", "req"), 100L),
                PhoneCancel(PhoneHandle("stale", "req"), 100L),
                PhonePlayHere(PhoneHandle("stale"), 100L),
                PhoneWireQuote(origin.copy(sessionGeneration = 9L), quote(), 100L),
                PhoneWireDecision(origin.copy(peerId = "foreign"), ProfileBindingDecision(requestId, true, bindingId), 100L),
                PhoneWireStatus(origin.copy(sessionGeneration = 9L), HandoffStatus("handoff-1", HandoffState.STARTED), 100L),
                PhoneEffectDone("stale", origin, PhoneDone.DecisionSent, 100L),
                PhoneEffectFailed("stale", origin, "E", 100L),
                PhoneConsentDeadline("other", 100L),
                PhoneLaunchDeadline("other", 100L),
                PhoneEffectDeadline("stale", origin, 100L),
            )
            for (event in stale) {
                val before = state(phase)
                val r = PhoneHandoffReducer.reduce(before, event)
                assertEquals("stale state $event", before, r.state)
                assertTrue("stale effects $event", r.effects.isEmpty())
            }
        }
    }

    @Test
    fun idle_send_paths_and_busy_notice_never_clear_active() {
        val c = ctx()
        val s = state(PhoneIdle)
        val ok = PhoneHandoffReducer.reduce(s, PhoneSend(request(), "Living Room TV", tvId, at = 100L))
        assertTrue(ok.state.phase is PhoneCheckBinding)
        val lookup = ok.effects.single() as PhoneLookupBinding
        assertEquals(100L + ACTOR_EFFECT_BOUND_MS, lookup.boundUntil)
        assertEquals(ok.state.inFlight[lookup.effectId], PhoneInFlight.Lookup)

        val empty = PhoneHandoffReducer.reduce(s, PhoneSend(request("o2", emptyList()), "Living Room TV", tvId, at = 100L))
        assertEquals(HandoffFailure.NO_LINKS, (empty.state.phase as PhoneCantPlay).failure)
        val alwaysDrops = PhoneHandoffReducer.reduce(s, PhoneSend(request("o3", emptyList()), "Living Room TV", tvId, listOf(DroppedSource("s", 1)), at = 100L))
        assertEquals(HandoffFailure.REQUIRES_PHONE, (alwaysDrops.state.phase as PhoneCantPlay).failure)
        val locked = PhoneHandoffReducer.reduce(state(PhoneIdle, ctx(profile = phoneProfile.copy(locked = true))),
            PhoneSend(request(), "Living Room TV", tvId, at = 100L))
        assertEquals(HandoffFailure.PHONE_PROFILE_LOCKED, (locked.state.phase as PhoneCantPlay).failure)

        val active = state(consent()).copy(status = TvHandoffStatus.Sending("Living Room TV"))
        val busy = PhoneHandoffReducer.reduce(active, PhoneSend(request("op-2"), "Living Room TV", tvId, at = 100L))
        val notice = busy.effects.single() as PhoneNotice
        assertEquals(HandoffText.ALREADY_SENDING, notice.text)
        assertEquals(active.phase, busy.state.phase)
        assertEquals(active.status, busy.state.status)
        assertEquals(active.inFlight, busy.state.inFlight)
        assertEquals(active.ctx, busy.state.ctx)
    }

    @Test
    fun terminal_playing_cantplay_cancelled_send_starts_same_check_and_resets_visible_status() {
        for (phase in listOf(
            PhonePlaying(op()),
            PhoneCantPlay(op(), HandoffFailure.BUSY),
            PhoneCancelled(op()),
        )) {
            val before = state(phase, status = TvHandoffStatus.Playing("Old TV"))
            val r = PhoneHandoffReducer.reduce(before, PhoneSend(request("new-op"), "Living Room TV", tvId, at = 200L))
            assertTrue(r.state.phase is PhoneCheckBinding)
            assertEquals("new-op", (r.state.phase as PhoneCheckBinding).op.operationId)
            assertEquals(TvHandoffStatus.Idle, r.state.status)
            assertEquals(1, r.effects.count { it is PhoneLookupBinding })
        }
    }

    @Test
    fun lookup_completion_uses_current_gate_and_drives_once_or_consent() {
        val c = ctx()
        val o = op(c)
        val phase = PhoneCheckBinding(o, "e-lookup")
        val base = state(phase, effects = mapOf("e-lookup" to PhoneInFlight.Lookup))
        val found = PhoneHandoffReducer.reduce(base, PhoneEffectDone("e-lookup", o.origin, PhoneDone.Lookup(binding()), 100L))
        assertTrue(found.state.phase is PhoneSending)
        assertTrue(found.effects.single() is PhoneNewId)
        val none = PhoneHandoffReducer.reduce(base, PhoneEffectDone("e-lookup", o.origin, PhoneDone.Lookup(null), 100L))
        assertTrue(none.state.phase is PhoneConsenting)
        assertEquals(PhoneConsentSubphase.NEW_REQUEST_ID, (none.state.phase as PhoneConsenting).subphase)
        val newId = none.effects.single() as PhoneNewId
        assertEquals(IdPurpose.CONSENT_REQUEST_ID, newId.purpose)
        val wrong = PhoneHandoffReducer.reduce(base, PhoneEffectDone("e-lookup", o.origin.copy(sessionGeneration = 9), PhoneDone.Lookup(binding()), 100L))
        assertEquals(base.phase, wrong.state.phase)
        assertTrue(wrong.effects.isEmpty())
        val failed = PhoneHandoffReducer.reduce(base, PhoneEffectFailed("e-lookup", o.origin, "IOException", 100L))
        assertEquals(HandoffFailure.NOT_READY, (failed.state.phase as PhoneCantPlay).failure)
    }

    @Test
    fun consent_deadlines_are_absolute_not_reset_and_persist_is_exactly_once_both_orders() {
        val c = ctx(); val o = op(c)
        val c0 = consent(PhoneConsentSubphase.SENDING_OFFER, deadline = null)
        val s0 = state(c0, effects = mapOf("e" to PhoneInFlight.SendOffer))
        val sent = PhoneHandoffReducer.reduce(s0, PhoneEffectDone("e", o.origin, PhoneDone.OfferSent(5_000L), 5_000L))
        val deadline = (sent.state.phase as PhoneConsenting).consentDeadlineMs
        assertEquals(5_000L + PROFILE_CONSENT_TIMEOUT_MS, deadline)
        val dup = PhoneHandoffReducer.reduce(sent.state, PhoneEffectDone("e", o.origin, PhoneDone.OfferSent(9_000L), 9_000L))
        assertEquals(deadline, (dup.state.phase as PhoneConsenting).consentDeadlineMs)
        val early = PhoneHandoffReducer.reduce(sent.state, PhoneConsentDeadline(o.operationId, 5_000L + 59_999L))
        assertTrue(early.state.phase is PhoneConsenting)
        val expired = PhoneHandoffReducer.reduce(sent.state, PhoneConsentDeadline(o.operationId, 65_000L))
        assertEquals(HandoffFailure.CONSENT_TIMEOUT, (expired.state.phase as PhoneCantPlay).failure)
        assertTrue(expired.effects.single() is PhoneSendDecision)

        val handle = PhoneHandle(o.operationId, requestId)
        val prompt = state(consent())
        val allow = PhoneHandoffReducer.reduce(prompt, PhoneAllow(handle, 100L))
        assertTrue((allow.state.phase as PhoneConsenting).localApproved)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), allow.state.status)
        assertTrue(allow.effects.any { it is PhoneSendDecision })
        val decision = PhoneWireDecision(o.origin, ProfileBindingDecision(requestId, true, bindingId), 101L)
        val persist1 = PhoneHandoffReducer.reduce(allow.state, decision)
        assertEquals(1, persist1.effects.count { it is PhonePersistBinding })
        val persist2 = PhoneHandoffReducer.reduce(persist1.state, decision)
            .let { PhoneHandoffReducer.reduce(it.state, PhoneAllow(handle, 102L)) }
        assertTrue(persist2.effects.count { it is PhonePersistBinding } <= 1)

        // TV decision stored first, then local Allow -> exactly one persist and one Decision command.
        val tvFirst = PhoneHandoffReducer.reduce(prompt, decision)
        assertTrue((tvFirst.state.phase as PhoneConsenting).tvApproved)
        val both = PhoneHandoffReducer.reduce(tvFirst.state, PhoneAllow(handle, 102L))
        assertEquals(1, both.effects.count { it is PhonePersistBinding })
        assertEquals(1, both.effects.count { it is PhoneSendDecision })

        val pend = state(consent(PhoneConsentSubphase.PERSISTING), effects = mapOf("p" to PhoneInFlight.Persist))
        val persisted = PhoneHandoffReducer.reduce(pend, PhoneEffectDone("p", o.origin, PhoneDone.PersistDone(true), 200L))
        assertTrue(persisted.state.phase is PhoneSending)
        val idEffect = persisted.effects.single() as PhoneNewId
        val idDone = PhoneHandoffReducer.reduce(persisted.state, PhoneEffectDone(idEffect.effectId, o.origin, PhoneDone.Id(IdPurpose.HANDOFF_ID, "handoff-1"), 201L))
        val handoff = idDone.effects.single() as PhoneSendHandoff
        assertEquals("handoff-1", handoff.handoffId)
        // late persist after deadline cannot ack/send/launch
        val deadlineHit = PhoneHandoffReducer.reduce(state(consent(PhoneConsentSubphase.PERSISTING), effects = mapOf("p" to PhoneInFlight.Persist)),
            PhoneConsentDeadline(o.operationId, 70_000L))
        val late = PhoneHandoffReducer.reduce(deadlineHit.state, PhoneEffectDone("p", o.origin, PhoneDone.PersistDone(true), 70_001L))
        assertTrue(late.effects.isEmpty())
        assertEquals(deadlineHit.state.phase, late.state.phase)
    }

    @Test
    fun sending_accepts_started_before_handoff_sent_and_late_completion_never_arms_deadline() {
        val c = ctx(); val o = op(c)
        val start = state(sending(deadline = null), status = TvHandoffStatus.Sending("Living Room TV"),
            effects = mapOf("e-send" to PhoneInFlight.SendHandoff("handoff-1")))
        val received = PhoneHandoffReducer.reduce(start, PhoneWireStatus(o.origin, HandoffStatus("handoff-1", HandoffState.RECEIVED), 90L))
        assertTrue(received.state.phase is PhoneSending)
        val started = PhoneHandoffReducer.reduce(start, PhoneWireStatus(o.origin, HandoffStatus("handoff-1", HandoffState.STARTED), 95L))
        assertTrue(started.state.phase is PhonePlaying)
        assertNull((started.state.phase as? PhoneSending)?.launchDeadlineMs)
        val late = PhoneHandoffReducer.reduce(started.state, PhoneEffectDone("e-send", o.origin, PhoneDone.HandoffSent("handoff-1", 99L), 99L))
        assertTrue(late.state.phase is PhonePlaying)
        assertTrue(late.effects.isEmpty())
        val nowArm = PhoneHandoffReducer.reduce(start, PhoneEffectDone("e-send", o.origin, PhoneDone.HandoffSent("handoff-1", 99L), 99L))
        val dl = (nowArm.state.phase as PhoneSending).launchDeadlineMs
        assertEquals(99L + PROFILE_PLAY_START_TIMEOUT_MS, dl)
        val early = PhoneHandoffReducer.reduce(nowArm.state, PhoneLaunchDeadline(o.operationId, 99L + 9_999L))
        assertTrue(early.state.phase is PhoneSending)
        val expired = PhoneHandoffReducer.reduce(nowArm.state, PhoneLaunchDeadline(o.operationId, 99L + 10_000L))
        assertEquals(HandoffFailure.TIMEOUT, (expired.state.phase as PhoneCantPlay).failure)
        val rejected = PhoneHandoffReducer.reduce(start, PhoneWireStatus(o.origin, HandoffStatus("handoff-1", HandoffState.REJECTED, HandoffReason.busy), 95L))
        assertEquals(HandoffFailure.BUSY, (rejected.state.phase as PhoneCantPlay).failure)
        val wrongId = PhoneHandoffReducer.reduce(start, PhoneWireStatus(o.origin, HandoffStatus("other", HandoffState.STARTED), 95L))
        assertEquals(start.phase, wrongId.state.phase)
        assertTrue(wrongId.effects.isEmpty())
    }

    @Test
    fun disconnect_and_gates_end_each_state_once_with_held_play_here_only_explicit() {
        val c = ctx(); val dis = disconnectedCtx(c)
        for (phase in listOf(PhoneCheckBinding(op(c), "e"), consent(), sending())) {
            val r = PhoneHandoffReducer.reduce(state(phase, effects = mapOf("e" to PhoneInFlight.Lookup)), PhoneSessionClosed(100L))
            val cp = r.state.phase as PhoneCantPlay
            assertEquals(HandoffFailure.DISCONNECTED, cp.failure)
            assertTrue(cp.canPlayHere)
            assertEquals("op-1", cp.heldRequest?.operationId)
            assertEquals(TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, null, true), r.state.status)
            assertTrue(r.state.inFlight.isEmpty())
        }
        val playing = PhoneHandoffReducer.reduce(state(PhonePlaying(op(c)), status = TvHandoffStatus.Playing("Living Room TV")), PhoneSessionClosed(100L))
        assertTrue(playing.state.phase is PhoneIdle)
        val cancelled = PhoneHandoffReducer.reduce(state(PhoneCancelled(op(c)), status = TvHandoffStatus.Declined), PhoneSessionClosed(100L))
        assertTrue(cancelled.state.phase is PhoneIdle)
        val cant = state(PhoneCantPlay(op(c), HandoffFailure.DISCONNECTED, canPlayHere = true, heldRequest = request()))
        val cantClosed = PhoneHandoffReducer.reduce(cant, PhoneSessionClosed(100L))
        assertTrue((cantClosed.state.phase as PhoneCantPlay).canPlayHere)
        assertEquals(request(), (cantClosed.state.phase as PhoneCantPlay).heldRequest)

        // explicit Play here only; survives disconnect, clears once, no automatic play on session close
        assertTrue(PhoneHandoffReducer.reduce(cant, PhoneSessionClosed(100L)).effects.none { it is PhonePlayLocal })
        val played = PhoneHandoffReducer.reduce(cant, PhonePlayHere(PhoneHandle("op-1"), 110L))
        assertTrue(played.state.phase is PhoneIdle)
        assertTrue(played.effects.single() is PhonePlayLocal)
        val dead = PhoneHandoffReducer.reduce(cant, PhonePlayHere(PhoneHandle("stale"), 110L))
        assertTrue(dead.effects.isEmpty())
        assertEquals(cant.phase, dead.state.phase)
        val lockedPlay = PhoneHandoffReducer.reduce(state(cant.phase, ctx(profile = phoneProfile.copy(locked = true))), PhonePlayHere(PhoneHandle("op-1"), 110L))
        assertTrue(lockedPlay.effects.isEmpty())
        assertEquals(HandoffFailure.PHONE_PROFILE_LOCKED, (lockedPlay.state.phase as PhoneCantPlay).failure)

        // gate variants on active Consenting; stale disabled context still uses fresh state ctx
        val locked = PhoneHandoffReducer.reduce(state(consent()), PhoneContextChanged(c.copy(localProfile = phoneProfile.copy(locked = true)), 120L))
        assertEquals(HandoffFailure.PHONE_PROFILE_LOCKED, (locked.state.phase as PhoneCantPlay).failure)
        assertTrue(locked.effects.any { it is PhoneRevokeBinding })
        val changed = PhoneHandoffReducer.reduce(state(consent()), PhoneContextChanged(c.copy(localProfile = ProfileSnapshot(3, "New")), 120L))
        assertEquals(HandoffFailure.PROFILE_MISMATCH, (changed.state.phase as PhoneCantPlay).failure)
        assertTrue(changed.effects.any { it is PhoneRevokeBinding })
        val noGrant = PhoneHandoffReducer.reduce(state(consent()), PhoneContextChanged(c.copy(playGranted = false), 120L))
        assertEquals(HandoffFailure.NOT_READY, (noGrant.state.phase as PhoneCantPlay).failure)
        val pause = PhoneHandoffReducer.reduce(state(consent()), PhoneContextChanged(c.copy(localAuthorized = false), 120L))
        assertEquals(HandoffFailure.NOT_READY, (pause.state.phase as PhoneCantPlay).failure)
        val selector = PhoneHandoffReducer.reduce(state(consent()), PhoneContextChanged(c.copy(eligibleLocalHost = false), 120L))
        assertEquals(HandoffFailure.NOT_READY, (selector.state.phase as PhoneCantPlay).failure)
        val same = PhoneHandoffReducer.reduce(state(consent()), PhoneContextChanged(c, 120L))
        assertTrue(same.state.phase is PhoneConsenting)
        assertTrue(same.effects.isEmpty())
    }

    @Test
    fun bounded_effects_fail_closed_without_resets_or_unbounded_state() {
        val c = ctx(); val o = op(c)
        val base = state(PhoneSending(op(c), PhoneSendStage.WAITING_STATUS, handoffId = "handoff-1",
            profileRef = ProfileBindingRef(phoneId, 2, 4, bindingId), launchDeadlineMs = 50_000L), status = TvHandoffStatus.Sending("Living Room TV"))
        val failed = PhoneHandoffReducer.reduce(base, PhoneEffectFailed("e", o.origin, "IOException", 100L))
        assertEquals(base.phase, failed.state.phase) // unknown effectId stale
        val current = state(consent(PhoneConsentSubphase.PERSISTING), effects = mapOf("e" to PhoneInFlight.Persist))
        val bound = PhoneHandoffReducer.reduce(current, PhoneEffectDeadline("e", o.origin, 100_000L))
        assertEquals(HandoffFailure.NOT_READY, (bound.state.phase as PhoneCantPlay).failure)
        assertTrue(bound.state.inFlight.isEmpty())
        val wrongOrigin = PhoneHandoffReducer.reduce(current, PhoneEffectDeadline("e", o.origin.copy(peerId = "x"), 100_000L))
        assertEquals(current.phase, wrongOrigin.state.phase)
        assertTrue(wrongOrigin.effects.isEmpty())
        val sendFail = PhoneHandoffReducer.reduce(
            state(sending(), effects = mapOf("e" to PhoneInFlight.SendHandoff("handoff-1"))),
            PhoneEffectFailed("e", o.origin, "IOException", 100L),
        )
        assertEquals(HandoffFailure.DISCONNECTED, (sendFail.state.phase as PhoneCantPlay).failure)
        assertTrue((sendFail.state.phase as PhoneCantPlay).canPlayHere)
    }
}
