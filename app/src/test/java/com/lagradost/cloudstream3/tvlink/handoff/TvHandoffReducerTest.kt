package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvHandoffReducerTest {
    private val phoneId = "phone-1"
    private val tvId = "tv-1"
    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val requestId = "req-1"
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")

    private fun session(
        profile: ProfileSnapshot? = tvProfile,
        auth: Boolean = true,
        pinned: Boolean = true,
        grant: Boolean = true,
        eligible: Boolean = true,
        authorized: Boolean = true,
        gen: Long = 1L,
    ) = ProfileBindingSessionContext(
        authenticatedPeerId = phoneId, localDeviceId = tvId, sessionToken = "token-1",
        sessionGeneration = gen, pinned = pinned, authenticated = auth, playGranted = grant,
        eligibleLocalHost = eligible, localAuthorized = authorized, localProfile = profile,
        localDeviceName = "Living Room TV",
    )

    private fun host(kind: TvHostKind = TvHostKind.MAIN, s: ProfileBindingSessionContext = session()) =
        TvHostContext(s, kind)

    private fun handoff(id: String = "handoff-1", ref: ProfileBindingRef = ProfileBindingRef(phoneId, 2, 4, bindingId)) = Handoff(
        id = id, leaseGen = 0, profile = ref,
        header = WireHeader("PlaceholderProvider", "https://media.example/watch", WireMediaType.Movie, "Placeholder Show", null, 42),
        episode = WireEpisode("Placeholder Show", null, null, 1, null, null, "data", "PlaceholderProvider", 1001, 0, 0L, 0L, null, WireMediaType.Movie, 2001, WireWatchState.None),
        links = emptyList(), subs = emptyList(), preferredLink = null, startPositionMs = null,
    )

    private fun binding() = ProfileBinding(phoneId, 2, 4, phoneProfile.profileName, tvProfile.profileName, bindingId)

    private fun offer(req: String = requestId) = ProfileBindingOffer(req, 2, phoneProfile.profileName, "Pixel 9")

    private fun consentOp() = TvConsentOperation(requestId, offer(), phoneProfile, tvProfile, "Living Room TV", ActorOrigin(phoneId, "token-1", 1L))

    private fun consent(
        sub: TvConsentSubphase = TvConsentSubphase.AWAITING_DECISIONS,
        phone: Boolean = false,
        tv: Boolean = false,
        rendered: Boolean = true,
        resumed: Boolean = true,
        deadline: Long = 60_000L,
    ): TvConsenting {
        val op = consentOp()
        return TvConsenting(
            op, sub, bindingId = bindingId, promptRendered = rendered, promptResumed = resumed,
            phoneApproved = phone, tvApproved = tv,
            phoneDecision = if (phone) ProfileBindingDecision(requestId, true, bindingId) else null,
            tvDecision = if (tv) ProfileBindingDecision(requestId, true, bindingId) else null,
            consentDeadlineMs = deadline,
        )
    }

    private fun launching(
        deadline: Long = 10_000L,
        cache: Boolean = false,
        mainReady: Boolean = true,
        navigate: Boolean = false,
        hostKind: TvHostKind = TvHostKind.MAIN,
        s: ProfileBindingSessionContext = session(),
    ): TvLaunching = TvLaunching(
        op = TvReducerLaunchOperation(handoff(), originOf(s)), binding = binding(),
        navRef = "nav:1", launchDeadlineMs = deadline, cacheDone = cache, mainReady = mainReady, navigateEmitted = navigate,
    )

    private fun state(
        phase: TvPhase,
        ctx: TvHostContext? = host(),
        effects: Map<String, TvInFlight> = emptyMap(),
    ) = TvActorState(ctx, phase, effects, effectSeq = 50L)

    private fun allEvents(now: Long = 100L): List<Pair<String, TvEvent>> {
        val s = session(); val origin = originOf(s); val wrong = origin.copy(sessionGeneration = 9L)
        val h = handoff(); val h2 = handoff("handoff-2")
        return listOf(
            "offer" to TvWireOffer(origin, offer(), now),
            "offer_bad_origin" to TvWireOffer(wrong, offer(), now),
            "offer_blank" to TvWireOffer(origin, offer(""), now),
            "decision_ok" to TvWireDecision(origin, ProfileBindingDecision(requestId, true, bindingId), now),
            "decision_no" to TvWireDecision(origin, ProfileBindingDecision(requestId, false), now),
            "decision_bad_binding" to TvWireDecision(origin, ProfileBindingDecision(requestId, true, "2".repeat(32)), now),
            "handoff" to TvWireHandoff(origin, h, now),
            "handoff_second" to TvWireHandoff(origin, h2, now),
            "handoff_bad_origin" to TvWireHandoff(wrong, h, now),
            "handoff_bad_ref" to TvWireHandoff(origin, handoff("handoff-3", ProfileBindingRef(phoneId, 2, 4, "3".repeat(32))), now),
            "ok" to TvOk(TvHandle(requestId), now),
            "ok_dead" to TvOk(TvHandle("stale"), now),
            "cancel" to TvCancel(TvHandle(requestId), now),
            "cancel_dead" to TvCancel(TvHandle("stale"), now),
            "prompt_visible" to TvPromptVisible(TvHandle(requestId), resumed = true, at = now),
            "prompt_hidden" to TvPromptVisible(TvHandle(requestId), resumed = false, at = now),
            "done_lookup_ok" to TvEffectDone("e", origin, TvDone.Lookup(binding()), now),
            "done_lookup_none" to TvEffectDone("e", origin, TvDone.Lookup(null), now),
            "done_id_binding" to TvEffectDone("e", origin, TvDone.Id(IdPurpose.BINDING_ID, bindingId), now),
            "done_id_other" to TvEffectDone("e", origin, TvDone.Id(IdPurpose.HANDOFF_ID, bindingId), now),
            "done_quote" to TvEffectDone("e", origin, TvDone.QuoteSent, now),
            "done_decision" to TvEffectDone("e", origin, TvDone.DecisionSent, now),
            "done_persist_ok" to TvEffectDone("e", origin, TvDone.PersistDone(true), now),
            "done_persist_no" to TvEffectDone("e", origin, TvDone.PersistDone(false), now),
            "done_cache_ok" to TvEffectDone("e", origin, TvDone.CacheDone(true), now),
            "done_cache_no" to TvEffectDone("e", origin, TvDone.CacheDone(false), now),
            "done_host_ready" to TvEffectDone("e", origin, TvDone.HostMainReady, now),
            "done_nav_accepted" to TvEffectDone("e", origin, TvDone.NavigateAccepted("nav:1"), now),
            "done_nav_refused" to TvEffectDone("e", origin, TvDone.NavigateRefused("nav:1"), now),
            "done_tokens_won" to TvEffectDone("e", origin, TvDone.TokensInvalidated("nav:1", TokenInvalidationOutcome.WON), now),
            "done_tokens_navigating" to TvEffectDone("e", origin, TvDone.TokensInvalidated("nav:1", TokenInvalidationOutcome.NAVIGATING), now),
            "done_revoke" to TvEffectDone("e", origin, TvDone.RevokeDone(true), now),
            "done_stale" to TvEffectDone("stale", origin, TvDone.DecisionSent, now),
            "done_bad_origin" to TvEffectDone("e", wrong, TvDone.DecisionSent, now),
            "fail" to TvEffectFailed("e", origin, "IOException", now),
            "fail_stale" to TvEffectFailed("stale", origin, "IOException", now),
            "fail_bad_origin" to TvEffectFailed("e", wrong, "IOException", now),
            "consent_deadline" to TvConsentDeadline(requestId, now),
            "consent_deadline_wrong" to TvConsentDeadline("other", now),
            "launch_deadline" to TvLaunchDeadline("handoff-1", now),
            "launch_deadline_wrong" to TvLaunchDeadline("handoff-2", now),
            "effect_deadline" to TvEffectDeadline("e", origin, now),
            "ctx_main" to TvContextChanged(host(TvHostKind.MAIN), now),
            "ctx_locked" to TvContextChanged(host(s = session(profile = tvProfile.copy(locked = true))), now),
            "ctx_changed" to TvContextChanged(host(s = session(profile = ProfileSnapshot(5, "Other"))), now),
            "ctx_no_grant" to TvContextChanged(host(s = session(grant = false)), now),
            "ctx_selector" to TvContextChanged(host(s = session(eligible = false)), now),
            "ctx_pause" to TvContextChanged(host(s = session(authorized = false)), now),
            "ctx_dead" to TvContextChanged(host(s = session(auth = false)), now),
            "session_closed" to TvSessionClosed(now),
        )
    }

    private fun staleEvents(): List<Pair<String, TvEvent>> {
        val origin = originOf(session())
        val wrong = origin.copy(sessionGeneration = 8L)
        return listOf(
            "stale decision" to TvWireDecision(wrong, ProfileBindingDecision(requestId, true, bindingId), 100L),
            "stale handoff" to TvWireHandoff(wrong, handoff(), 100L),
            "stale ok" to TvOk(TvHandle("stale"), 100L),
            "stale cancel" to TvCancel(TvHandle("stale"), 100L),
            "stale done" to TvEffectDone("stale", origin, TvDone.DecisionSent, 100L),
            "stale fail" to TvEffectFailed("stale", origin, "E", 100L),
            "stale consent deadline" to TvConsentDeadline("other", 100L),
            "stale launch deadline" to TvLaunchDeadline("other", 100L),
            "stale effect deadline" to TvEffectDeadline("stale", origin, 100L),
        )
    }

    @Test
    fun matrix_every_tv_state_every_event_variant_is_accounted() {
        val phases = listOf(
            TvIdle,
            TvValidating(handoff(), ActorOrigin(phoneId, "token-1", 1L), "e"),
            consent(),
            TvAwaitHandoff(consentOp(), binding(), 60_000L),
            launching(),
            TvEnding(TvReducerLaunchOperation(handoff(), ActorOrigin(phoneId, "token-1", 1L)), binding(), "nav:1", TvEndReason.TIMEOUT),
            TvLaunched(handoff(), ActorOrigin(phoneId, "token-1", 1L)),
            TvFailed("handoff-1", ActorOrigin(phoneId, "token-1", 1L), HandoffFailure.NOT_READY),
            TvEnded(requestId, ActorOrigin(phoneId, "token-1", 1L), TvEndReason.DECLINED),
        )
        val events = allEvents()
        for (phase in phases) {
            for ((name, event) in events) {
                val before = state(phase)
                val r = TvHandoffReducer.reduce(before, event)
                assertEquals("unique ids $name", r.effects.map { it.effectId }.distinct().size, r.effects.size)
                assertTrue("bounds $name", r.effects.all { it.boundUntil >= it.at })
                assertTrue("seq $name", r.state.effectSeq >= before.effectSeq)
                if (r.effects.isEmpty()) assertEquals("no id burn $name", before.effectSeq, r.state.effectSeq)
                else assertTrue("effect seq burns $name", r.state.effectSeq > before.effectSeq)
            }
            for ((name, event) in staleEvents()) {
                val before = state(phase)
                val r = TvHandoffReducer.reduce(before, event)
                assertEquals("stale state $name", before, r.state)
                assertTrue("stale no effects $name", r.effects.isEmpty())
            }
        }
    }

    @Test
    fun idle_offer_flow_dual_approval_either_order_exactly_one_persist_ack_after_durable() {
        val s = session(); val origin = originOf(s)
        val idle = state(TvIdle)
        val offered = TvHandoffReducer.reduce(idle, TvWireOffer(origin, offer(), 100L))
        val c = offered.state.phase as TvConsenting
        assertEquals(TvConsentSubphase.NEW_BINDING_ID, c.subphase)
        assertEquals(100L + PROFILE_CONSENT_TIMEOUT_MS, c.consentDeadlineMs)
        val newId = offered.effects.single() as TvNewId
        assertEquals(IdPurpose.BINDING_ID, newId.purpose)
        assertEquals(100L + ACTOR_EFFECT_BOUND_MS, newId.boundUntil)

        val idDone = TvHandoffReducer.reduce(offered.state, TvEffectDone(newId.effectId, origin, TvDone.Id(IdPurpose.BINDING_ID, bindingId), 101L))
        assertEquals(TvConsentSubphase.SENDING_QUOTE, (idDone.state.phase as TvConsenting).subphase)
        val quote = idDone.effects.single() as TvSendQuote
        assertEquals(bindingId, quote.quote.bindingId)
        val quoteDone = TvHandoffReducer.reduce(idDone.state, TvEffectDone(quote.effectId, origin, TvDone.QuoteSent, 102L))
        val prompted = TvHandoffReducer.reduce(quoteDone.state, TvPromptVisible(TvHandle(requestId), resumed = true, at = 103L))
        val tvFirst = TvHandoffReducer.reduce(prompted.state, TvOk(TvHandle(requestId), 104L))
        assertTrue((tvFirst.state.phase as TvConsenting).tvApproved)
        assertTrue(tvFirst.effects.isEmpty())
        val both = TvHandoffReducer.reduce(tvFirst.state, TvWireDecision(origin, ProfileBindingDecision(requestId, true, bindingId), 105L))
        assertEquals(1, both.effects.count { it is TvPersistBinding })
        val phoneFirst = TvHandoffReducer.reduce(prompted.state, TvWireDecision(origin, ProfileBindingDecision(requestId, true, bindingId), 104L))
        val tvSecond = TvHandoffReducer.reduce(phoneFirst.state, TvOk(TvHandle(requestId), 105L))
        assertEquals(1, tvSecond.effects.count { it is TvPersistBinding })
        val dup = TvHandoffReducer.reduce(both.state, TvOk(TvHandle(requestId), 106L))
        assertTrue(dup.effects.isEmpty())

        val persist = both.effects.single() as TvPersistBinding
        val persistDone = TvHandoffReducer.reduce(both.state, TvEffectDone(persist.effectId, origin, TvDone.PersistDone(true), 106L))
        assertTrue(persistDone.state.phase is TvAwaitHandoff)
        val ack = persistDone.effects.single() as TvSendDecision
        assertTrue(ack.decision.approved)
        assertEquals(bindingId, ack.decision.bindingId)
        val dupDone = TvHandoffReducer.reduce(persistDone.state, TvEffectDone(persist.effectId, origin, TvDone.PersistDone(true), 107L))
        assertTrue(dupDone.effects.isEmpty())

        val declined = TvHandoffReducer.reduce(prompted.state, TvWireDecision(origin, ProfileBindingDecision(requestId, false), 105L))
        assertTrue(declined.state.phase is TvEnded)
        assertTrue(declined.effects.none { it is TvPersistBinding })
        val cancel = TvHandoffReducer.reduce(prompted.state, TvCancel(TvHandle(requestId), 105L))
        assertTrue(cancel.state.phase is TvEnded)
        assertTrue(cancel.effects.single() is TvSendDecision)
        val unrendered = TvHandoffReducer.reduce(quoteDone.state, TvOk(TvHandle(requestId), 104L))
        assertTrue(unrendered.state.phase is TvConsenting)
        assertTrue(unrendered.effects.isEmpty())
    }

    @Test
    fun persist_deadline_or_disconnect_never_acks_or_launches_from_late_completion() {
        val s = session(); val origin = originOf(s)
        val op = consentOp()
        val c = TvConsenting(op, TvConsentSubphase.PERSISTING, bindingId, phoneApproved = true, tvApproved = true,
            phoneDecision = ProfileBindingDecision(requestId, true, bindingId),
            tvDecision = ProfileBindingDecision(requestId, true, bindingId), consentDeadlineMs = 60_000L)
        val pend = state(c, effects = mapOf("p" to TvInFlight.Persist))
        val timeout = TvHandoffReducer.reduce(pend, TvConsentDeadline(requestId, 60_000L))
        assertTrue(timeout.state.phase is TvEnded)
        assertEquals(TvEndReason.CONSENT_TIMEOUT, (timeout.state.phase as TvEnded).reason)
        assertTrue(timeout.effects.single() is TvSendDecision)
        val late = TvHandoffReducer.reduce(timeout.state, TvEffectDone("p", origin, TvDone.PersistDone(true), 60_001L))
        assertTrue(late.effects.isEmpty())
        assertEquals(timeout.state.phase, late.state.phase)
        val disconnect = TvHandoffReducer.reduce(pend, TvSessionClosed(60_000L))
        assertTrue(disconnect.state.phase is TvEnded)
        val late2 = TvHandoffReducer.reduce(disconnect.state, TvEffectDone("p", origin, TvDone.PersistDone(true), 60_001L))
        assertTrue(late2.effects.isEmpty())
        val failedPersist = TvHandoffReducer.reduce(pend, TvEffectDone("p", origin, TvDone.PersistDone(false), 60_000L))
        assertTrue(failedPersist.state.phase is TvFailed)
        val decisions = failedPersist.effects.filterIsInstance<TvSendDecision>()
        assertTrue(decisions.none { it.decision.approved })
        assertTrue(failedPersist.effects.none { it is TvNewToken || it is TvNavigate })
    }

    @Test
    fun validating_handoff_uses_store_gate_and_lookup_failure_is_bounded() {
        val s = session(); val origin = originOf(s); val h = handoff()
        val idle = state(TvIdle)
        val validating = TvHandoffReducer.reduce(idle, TvWireHandoff(origin, h, 100L))
        val lookup = validating.effects.single() as TvLookupBinding
        assertTrue(validating.state.phase is TvValidating)
        assertEquals(100L + ACTOR_EFFECT_BOUND_MS, lookup.boundUntil)

        val ok = TvHandoffReducer.reduce(validating.state, TvEffectDone(lookup.effectId, origin, TvDone.Lookup(binding()), 110L))
        val launch = ok.state.phase as TvLaunching
        assertEquals(110L + PROFILE_PLAY_START_TIMEOUT_MS, launch.launchDeadlineMs)
        assertTrue(ok.effects.any { it is TvNewToken })
        assertTrue(ok.effects.any { it is TvCacheWrite })
        assertTrue(ok.effects.any { it is TvSendStatus && it.status.state == HandoffState.RECEIVED })
        assertEquals(1, ok.effects.count { it is TvNewToken })

        val none = TvHandoffReducer.reduce(validating.state, TvEffectDone(lookup.effectId, origin, TvDone.Lookup(null), 110L))
        assertTrue(none.state.phase is TvIdle)
        val rejected = none.effects.filterIsInstance<TvSendStatus>().single()
        assertEquals(HandoffState.REJECTED, rejected.status.state)
        assertEquals(HandoffReason.profile_mismatch, rejected.status.reason)

        val mismatch = TvHandoffReducer.reduce(
            validating.state,
            TvEffectDone(lookup.effectId, origin, TvDone.Lookup(binding().copy(bindingId = "4".repeat(32))), 110L),
        )
        assertTrue(mismatch.state.phase is TvIdle)
        assertTrue(mismatch.effects.any { it is TvRevokeBinding })

        val second = TvHandoffReducer.reduce(validating.state, TvWireHandoff(origin, handoff("handoff-2"), 105L))
        assertTrue(second.state.phase is TvValidating)
        val busy = second.effects.single() as TvSendStatus
        assertEquals(HandoffReason.busy, busy.status.reason)
        assertEquals("handoff-2", busy.status.id)

        val failed = TvHandoffReducer.reduce(validating.state, TvEffectFailed(lookup.effectId, origin, "IOException", 110L))
        assertTrue(failed.state.phase is TvFailed)
        assertTrue(failed.effects.any { it is TvSendStatus && it.status.state == HandoffState.REJECTED })
        val bounded = TvHandoffReducer.reduce(validating.state, TvEffectDeadline(lookup.effectId, origin, 110L))
        assertTrue(bounded.state.phase is TvFailed)
    }

    @Test
    fun await_handoff_keeps_remaining_consent_and_launch_deadline_starts_at_validated_acceptance() {
        val s = session(); val origin = originOf(s); val op = consentOp(); val h = handoff()
        val await = state(TvAwaitHandoff(op, binding(), 60_000L))
        val early = TvHandoffReducer.reduce(await, TvConsentDeadline(requestId, 59_999L))
        assertTrue(early.state.phase is TvAwaitHandoff)
        assertTrue(early.effects.isEmpty())
        val timeout = TvHandoffReducer.reduce(await, TvConsentDeadline(requestId, 60_000L))
        assertTrue(timeout.state.phase is TvEnded)
        assertEquals(TvEndReason.CONSENT_TIMEOUT, (timeout.state.phase as TvEnded).reason)
        assertTrue(timeout.effects.isEmpty())

        val accepted = TvHandoffReducer.reduce(await, TvWireHandoff(origin, h, 90_000L))
        val launch = accepted.state.phase as TvLaunching
        assertEquals(90_000L + PROFILE_PLAY_START_TIMEOUT_MS, launch.launchDeadlineMs)
        assertTrue(accepted.effects.any { it is TvNewToken })
        assertTrue(accepted.effects.any { it is TvCacheWrite })
        val foreign = TvHandoffReducer.reduce(await, TvWireHandoff(origin, handoff("h2", ProfileBindingRef(phoneId, 2, 4, "3".repeat(32))), 90_000L))
        assertTrue(foreign.state.phase is TvAwaitHandoff)
        assertTrue(foreign.effects.single() is TvSendStatus)
        val declinedOffer = TvHandoffReducer.reduce(await, TvWireOffer(origin, offer("req-2"), 90_000L))
        assertTrue(declinedOffer.state.phase is TvAwaitHandoff)
        assertTrue(declinedOffer.effects.single() is TvSendDecision)
        val wrongDeadline = TvHandoffReducer.reduce(await, TvLaunchDeadline(h.id, 90_000L))
        assertTrue(wrongDeadline.effects.isEmpty())
    }

    @Test
    fun launching_cache_transition_navigation_token_and_accepted_nav_never_fails() {
        val s = session(); val origin = originOf(s); val launch = launching(cache = false, navigate = false)
        val base = state(launch)
        val cacheDone = TvHandoffReducer.reduce(base, TvEffectDone("e-cache", origin, TvDone.CacheDone(true), 100L))
        assertEquals(base.phase, cacheDone.state.phase) // unknown effectId stale
        val actual = state(launch, effects = mapOf("e-cache" to TvInFlight.CacheWrite, "e-nav" to TvInFlight.Navigate("nav:1")))
        val doneCache = TvHandoffReducer.reduce(actual, TvEffectDone("e-cache", origin, TvDone.CacheDone(true), 110L))
        assertTrue((doneCache.state.phase as TvLaunching).cacheDone)
        val nav = doneCache.effects.single() as TvNavigate
        assertEquals("nav:1", nav.navRef)
        val withNav = doneCache.state

        val accepted = TvHandoffReducer.reduce(withNav, TvEffectDone("e-nav-check", origin, TvDone.NavigateAccepted("nav:1"), 120L))
        // accepted completion matched by navRef even if effect id was not stored; handled specially
        assertTrue(accepted.state.phase is TvLaunched)
        val clear = accepted.effects.filterIsInstance<TvClearNavToken>().single()
        assertFalse(clear.discardTemporaryGenerator)
        assertTrue(accepted.effects.any { it is TvSendStatus && it.status.state == HandoffState.STARTED })
        val duplicate = TvHandoffReducer.reduce(accepted.state, TvEffectDone("e-nav-check", origin, TvDone.NavigateAccepted("nav:1"), 121L))
        assertTrue(duplicate.effects.isEmpty())

        val settings = state(launching(hostKind = TvHostKind.SETTINGS))
        val withTransition = TvHandoffReducer.reduce(settings, TvWireHandoff(origin, handoff(), 100L)) // active busy preserves
        assertTrue(withTransition.state.phase is TvLaunching)
        // settings launchFromBound emits transition effect
        val acceptedSettings = TvHandoffReducer.reduce(state(TvAwaitHandoff(consentOp(), binding(), 60_000L)),
            TvWireHandoff(origin, handoff(), 90_000L))
        val settingsPhase = acceptedSettings.state.phase as TvLaunching
        // host is MAIN in default fixture; build settings awaiting explicitly
        val settingsAwait = state(TvAwaitHandoff(consentOp(), binding(), 60_000L), host(TvHostKind.SETTINGS))
        val settingsLaunch = TvHandoffReducer.reduce(settingsAwait, TvWireHandoff(origin, handoff(), 90_000L))
        assertTrue(settingsLaunch.effects.any { it is TvTransitionSettingsToMain })
        val settingsL = settingsLaunch.state.phase as TvLaunching
        assertFalse(settingsL.mainReady)
        val contextMain = TvHandoffReducer.reduce(settingsLaunch.state, TvContextChanged(host(TvHostKind.MAIN), 95_000L))
        assertTrue(contextMain.state.phase is TvLaunching)
        assertEquals(settingsL.launchDeadlineMs, (contextMain.state.phase as TvLaunching).launchDeadlineMs)
        val transId = (settingsLaunch.effects.single { it is TvTransitionSettingsToMain }).effectId
        val transDone = TvHandoffReducer.reduce(settingsLaunch.state, TvEffectDone(transId, origin, TvDone.HostMainReady, 95_001L))
        // mainReady true but ctx still SETTINGS until trusted context update; no navigate before Main ctx
        assertTrue(transDone.effects.none { it is TvNavigate })

        // Ending race: token invalidated wins -> Failed/Ended, no STARTED; late refused clears once only.
        val ending = TvHandoffReducer.reduce(withNav, TvLaunchDeadline(launch.op.handoff.id, 20_000L))
        val endingPhase = ending.state.phase as TvEnding
        val inv = ending.effects.single { it is TvInvalidateToken } as TvInvalidateToken
        assertEquals("nav:1", inv.navRef)
        val won = TvHandoffReducer.reduce(ending.state, TvEffectDone(inv.effectId, origin, TvDone.TokensInvalidated("nav:1", TokenInvalidationOutcome.WON), 20_001L))
        assertTrue(won.state.phase is TvFailed || won.state.phase is TvEnded)
        val cleared = won.effects.filterIsInstance<TvClearNavToken>().single()
        assertTrue(cleared.discardTemporaryGenerator)
        assertTrue(won.effects.none { it is TvSendStatus && it.status.state == HandoffState.STARTED })
        val lateRefused = TvHandoffReducer.reduce(won.state, TvEffectDone("e-nav", origin, TvDone.NavigateRefused("nav:1"), 20_002L))
        assertTrue(lateRefused.effects.isEmpty())

        // Ending race: navigation accepted wins even after disconnect -> Launched, never Failed.
        val disconnected = TvHandoffReducer.reduce(withNav, TvSessionClosed(20_000L))
        assertTrue(disconnected.state.phase is TvEnding)
        val inv2 = disconnected.effects.filterIsInstance<TvInvalidateToken>().single()
        val navBefore = TvHandoffReducer.reduce(disconnected.state, TvEffectDone(inv2.effectId, origin, TvDone.TokensInvalidated("nav:1", TokenInvalidationOutcome.NAVIGATING), 20_001L))
        assertTrue(navBefore.state.phase is TvEnding)
        val acceptedAfter = TvHandoffReducer.reduce(navBefore.state, TvEffectDone("e-nav", origin, TvDone.NavigateAccepted("nav:1"), 20_002L))
        assertTrue(acceptedAfter.state.phase is TvLaunched)
        val clearAcc = acceptedAfter.effects.filterIsInstance<TvClearNavToken>().single()
        assertFalse(clearAcc.discardTemporaryGenerator)
        assertTrue(acceptedAfter.effects.none { it is TvSendStatus && it.status.state == HandoffState.STARTED })

        // NavigateRefused clears once and never Launched.
        val refused = TvHandoffReducer.reduce(navBefore.state, TvEffectDone("e-nav", origin, TvDone.NavigateRefused("nav:1"), 20_002L))
        assertTrue(refused.state.phase is TvFailed)
        val clearRef = refused.effects.filterIsInstance<TvClearNavToken>().single()
        assertTrue(clearRef.discardTemporaryGenerator)
        val refusedAgain = TvHandoffReducer.reduce(refused.state, TvEffectDone("e-nav", origin, TvDone.NavigateRefused("nav:1"), 20_003L))
        assertTrue(refusedAgain.effects.isEmpty())
    }

    @Test
    fun disconnect_gate_busy_and_new_operation_guards_per_state() {
        val s = session(); val origin = originOf(s)
        val await = TvAwaitHandoff(consentOp(), binding(), 60_000L)
        val launch = launching(cache = true, navigate = false)
        val phases = listOf(TvIdle, consent(), await, launch)
        for (p in phases) {
            val disconnected = TvHandoffReducer.reduce(state(p), TvSessionClosed(100L))
            when (p) {
                is TvConsenting, is TvAwaitHandoff -> assertTrue(disconnected.state.phase is TvEnded)
                is TvLaunching -> assertTrue(disconnected.state.phase is TvEnding)
                else -> assertTrue(disconnected.state.phase is TvIdle)
            }
            if (p is TvLaunching) assertTrue(disconnected.effects.single() is TvInvalidateToken)
        }
        // launching active second op busy/decline, no new phase
        val busy = TvHandoffReducer.reduce(state(launch), TvWireHandoff(origin, handoff("h2"), 100L))
        assertTrue(busy.state.phase is TvLaunching)
        assertEquals(HandoffReason.busy, (busy.effects.single() as TvSendStatus).status.reason)
        val offerBusy = TvHandoffReducer.reduce(state(launch), TvWireOffer(origin, offer("req-2"), 100L))
        assertTrue(offerBusy.state.phase is TvLaunching)
        assertTrue(offerBusy.effects.single() is TvSendDecision)
        assertEquals(false, (offerBusy.effects.single() as TvSendDecision).decision.approved)
        // Ending refuses new op and keeps pending invalidation/new-op busy
        val ending = TvHandoffReducer.reduce(state(launch), TvLaunchDeadline(launch.op.handoff.id, 10_000L))
        val inEnding = TvHandoffReducer.reduce(ending.state, TvWireHandoff(origin, handoff("h2"), 100L))
        assertTrue(inEnding.state.phase is TvEnding)
        assertEquals(HandoffReason.busy, (inEnding.effects.single() as TvSendStatus).status.reason)
        val offerEnding = TvHandoffReducer.reduce(ending.state, TvWireOffer(origin, offer("req-3"), 100L))
        assertTrue(offerEnding.state.phase is TvEnding)
        assertTrue(offerEnding.effects.single() is TvSendDecision)
        // past terminal can accept new op
        val failed = TvHandoffReducer.reduce(ending.state, TvEffectDone("e", origin, TvDone.TokensInvalidated("nav:1", TokenInvalidationOutcome.WON), 20_000L))
        val invDone = if (failed.state.phase is TvEnding) {
            // state Ending with invalidation watched? won resolves immediately here
            failed
        } else failed
        val fresh = TvHandoffReducer.reduce(invDone.state, TvWireHandoff(origin, handoff("new"), 30_000L))
        assertTrue(fresh.state.phase is TvValidating)
        // gate variants during consent end prelaunch + revoke on profile change/lock
        val locked = TvHandoffReducer.reduce(state(consent()), TvContextChanged(host(s = session(profile = tvProfile.copy(locked = true))), 100L))
        assertTrue(locked.state.phase is TvEnded)
        assertTrue(locked.effects.any { it is TvRevokeBinding })
        val noGrant = TvHandoffReducer.reduce(state(consent()), TvContextChanged(host(s = session(grant = false)), 100L))
        assertTrue(noGrant.state.phase is TvEnded)
        val selector = TvHandoffReducer.reduce(state(await), TvContextChanged(host(s = session(eligible = false)), 100L))
        assertTrue(selector.state.phase is TvEnded)
        // pause-out during launching ends with invalidation
        val pausedLaunch = TvHandoffReducer.reduce(state(launch), TvContextChanged(host(s = session(authorized = false)), 100L))
        assertTrue(pausedLaunch.state.phase is TvEnding)
        assertTrue(pausedLaunch.effects.single() is TvInvalidateToken)
        // Launched disconnect stays never Failed and clears handled op to Idle
        val launched = TvLaunched(handoff(), origin)
        val closed = TvHandoffReducer.reduce(state(launched), TvSessionClosed(100L))
        assertTrue(closed.state.phase is TvIdle)
        assertTrue(closed.effects.isEmpty())
    }

    @Test
    fun emit_commands_are_not_completion_events_and_temporary_clear_flags_are_exact() {
        val s = session(); val origin = originOf(s); val launch = launching(cache = true, navigate = false)
        val l = state(launch, effects = mapOf("e-cache" to TvInFlight.CacheWrite))
        val done = TvHandoffReducer.reduce(l, TvEffectDone("e-cache", origin, TvDone.CacheDone(true), 100L))
        assertTrue(done.effects.single() is TvNavigate)
        assertTrue(done.effects.none { it is TvDone })
        val navRef = (done.state.phase as TvLaunching).navRef
        assertNotNull(navRef)
        val accepted = TvHandoffReducer.reduce(done.state, TvEffectDone("e", origin, TvDone.NavigateAccepted(navRef), 101L))
        assertTrue(accepted.state.phase is TvLaunched)
        assertFalse(accepted.effects.filterIsInstance<TvClearNavToken>().single().discardTemporaryGenerator)
        val refused = TvHandoffReducer.reduce(done.state, TvEffectDone("e", origin, TvDone.NavigateRefused(navRef), 101L))
        assertTrue(refused.state.phase is TvFailed)
        assertTrue(refused.effects.filterIsInstance<TvClearNavToken>().single().discardTemporaryGenerator)
        assertTrue((done.state.phase as TvLaunching).navigateEmitted)
    }
}
