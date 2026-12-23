package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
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

    private fun session(profile: ProfileSnapshot? = tvProfile, auth: Boolean = true, pinned: Boolean = true,
                        grant: Boolean = true, eligible: Boolean = true, authorized: Boolean = true) =
        ProfileBindingSessionContext(
            authenticatedPeerId = phoneId, localDeviceId = tvId, sessionToken = "token-1",
            sessionGeneration = 1L, pinned = pinned, authenticated = auth, playGranted = grant,
            eligibleLocalHost = eligible, localAuthorized = authorized, localProfile = profile,
            localDeviceName = "Living Room TV",
        )
    private fun ctx(kind: TvHostKind = TvHostKind.MAIN, instance: Long = 1L,
                    s: ProfileBindingSessionContext = session()) = TvHostContext(s, kind, instance)
    private fun handoff(id: String = "handoff-1", ref: ProfileBindingRef = ProfileBindingRef(2, 4, bindingId)) = Handoff(
        id = id, leaseGen = 0, profile = ref,
        header = WireHeader("PlaceholderProvider", "https://media.example/watch", WireMediaType.Movie, "Placeholder Show", null, 42),
        episode = WireEpisode("Placeholder Show", null, null, 1, null, null, "data", "PlaceholderProvider", 1001, 0, 0L, 0L, null, WireMediaType.Movie, 2001, WireWatchState.None),
        links = emptyList(), subs = emptyList(), preferredLink = null, startPositionMs = null,
    )
    private fun binding() = ProfileBinding(phoneId, 2, 4, phoneProfile.profileName, tvProfile.profileName, bindingId)
    private fun offer(id: String = requestId) = ProfileBindingOffer(id, 2, phoneProfile.profileName, "Pixel 9")
    private fun consentOp(actorId: Long = 1L, request: String = requestId, c: TvHostContext = ctx()) =
        TvConsentOperation(actorId, request, offer(request), phoneProfile, tvProfile, "Living Room TV", c.origin())
    private fun launchOp(actorId: Long = 1L, h: Handoff = handoff(), c: TvHostContext = ctx()) =
        TvReducerLaunchOperation(actorId, h, c.origin())
    private fun pending(kind: TvInFlight, bound: Long = 11_000L) = TvPendingEffect(kind, bound)

    private data class Fixture(val name: String, val state: TvActorState, val actorOpId: Long)
    private fun fixture(name: String, phase: TvPhase, c: TvHostContext = ctx(), actorOpId: Long = 1L,
                        inFlight: Map<String, TvPendingEffect> = emptyMap(), nextOp: Long = 10L) =
        Fixture(name, TvActorState(c, phase, inFlight, 50L, nextOp), actorOpId)

    private fun buildFixtures(): List<Fixture> {
        val c = ctx(); val s = ctx(TvHostKind.SETTINGS)
        val op = consentOp(1, requestId, c)
        val b = binding()
        val h0 = handoff()
        val consentNew = TvConsenting(op, TvConsentSubphase.NEW_BINDING_ID, bindingId = null, consentDeadlineMs = 60_000L)
        val consentQuote = TvConsenting(op, TvConsentSubphase.SENDING_QUOTE, bindingId = bindingId, consentDeadlineMs = 60_000L)
        val consentAwait = TvConsenting(op, TvConsentSubphase.AWAITING_DECISIONS, bindingId = bindingId,
            promptRendered = true, promptResumed = true, consentDeadlineMs = 60_000L)
        val consentLocalOk = consentAwait.copy(phoneApproved = true, phoneDecision = ProfileBindingDecision(requestId, true, bindingId))
        val consentPersist = consentAwait.copy(subphase = TvConsentSubphase.PERSISTING,
            phoneApproved = true, phoneDecision = ProfileBindingDecision(requestId, true, bindingId),
            tvApproved = true, tvDecision = ProfileBindingDecision(requestId, true, bindingId))
        val launchCtx = c
        val launchCaching = TvLaunching(launchOp(1, h0, launchCtx), b, "nav-1", 100_000L, cacheDone = false, mainReady = true, navigateEmitted = false)
        val launchNav = launchCaching.copy(cacheDone = true, navigateEmitted = true)
        val launchSettings = TvLaunching(launchOp(1, h0, s), b, "nav-1", 100_000L, cacheDone = false, mainReady = false, navigateEmitted = false)
        val endingInv = TvEnding(launchOp(1, h0, c), b, "nav-1", TvEndReason.TIMEOUT)
        val endingNav = endingInv.copy()
        val endingAwait = endingInv.copy(outcome = TokenInvalidationOutcome.NAVIGATING)
        return listOf(
            fixture("Idle", TvIdle, actorOpId = 0L),
            fixture("Validating", TvValidating(h0, 1L, c.origin(), "tv-1"), c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.Lookup))),
            fixture("ConsentingNewBinding", consentNew, c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.NewId(IdPurpose.BINDING_ID)))),
            fixture("ConsentingSendQuote", consentQuote, c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.SendQuote))),
            fixture("ConsentingAwaitDecisions", consentAwait, c),
            fixture("ConsentingAwaitLocalOk", consentLocalOk, c),
            fixture("ConsentingPersist", consentPersist, c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.Persist))),
            fixture("AwaitHandoff", TvAwaitHandoff(consentOp(1, requestId, c), b, 60_000L), c),
            fixture("LaunchingCaching", launchCaching, c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.CacheWrite))),
            fixture("LaunchingNavigate", launchNav, c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.Navigate("nav-1")))),
            fixture("LaunchingSettings", launchSettings, s,
                inFlight = mapOf("tv-cache" to pending(TvInFlight.CacheWrite), "tv-trans" to pending(TvInFlight.TransitionSettings))),
            fixture("EndingInvalidating", endingInv, c,
                inFlight = mapOf("tv-1" to pending(TvInFlight.InvalidateToken("nav-1")))),
            fixture("EndingNavigating", endingNav, c,
                inFlight = mapOf("tv-nav" to pending(TvInFlight.Navigate("nav-1")), "tv-inv" to pending(TvInFlight.InvalidateToken("nav-1")))),
            fixture("EndingAwaitNav", endingAwait, c,
                inFlight = mapOf("tv-nav" to pending(TvInFlight.Navigate("nav-1")))),
            fixture("Launched", TvLaunched(h0, c.origin(), 1L), c),
            fixture("Failed", TvFailed(h0.id, c.origin(), 1L, HandoffFailure.NOT_READY), c),
            fixture("Ended", TvEnded(requestId, c.origin(), 1L, TvEndReason.DECLINED), c),
        )
    }

    private fun pTag(p: TvPhase): String = when (p) {
        TvIdle -> "Idle"
        is TvValidating -> "Validating"
        is TvConsenting -> "Consenting:${p.subphase.name}"
        is TvAwaitHandoff -> "AwaitHandoff"
        is TvLaunching -> "Launching:cache=${p.cacheDone}:main=${p.mainReady}:nav=${p.navigateEmitted}"
        is TvEnding -> "Ending:${p.reason.name}:${p.outcome?.name ?: "-"}"
        is TvLaunched -> "Launched"
        is TvFailed -> "Failed"
        is TvEnded -> "Ended:${p.reason?.name ?: "-"}"
        is TvUnknown -> "Unknown:${p.reason?.name ?: "-"}"
    }
    private fun eTag(e: TvEffect): String = when (e) {
        is TvSafeLog -> "SafeLog"
        is TvLookupBinding -> "Lookup"
        is TvNewId -> "NewId:${e.purpose.name}"
        is TvSendQuote -> "Quote"
        is TvSendDecision -> "Decision:${e.decision.approved}"
        is TvPersistBinding -> "Persist"
        is TvRevokeBinding -> "Revoke"
        is TvNewToken -> "NewToken"
        is TvInvalidateToken -> "InvalidateToken"
        is TvClearNavToken -> "ClearNav:${e.discardTemporaryGenerator}"
        is TvCacheWrite -> "Cache"
        is TvTransitionSettingsToMain -> "Transition"
        is TvNavigate -> "Navigate"
        is TvSendStatus -> "Status:${e.status.state.name}:${e.status.reason?.name ?: "-"}"
    }

    private val allEventNames = listOf(
        "OfferNew", "OfferBadOrigin", "DecisionApproved", "DecisionDeclined", "DecisionWrongBinding", "DecisionBadOrigin",
        "HandoffNew", "HandoffSecond", "HandoffBadOrigin", "PromptVisible", "Ok", "Cancel", "OkStaleOrigin", "CancelStaleOp",
        "DoneLookup", "DoneLookupNone", "DoneNewId", "DoneQuote", "DonePersistTrue", "DonePersistFalse",
        "DoneCacheTrue", "DoneCacheFalse", "DoneTransition", "DoneNavAccepted", "DoneNavRefused",
        "DoneTokensWon", "DoneTokensNavigating", "DoneWrongKind", "DoneStaleId", "DoneForeignOrigin",
        "FailedLookup", "FailedNewId", "FailedQuote", "FailedPersist", "FailedCache", "FailedTransition",
        "FailedNavigate", "FailedInvalidate", "FailedStale", "FailedForeignOrigin",
        "DeadlineConsent", "DeadlineConsentEarly", "DeadlineConsentForeign", "DeadlineLaunch", "DeadlineLaunchEarly", "DeadlineLaunchForeign",
        "DeadlineLookup", "DeadlineNewId", "DeadlineQuote", "DeadlinePersist", "DeadlineCache", "DeadlineTransition",
        "DeadlineNavigate", "DeadlineInvalidate", "DeadlineEarly", "DeadlineStale",
        "CtxSame", "HostMain", "ProfileLocked", "ProfileSwitch", "SessionClosed", "GrantLoss", "Selector", "Pause",
    )

    private fun activePhase(p: TvPhase): Boolean = p is TvValidating || p is TvConsenting || p is TvAwaitHandoff || p is TvLaunching || p is TvEnding

    private fun eventsFor(f: Fixture): List<Pair<String, TvEvent>> {
        val c = f.state.ctx ?: ctx()
        val origin = c.origin()
        val badOrigin = origin.copy(sessionInstanceId = origin.sessionInstanceId + 9)
        val activeId = if (activePhase(f.state.phase)) 1L else 0L
        val oldId = f.actorOpId
        val at = 20_000L
        val bindingIdOther = "3".repeat(32)
        fun pid(match: (TvInFlight) -> Boolean): String =
            f.state.inFlight.entries.firstOrNull { match(it.value.kind) }?.key ?: "missing"
        fun bound(match: (TvInFlight) -> Boolean): Long =
            f.state.inFlight.entries.firstOrNull { match(it.value.kind) }?.value?.boundUntil ?: 11_000L
        val firstEntry = f.state.inFlight.entries.firstOrNull()
        val firstId = firstEntry?.key ?: "missing"
        val firstBound = firstEntry?.value?.boundUntil ?: 11_000L
        val wrongDone: TvDone = if (firstEntry?.value?.kind is TvInFlight.Lookup) TvDone.QuoteSent
            else TvDone.Lookup(null)
        val events = arrayListOf(
            "OfferNew" to TvWireOffer(origin, activeId, offer("req-2"), at),
            "OfferBadOrigin" to TvWireOffer(badOrigin, activeId, offer("req-2"), at),
            "DecisionApproved" to TvWireDecision(origin, 1L, ProfileBindingDecision(requestId, true, bindingId), at),
            "DecisionDeclined" to TvWireDecision(origin, 1L, ProfileBindingDecision(requestId, false), at),
            "DecisionWrongBinding" to TvWireDecision(origin, 1L, ProfileBindingDecision(requestId, true, "2".repeat(32)), at),
            "DecisionBadOrigin" to TvWireDecision(badOrigin, 1L, ProfileBindingDecision(requestId, true, bindingId), at),
            "HandoffNew" to TvWireHandoff(origin, activeId, handoff(), at),
            "HandoffSecond" to TvWireHandoff(origin, activeId, handoff("handoff-2", ProfileBindingRef(2, 4, bindingIdOther)), at),
            "HandoffBadOrigin" to TvWireHandoff(badOrigin, activeId, handoff(), at),
            "PromptVisible" to TvPromptVisible(TvHandle(origin, if (activePhase(f.state.phase)) 1L else oldId), true, at),
            "Ok" to TvOk(TvHandle(origin, 1L), at),
            "Cancel" to TvCancel(TvHandle(origin, 1L), at),
            "OkStaleOrigin" to TvOk(TvHandle(badOrigin, 1L), at),
            "CancelStaleOp" to TvCancel(TvHandle(origin, 99L), at),
            "DoneLookup" to TvEffectDone(pid { it is TvInFlight.Lookup }, origin, 1L, TvDone.Lookup(binding()), at),
            "DoneLookupNone" to TvEffectDone(pid { it is TvInFlight.Lookup }, origin, 1L, TvDone.Lookup(null), at),
            "DoneNewId" to TvEffectDone(pid { it is TvInFlight.NewId }, origin, 1L, TvDone.Id(IdPurpose.BINDING_ID, bindingId), at),
            "DoneQuote" to TvEffectDone(pid { it === TvInFlight.SendQuote }, origin, 1L, TvDone.QuoteSent, at),
            "DonePersistTrue" to TvEffectDone(pid { it === TvInFlight.Persist }, origin, 1L, TvDone.PersistDone(true), at),
            "DonePersistFalse" to TvEffectDone(pid { it === TvInFlight.Persist }, origin, 1L, TvDone.PersistDone(false), at),
            "DoneCacheTrue" to TvEffectDone(pid { it === TvInFlight.CacheWrite }, origin, 1L, TvDone.CacheDone(true), at),
            "DoneCacheFalse" to TvEffectDone(pid { it === TvInFlight.CacheWrite }, origin, 1L, TvDone.CacheDone(false), at),
            "DoneTransition" to TvEffectDone(pid { it === TvInFlight.TransitionSettings }, origin, 1L, TvDone.HostMainReady, at),
            "DoneNavAccepted" to TvEffectDone(pid { it is TvInFlight.Navigate }, origin, 1L, TvDone.NavigateAccepted("nav-1"), at),
            "DoneNavRefused" to TvEffectDone(pid { it is TvInFlight.Navigate }, origin, 1L, TvDone.NavigateRefused("nav-1"), at),
            "DoneTokensWon" to TvEffectDone(pid { it is TvInFlight.InvalidateToken }, origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.WON), at),
            "DoneTokensNavigating" to TvEffectDone(pid { it is TvInFlight.InvalidateToken }, origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.NAVIGATING), at),
            "DoneWrongKind" to TvEffectDone(firstId, origin, 1L, wrongDone, at),
            "DoneStaleId" to TvEffectDone("stale", origin, 1L, TvDone.QuoteSent, at),
            "DoneForeignOrigin" to TvEffectDone(firstId, badOrigin, 1L, TvDone.QuoteSent, at),
            "FailedLookup" to TvEffectFailed(pid { it is TvInFlight.Lookup }, origin, 1L, "E", at),
            "FailedNewId" to TvEffectFailed(pid { it is TvInFlight.NewId }, origin, 1L, "E", at),
            "FailedQuote" to TvEffectFailed(pid { it === TvInFlight.SendQuote }, origin, 1L, "E", at),
            "FailedPersist" to TvEffectFailed(pid { it === TvInFlight.Persist }, origin, 1L, "E", at),
            "FailedCache" to TvEffectFailed(pid { it === TvInFlight.CacheWrite }, origin, 1L, "E", at),
            "FailedTransition" to TvEffectFailed(pid { it === TvInFlight.TransitionSettings }, origin, 1L, "E", at),
            "FailedNavigate" to TvEffectFailed(pid { it is TvInFlight.Navigate }, origin, 1L, "E", at),
            "FailedInvalidate" to TvEffectFailed(pid { it is TvInFlight.InvalidateToken }, origin, 1L, "E", at),
            "FailedStale" to TvEffectFailed("stale", origin, 1L, "E", at),
            "FailedForeignOrigin" to TvEffectFailed(firstId, badOrigin, 1L, "E", at),
            "DeadlineConsent" to TvConsentDeadline(origin, 1L, 61_000L),
            "DeadlineConsentEarly" to TvConsentDeadline(origin, 1L, 59_999L),
            "DeadlineConsentForeign" to TvConsentDeadline(origin, 99L, 61_000L),
            "DeadlineLaunch" to TvLaunchDeadline(origin, 1L, "handoff-1", 101_000L),
            "DeadlineLaunchEarly" to TvLaunchDeadline(origin, 1L, "handoff-1", 99_999L),
            "DeadlineLaunchForeign" to TvLaunchDeadline(origin, 99L, "handoff-1", 101_000L),
            "DeadlineLookup" to TvEffectDeadline(pid { it is TvInFlight.Lookup }, origin, 1L, bound { it is TvInFlight.Lookup } + 1L),
            "DeadlineNewId" to TvEffectDeadline(pid { it is TvInFlight.NewId }, origin, 1L, bound { it is TvInFlight.NewId } + 1L),
            "DeadlineQuote" to TvEffectDeadline(pid { it === TvInFlight.SendQuote }, origin, 1L, bound { it === TvInFlight.SendQuote } + 1L),
            "DeadlinePersist" to TvEffectDeadline(pid { it === TvInFlight.Persist }, origin, 1L, bound { it === TvInFlight.Persist } + 1L),
            "DeadlineCache" to TvEffectDeadline(pid { it === TvInFlight.CacheWrite }, origin, 1L, bound { it === TvInFlight.CacheWrite } + 1L),
            "DeadlineTransition" to TvEffectDeadline(pid { it === TvInFlight.TransitionSettings }, origin, 1L, bound { it === TvInFlight.TransitionSettings } + 1L),
            "DeadlineNavigate" to TvEffectDeadline(pid { it is TvInFlight.Navigate }, origin, 1L, bound { it is TvInFlight.Navigate } + 1L),
            "DeadlineInvalidate" to TvEffectDeadline(pid { it is TvInFlight.InvalidateToken }, origin, 1L, bound { it is TvInFlight.InvalidateToken } + 1L),
            "DeadlineEarly" to TvEffectDeadline(firstId, origin, 1L, firstBound - 1L),
            "DeadlineStale" to TvEffectDeadline("stale", origin, 1L, at),
            "CtxSame" to TvContextChanged(c, origin, at, activeId),
            "HostMain" to TvContextChanged(c.copy(hostKind = TvHostKind.MAIN), origin, at, activeId),
            "ProfileLocked" to TvContextChanged(c.copy(session = c.session.copy(localProfile = tvProfile.copy(locked = true))), origin, at, activeId),
            "ProfileSwitch" to TvContextChanged(c.copy(session = c.session.copy(localProfile = ProfileSnapshot(5, "Other"))), origin, at, activeId),
            "SessionClosed" to TvSessionClosed(origin, if (activePhase(f.state.phase)) 1L else 0L, at),
            "GrantLoss" to TvContextChanged(c.copy(session = c.session.copy(playGranted = false)), origin, at, activeId),
            "Selector" to TvContextChanged(c.copy(session = c.session.copy(eligibleLocalHost = false)), origin, at, activeId),
            "Pause" to TvContextChanged(c.copy(session = c.session.copy(localAuthorized = false)), origin, at, activeId),
        )
        assertEquals(allEventNames.toSet(), events.map { it.first }.toSet())
        return events
    }

    private val fixtures = buildFixtures()

    @Test
    fun early_decision_before_quote_sent_advances_and_late_quote_done_noops_without_deadline_reset() {
        val f = fixtures.first { it.name == "ConsentingSendQuote" }
        val c = f.state.ctx!!; val origin = c.origin()
        val early = TvHandoffReducer.reduce(f.state,
            TvWireDecision(origin, 1L, ProfileBindingDecision(requestId, true, bindingId), 2_000L))
        val p = early.state.phase as TvConsenting
        assertEquals(TvConsentSubphase.AWAITING_DECISIONS, p.subphase)
        assertEquals(true, p.phoneApproved)
        assertEquals(f.state.phase.let { (it as TvConsenting).consentDeadlineMs }, p.consentDeadlineMs)
        assertTrue(early.state.inFlight.isEmpty())
        val late = TvHandoffReducer.reduce(early.state, TvEffectDone("tv-1", origin, 1L, TvDone.QuoteSent, 5_000L))
        assertEquals(early.state.phase, late.state.phase)
        assertEquals(60_000L, (late.state.phase as TvConsenting).consentDeadlineMs)
        assertEquals(listOf("SafeLog"), late.effects.map(::eTag))
        val earlyDeadline = TvHandoffReducer.reduce(early.state, TvEffectDeadline("tv-1", origin, 1L, 99_000L))
        assertEquals(early.state.phase, earlyDeadline.state.phase)
        assertEquals(listOf("SafeLog"), earlyDeadline.effects.map(::eTag))
    }

    @Test
    fun dual_approvals_either_order_emit_single_persist_and_ack_only_after_durable_persist() {
        val f = fixtures.first { it.name == "ConsentingAwaitDecisions" }
        val c = f.state.ctx!!; val origin = c.origin()
        val tvFirst = TvHandoffReducer.reduce(f.state, TvOk(TvHandle(origin, 1L), 20_000L))
        assertTrue((tvFirst.state.phase as TvConsenting).tvApproved)
        assertTrue(tvFirst.effects.isEmpty())
        val both = TvHandoffReducer.reduce(tvFirst.state,
            TvWireDecision(origin, 1L, ProfileBindingDecision(requestId, true, bindingId), 20_001L))
        assertEquals(listOf("Persist"), both.effects.map(::eTag))
        assertEquals(1, both.effects.count { it is TvPersistBinding })
        val phoneFirst = TvHandoffReducer.reduce(f.state,
            TvWireDecision(origin, 1L, ProfileBindingDecision(requestId, true, bindingId), 20_000L))
        val tvSecond = TvHandoffReducer.reduce(phoneFirst.state, TvOk(TvHandle(origin, 1L), 20_001L))
        assertEquals(1, tvSecond.effects.count { it is TvPersistBinding })
        val persist = both.effects.single { it is TvPersistBinding }.effectId
        val done = TvHandoffReducer.reduce(both.state, TvEffectDone(persist, origin, 1L, TvDone.PersistDone(true), 20_002L))
        assertTrue(done.state.phase is TvAwaitHandoff)
        val ack = done.effects.single { it is TvSendDecision } as TvSendDecision
        assertTrue(ack.decision.approved)
        assertEquals(bindingId, ack.decision.bindingId)
        assertEquals(60_000L, (done.state.phase as TvAwaitHandoff).consentDeadlineMs)
        val dup = TvHandoffReducer.reduce(done.state, TvEffectDone(persist, origin, 1L, TvDone.PersistDone(true), 20_003L))
        assertTrue(dup.effects.none { it is TvSendDecision })
    }

    @Test
    fun any_profile_switch_ends_consent_or_await_handoff_and_late_persist_cannot_ack_send_launch() {
        for (locked in listOf(true, false)) {
            val f = fixtures.first { it.name == "ConsentingPersist" }
            val c = f.state.ctx!!
            val newCtx = c.copy(session = c.session.copy(
                localProfile = if (locked) tvProfile.copy(locked = true) else ProfileSnapshot(5, "Other"),
            ))
            val changed = TvHandoffReducer.reduce(f.state, TvContextChanged(newCtx, c.origin(), 20_000L))
            assertTrue(changed.state.phase is TvEnded)
            assertTrue(changed.state.inFlight.isEmpty())
            assertTrue(changed.effects.any { it is TvRevokeBinding })
            assertTrue(changed.effects.none { it is TvSendDecision && it.decision.approved })
            val late = TvHandoffReducer.reduce(changed.state,
                TvEffectDone("tv-1", c.origin(), 1L, TvDone.PersistDone(true), 20_001L))
            assertEquals(changed.state.phase, late.state.phase)
            assertEquals(listOf("SafeLog"), late.effects.map(::eTag))
            if (!locked) {
                val newOffer = TvHandoffReducer.reduce(changed.state,
                    TvWireOffer(c.origin(), 0L, offer("req-new"), 20_002L))
                val fresh = newOffer.state.phase as TvConsenting
                assertTrue(fresh.op.actorOpId != 1L)
                assertEquals(TvConsentSubphase.NEW_BINDING_ID, fresh.subphase)
            }
        }
        val await = fixtures.first { it.name == "AwaitHandoff" }
        val c = await.state.ctx!!
        val switched = TvHandoffReducer.reduce(await.state,
            TvContextChanged(c.copy(session = c.session.copy(localProfile = ProfileSnapshot(5, "Other"))), c.origin(), 20_000L))
        assertTrue(switched.state.phase is TvEnded)
        assertTrue(switched.effects.any { it is TvRevokeBinding })
    }

    @Test
    fun ending_navigation_races_validate_connection_op_effect_kind_and_navref() {
        val f = fixtures.first { it.name == "EndingNavigating" }
        val c = f.state.ctx!!; val origin = c.origin()
        // Foreign/invalid failures cannot kill Ending.
        val foreign = TvHandoffReducer.reduce(f.state, TvEffectFailed("tv-nav", origin.copy(sessionInstanceId = 99L), 1L, "E", 20_000L))
        assertEquals(f.state.phase, foreign.state.phase)
        assertEquals(listOf("SafeLog"), foreign.effects.map(::eTag))
        val badKind = TvHandoffReducer.reduce(f.state, TvEffectDone("tv-nav", origin, 1L, TvDone.QuoteSent, 20_000L))
        assertEquals(f.state.phase, badKind.state.phase)
        assertEquals(listOf("SafeLog"), badKind.effects.map(::eTag))
        val badNavRef = TvHandoffReducer.reduce(f.state, TvEffectDone("tv-nav", origin, 1L, TvDone.NavigateAccepted("nav-other"), 20_000L))
        assertEquals(f.state.phase, badNavRef.state.phase)
        assertEquals(listOf("SafeLog"), badNavRef.effects.map(::eTag))
        val navigating = TvHandoffReducer.reduce(f.state,
            TvEffectDone("tv-inv", origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.NAVIGATING), 20_000L))
        assertEquals(TvEnding(f.state.phase.let { (it as TvEnding).op }, binding(), "nav-1", TvEndReason.TIMEOUT, TokenInvalidationOutcome.NAVIGATING), navigating.state.phase)
        val accepted = TvHandoffReducer.reduce(navigating.state,
            TvEffectDone("tv-nav", origin, 1L, TvDone.NavigateAccepted("nav-1"), 20_001L))
        assertTrue(accepted.state.phase is TvLaunched)
        assertEquals(listOf("ClearNav:false", "Status:STARTED:-"), accepted.effects.map(::eTag))
        assertTrue(accepted.state.inFlight.isEmpty())
        val refused = TvHandoffReducer.reduce(navigating.state,
            TvEffectDone("tv-nav", origin, 1L, TvDone.NavigateRefused("nav-1"), 20_001L))
        assertTrue(refused.state.phase is TvFailed)
        assertEquals(listOf("ClearNav:true", "Status:REJECTED:not_ready"), refused.effects.map(::eTag))
        assertTrue(refused.state.inFlight.isEmpty())
        val dup = TvHandoffReducer.reduce(refused.state,
            TvEffectDone("tv-nav", origin, 1L, TvDone.NavigateRefused("nav-1"), 20_002L))
        assertTrue(dup.effects.none { it is TvClearNavToken })
        // Accepted nav remains Launched even if session already disconnected.
        val disconnected = TvHandoffReducer.reduce(f.state, TvSessionClosed(origin, 1L, 20_000L))
        assertTrue(disconnected.state.phase is TvEnding)
        val acceptedAfter = TvHandoffReducer.reduce(disconnected.state,
            TvEffectDone("tv-nav", origin, 1L, TvDone.NavigateAccepted("nav-1"), 20_001L))
        assertTrue(acceptedAfter.state.phase is TvLaunched)
        assertEquals(listOf("ClearNav:false"), acceptedAfter.effects.map(::eTag))
    }

    @Test
    fun effect_deadlines_are_bounded_in_state_and_stale_foreign_failures_cannot_end_current_op() {
        val f = fixtures.first { it.name == "LaunchingCaching" }
        val c = f.state.ctx!!; val origin = c.origin()
        val early = TvHandoffReducer.reduce(f.state, TvEffectDeadline("tv-1", origin, 1L, 10_999L))
        assertEquals(f.state.phase, early.state.phase)
        assertEquals(listOf("SafeLog"), early.effects.map(::eTag))
        val late = TvHandoffReducer.reduce(f.state, TvEffectDeadline("tv-1", origin, 1L, 11_000L))
        assertEquals("Ending:FAILURE:-", pTag(late.state.phase))
        assertEquals(listOf("InvalidateToken"), late.effects.map(::eTag))
        for (bad in listOf(
            TvEffectDeadline("stale", origin, 1L, 99_000L),
            TvEffectFailed("tv-1", origin.copy(sessionInstanceId = 9L), 1L, "E", 20_000L),
            TvEffectFailed("tv-1", origin, 99L, "E", 20_000L),
        )) {
            val r = TvHandoffReducer.reduce(f.state, bad)
            assertEquals(f.state.phase, r.state.phase)
            assertEquals(listOf("SafeLog"), r.effects.map(::eTag))
        }
        val launchEarly = TvHandoffReducer.reduce(f.state, TvLaunchDeadline(origin, 1L, "handoff-1", 99_999L))
        assertEquals(f.state.phase, launchEarly.state.phase)
        assertEquals(listOf("SafeLog"), launchEarly.effects.map(::eTag))
        val launchForeign = TvHandoffReducer.reduce(f.state, TvLaunchDeadline(origin, 1L, "other", 101_000L))
        assertEquals(f.state.phase, launchForeign.state.phase)
        assertEquals(listOf("SafeLog"), launchForeign.effects.map(::eTag))
    }

    @Test
    fun settings_to_main_controlled_transition_keeps_deadline_and_navigates_after_main_ready() {
        val f = fixtures.first { it.name == "LaunchingSettings" }
        val c = f.state.ctx!!; val origin = c.origin()
        val cache = TvHandoffReducer.reduce(f.state, TvEffectDone("tv-cache", origin, 1L, TvDone.CacheDone(true), 20_000L))
        assertEquals("Launching:cache=true:main=false:nav=false", pTag(cache.state.phase))
        assertTrue(cache.effects.none { it is TvNavigate })
        val transition = TvHandoffReducer.reduce(cache.state, TvEffectDone("tv-trans", origin, 1L, TvDone.HostMainReady, 20_001L))
        assertEquals("Launching:cache=true:main=true:nav=false", pTag(transition.state.phase))
        assertTrue(transition.effects.none { it is TvNavigate })
        val mainCtx = c.copy(hostKind = TvHostKind.MAIN)
        val moved = TvHandoffReducer.reduce(transition.state, TvContextChanged(mainCtx, origin, 20_002L))
        assertEquals(100_000L, (moved.state.phase as TvLaunching).launchDeadlineMs)
        assertEquals(listOf("Navigate"), moved.effects.map(::eTag))
    }

    @Test
    fun reconnect_new_session_instance_blocks_old_events_and_operation_identity_is_locally_minted() {
        val f = fixtures.first { it.name == "ConsentingNewBinding" }
        val c = f.state.ctx!!; val origin = c.origin()
        val newCtx = c.copy(sessionInstanceId = 2L)
        val switched = TvHandoffReducer.reduce(f.state, TvContextChanged(newCtx, origin, 20_000L))
        assertEquals("Ended:DISCONNECTED", pTag(switched.state.phase))
        val newOffer = TvHandoffReducer.reduce(switched.state,
            TvWireOffer(newCtx.origin(), 0L, offer("req-new"), 20_001L))
        val fresh = newOffer.state.phase as TvConsenting
        assertTrue(fresh.op.actorOpId != 1L)
        // Old connection / old op completion cannot affect new op.
        val stale = TvHandoffReducer.reduce(newOffer.state,
            TvEffectDone("tv-old", origin, 1L, TvDone.PersistDone(true), 20_002L))
        assertEquals(newOffer.state.phase, stale.state.phase)
        assertEquals(listOf("SafeLog"), stale.effects.map(::eTag))
        assertNotNull((newOffer.state.phase as TvConsenting).op.actorOpId)
        assertNull((newOffer.state.phase as? TvAwaitHandoff))
    }
    @Test
    fun committed_navigation_deadline_while_navigating_reconciles_and_delayed_accept_wins() {
        val f = fixtures.first { it.name == "LaunchingNavigate" }
        val c = f.state.ctx!!
        val origin = c.origin()
        val ending = TvHandoffReducer.reduce(f.state, TvLaunchDeadline(origin, 1L, "handoff-1", 100_000L))
        assertTrue(ending.state.phase is TvEnding)
        val inv = ending.effects.single() as TvInvalidateToken
        assertEquals("nav-1", inv.navRef)
        // Effect timer during Ending never fails/clears committed navigation.
        val deadline = TvHandoffReducer.reduce(ending.state, TvEffectDeadline("tv-1", origin, 1L, 20_000L))
        assertEquals(ending.state.phase, deadline.state.phase)
        assertEquals(listOf("SafeLog"), deadline.effects.map(::eTag))
        val navigating = TvHandoffReducer.reduce(
            ending.state,
            TvEffectDone(inv.effectId, origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.NAVIGATING), 20_001L),
        )
        val navPhase = navigating.state.phase as TvEnding
        assertEquals(TokenInvalidationOutcome.NAVIGATING, navPhase.outcome)
        assertTrue(navigating.state.inFlight.containsKey("tv-1"))
        assertFalse(navigating.state.inFlight.containsKey(inv.effectId))
        val deadlineWhileNavigating = TvHandoffReducer.reduce(navigating.state, TvEffectDeadline("tv-1", origin, 1L, 20_002L))
        assertEquals(navigating.state.phase, deadlineWhileNavigating.state.phase)
        assertEquals(listOf("SafeLog"), deadlineWhileNavigating.effects.map(::eTag))
        val accepted = TvHandoffReducer.reduce(
            navigating.state,
            TvEffectDone("tv-1", origin, 1L, TvDone.NavigateAccepted("nav-1"), 20_003L),
        )
        assertTrue(accepted.state.phase is TvLaunched)
        val clearAccepted = accepted.effects.filterIsInstance<TvClearNavToken>().single()
        assertFalse(clearAccepted.discardTemporaryGenerator)
        assertTrue(accepted.effects.any { it is TvSendStatus && it.status.state == HandoffState.STARTED })
        assertTrue(accepted.state.inFlight.isEmpty())
        // Accepted registration is never cleared/failed by late callbacks/deadlines.
        for (late in listOf(
            TvEffectFailed("tv-1", origin, 1L, "E", 20_004L),
            TvEffectDeadline("tv-1", origin, 1L, 20_005L),
            TvEffectDone("tv-1", origin, 1L, TvDone.NavigateRefused("nav-1"), 20_006L),
        )) {
            val r = TvHandoffReducer.reduce(accepted.state, late)
            assertEquals(accepted.state.phase, r.state.phase)
            assertEquals(listOf("SafeLog"), r.effects.map(::eTag))
        }
        // NavigateAccepted wins even while token invalidation is still pending; late WON is ignored.
        val acceptedBeforeToken = TvHandoffReducer.reduce(
            ending.state,
            TvEffectDone("tv-1", origin, 1L, TvDone.NavigateAccepted("nav-1"), 20_001L),
        )
        assertTrue(acceptedBeforeToken.state.phase is TvLaunched)
        assertEquals(1, acceptedBeforeToken.effects.count { it is TvClearNavToken && !it.discardTemporaryGenerator })
        val lateWon = TvHandoffReducer.reduce(
            acceptedBeforeToken.state,
            TvEffectDone(inv.effectId, origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.WON), 20_002L),
        )
        assertEquals(acceptedBeforeToken.state.phase, lateWon.state.phase)
        assertEquals(listOf("SafeLog"), lateWon.effects.map(::eTag))
        // Failure only after invalidation WON.
        val won = TvHandoffReducer.reduce(
            ending.state,
            TvEffectDone(inv.effectId, origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.WON), 20_001L),
        )
        assertTrue(won.state.phase is TvFailed)
        val wonClear = won.effects.filterIsInstance<TvClearNavToken>().single()
        assertTrue(wonClear.discardTemporaryGenerator)
        assertTrue(won.state.inFlight.isEmpty())
        val afterWonAccepted = TvHandoffReducer.reduce(
            won.state,
            TvEffectDone("tv-1", origin, 1L, TvDone.NavigateAccepted("nav-1"), 20_002L),
        )
        assertEquals(won.state.phase, afterWonAccepted.state.phase)
        assertEquals(listOf("SafeLog"), afterWonAccepted.effects.map(::eTag))
        // Proven refusal terminalizes immediately once.
        val refused = TvHandoffReducer.reduce(
            ending.state,
            TvEffectDone("tv-1", origin, 1L, TvDone.NavigateRefused("nav-1"), 20_001L),
        )
        assertTrue(refused.state.phase is TvFailed)
        assertEquals(1, refused.effects.count { it is TvClearNavToken && it.discardTemporaryGenerator })
        assertTrue(refused.state.inFlight.isEmpty())
        val afterRefusedWon = TvHandoffReducer.reduce(
            refused.state,
            TvEffectDone(inv.effectId, origin, 1L, TvDone.TokensInvalidated("nav-1", TokenInvalidationOutcome.NAVIGATING), 20_002L),
        )
        assertEquals(refused.state.phase, afterRefusedWon.state.phase)
        assertEquals(listOf("SafeLog"), afterRefusedWon.effects.map(::eTag))
    }

    private fun tstate(
        c: TvHostContext? = ctx(), phase: TvPhase = TvIdle,
        inFlight: Map<String, TvPendingEffect> = emptyMap(),
        seq: Long = 50L, nextOp: Long = 10L,
    ) = TvActorState(c, phase, inFlight, seq, nextOp)

    @Test
    fun rule02_tv_second_handoff_busy_uses_second_id_and_preserves_first() {
        val c = ctx(); val origin = c.origin()
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val q = ProfileBindingQuote("req-R", 4, tvProfile.profileName, "Living Room TV", "Pixel 9", bindingId)
        val before = tstate(c, TvConsenting(op7, TvConsentSubphase.AWAITING_DECISIONS, bindingId = bindingId,
            promptRendered = true, promptResumed = true, consentDeadlineMs = 61_000L),
            mapOf("e" to pending(TvInFlight.Persist, 20_000L)), seq = 50L, nextOp = 10L)
        val h2 = handoff("handoff-2", ProfileBindingRef(2, 4, bindingId))
        val r = TvHandoffReducer.reduce(before, TvWireHandoff(origin, 7L, h2, 20_000L))
        assertEquals(before.copy(effectSeq = 51L), r.state)
        assertEquals(listOf(TvSendStatus("tv-51", origin, 7L,
            HandoffStatus("handoff-2", HandoffState.REJECTED, HandoffReason.busy), 20_000L, 30_000L)), r.effects)
        val offer2 = offer("req-R2")
        val offerR = TvHandoffReducer.reduce(before, TvWireOffer(origin, 7L, offer2, 20_000L))
        assertEquals(before.copy(effectSeq = 51L), offerR.state)
        assertEquals(listOf(TvSendDecision("tv-51", origin, 7L, ProfileBindingDecision("req-R2", false), 20_000L, 30_000L)), offerR.effects)
    }

    @Test
    fun rule03_tv_foreign_frames_callbacks_failures_timers_only_safe_log() {
        val c = ctx(); val origin = c.origin(); val foreign = origin.copy(sessionInstanceId = 2L)
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val before = tstate(c, TvConsenting(op7, TvConsentSubphase.AWAITING_DECISIONS, bindingId = bindingId,
            promptRendered = true, promptResumed = true, consentDeadlineMs = 61_000L),
            mapOf("e" to pending(TvInFlight.Persist, 11_000L)), seq = 50L, nextOp = 10L)
        val events = listOf(
            "foreign offer" to TvWireOffer(foreign, 7L, offer("other"), 20_000L),
            "foreign decision" to TvWireDecision(origin, 8L, ProfileBindingDecision("req-R", true, bindingId), 20_000L),
            "foreign handoff" to TvWireHandoff(foreign, 7L, handoff(), 20_000L),
            "foreign done" to TvEffectDone("e", origin, 8L, TvDone.PersistDone(true), 20_000L),
            "foreign failed" to TvEffectFailed("e", foreign, 7L, "E", 20_000L),
            "foreign consent timer" to TvConsentDeadline(origin, 8L, 20_000L),
            "foreign effect timer" to TvEffectDeadline("e", foreign, 7L, 20_000L),
            "foreign close" to TvSessionClosed(foreign, 7L, 20_000L),
        )
        for ((label, ev) in events) {
            val r = TvHandoffReducer.reduce(before, ev)
            assertEquals(label, before.copy(effectSeq = 51L), r.state)
            assertEquals(label, listOf(TvSafeLog("tv-51", origin, 7L, "drop", "Dropped", 20_000L, 20_000L)), r.effects)
        }
    }

    @Test
    fun rule07_tv_dual_approvals_either_order_one_persist_ack_after_durable_current() {
        val c = ctx(); val origin = c.origin()
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val base = tstate(c, TvConsenting(op7, TvConsentSubphase.AWAITING_DECISIONS, bindingId = bindingId,
            promptRendered = true, promptResumed = true, consentDeadlineMs = 61_000L), emptyMap(), seq = 50L, nextOp = 10L)
        val handle = TvHandle(origin, 7L)
        val pd = ProfileBindingDecision("req-R", true, bindingId)
        val td = ProfileBindingDecision("req-R", true, bindingId)
        for (tvFirst in listOf(true, false)) {
            val first = if (tvFirst) TvHandoffReducer.reduce(base, TvOk(handle, 1_000L))
            else TvHandoffReducer.reduce(base, TvWireDecision(origin, 7L, pd, 1_000L))
            assertTrue(first.effects.none { it is TvPersistBinding || it is TvSendDecision })
            val both = if (tvFirst) TvHandoffReducer.reduce(first.state, TvWireDecision(origin, 7L, pd, 1_100L))
            else TvHandoffReducer.reduce(first.state, TvOk(handle, 1_100L))
            val persist = both.effects.single() as TvPersistBinding
            assertEquals("tv-51", persist.effectId)
            assertEquals(origin, persist.origin)
            assertEquals(7L, persist.actorOpId)
            assertEquals("req-R", persist.requestId)
            assertEquals(bindingId, persist.bindingId)
            assertEquals(phoneProfile, persist.phoneProfile)
            assertEquals(tvProfile, persist.tvProfile)
            assertEquals(pd, persist.phoneDecision)
            assertEquals(td, persist.tvDecision)
            assertEquals(1_100L, persist.at)
            assertEquals(11_100L, persist.boundUntil)
            assertEquals(TvConsentSubphase.PERSISTING, (both.state.phase as TvConsenting).subphase)
            assertTrue(both.effects.none { it is TvSendDecision || it is TvSendStatus })
            val done = TvHandoffReducer.reduce(both.state,
                TvEffectDone("tv-51", origin, 7L, TvDone.PersistDone(true), 2_000L))
            val ack = done.effects.single() as TvSendDecision
            assertEquals("tv-52", ack.effectId)
            assertEquals(origin, ack.origin)
            assertEquals(7L, ack.actorOpId)
            assertEquals(ProfileBindingDecision("req-R", true, bindingId), ack.decision)
            assertEquals(2_000L, ack.at)
            assertEquals(12_000L, ack.boundUntil)
            val await = done.state.phase as TvAwaitHandoff
            assertEquals(61_000L, await.consentDeadlineMs)
            assertEquals(bindingId, await.binding.bindingId)
            val dup = TvHandoffReducer.reduce(done.state,
                TvEffectDone("tv-51", origin, 7L, TvDone.PersistDone(true), 2_001L))
            assertTrue(dup.effects.single() is TvSafeLog)
            assertTrue(dup.effects.none { it is TvSendDecision || it is TvPersistBinding })
        }
    }

    @Test
    fun rule08_tv_persist_false_or_failed_clears_terminal_and_late_true_ignored() {
        val c = ctx(); val origin = c.origin()
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val decisions = ProfileBindingDecision("req-R", true, bindingId)
        val base = tstate(c, TvConsenting(op7, TvConsentSubphase.PERSISTING, bindingId = bindingId,
            promptRendered = true, promptResumed = true, phoneApproved = true, tvApproved = true,
            phoneDecision = decisions, tvDecision = decisions, consentDeadlineMs = 61_000L),
            mapOf("e" to pending(TvInFlight.Persist, 11_000L)), seq = 50L, nextOp = 10L)
        val falseDone = TvHandoffReducer.reduce(base,
            TvEffectDone("e", origin, 7L, TvDone.PersistDone(false), 20_000L))
        assertTrue(falseDone.state.phase is TvFailed)
        assertEquals(HandoffFailure.NOT_READY, (falseDone.state.phase as TvFailed).failure)
        assertTrue(falseDone.state.inFlight.isEmpty())
        val decline = falseDone.effects.single() as TvSendDecision
        assertFalse(decline.decision.approved)
        assertEquals(ProfileBindingDecision("req-R", false), decline.decision)
        assertTrue(falseDone.effects.none { it is TvNavigate || (it is TvSendDecision && it.decision.approved) })
        val late = TvHandoffReducer.reduce(falseDone.state,
            TvEffectDone("e", origin, 7L, TvDone.PersistDone(true), 20_001L))
        assertEquals(falseDone.state.copy(effectSeq = falseDone.state.effectSeq + 1L), late.state)
        assertTrue(late.effects.single() is TvSafeLog)
        val failed = TvHandoffReducer.reduce(base,
            TvEffectFailed("e", origin, 7L, "IOException", 20_000L))
        assertTrue(failed.state.phase is TvFailed)
        assertEquals(HandoffFailure.NOT_READY, (failed.state.phase as TvFailed).failure)
        assertTrue(failed.state.inFlight.isEmpty())
        assertFalse((failed.effects.single() as TvSendDecision).decision.approved)
        assertTrue(failed.effects.none { it is TvNavigate || it is TvPersistBinding })
    }

    @Test
    fun rule11_tv_disconnect_validating_consenting_await_clears_local_no_remote_if_dead() {
        val c = ctx(); val origin = c.origin()
        val h = handoff()
        val validating = tstate(c, TvValidating(h, 7L, origin, "e"),
            mapOf("e" to pending(TvInFlight.Lookup, 11_000L)), seq = 50L, nextOp = 10L)
        val v = TvHandoffReducer.reduce(validating, TvSessionClosed(origin, 7L, 20_000L))
        assertEquals(TvFailed(h.id, origin, 7L, HandoffFailure.DISCONNECTED), v.state.phase)
        assertTrue(v.state.inFlight.isEmpty())
        assertTrue(v.effects.isEmpty())
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val consent = tstate(c, TvConsenting(op7, TvConsentSubphase.PERSISTING, bindingId = bindingId,
            consentDeadlineMs = 61_000L), mapOf("e" to pending(TvInFlight.Persist, 11_000L)), seq = 50L, nextOp = 10L)
        val cr = TvHandoffReducer.reduce(consent, TvSessionClosed(origin, 7L, 20_000L))
        assertEquals(TvEnded("req-R", origin, 7L, TvEndReason.DISCONNECTED), cr.state.phase)
        assertTrue(cr.state.inFlight.isEmpty())
        assertTrue("disconnected transport gets no decline", cr.effects.isEmpty())
        val await = tstate(c, TvAwaitHandoff(op7, binding(), 61_000L), emptyMap(), seq = 50L, nextOp = 10L)
        val ar = TvHandoffReducer.reduce(await, TvSessionClosed(origin, 7L, 20_000L))
        assertEquals(TvEnded("req-R", origin, 7L, TvEndReason.DISCONNECTED), ar.state.phase)
        assertTrue(ar.state.inFlight.isEmpty())
        assertTrue(ar.effects.isEmpty())
        assertTrue(ar.effects.none { it is TvPersistBinding || it is TvNavigate })
        // Transport live: profile switch ends op and sends best-effort decline for this peer only.
        val liveSwitchCtx = c.copy(session = c.session.copy(localProfile = ProfileSnapshot(9, "Other")))
        val liveSwitched = TvHandoffReducer.reduce(consent, TvContextChanged(liveSwitchCtx, origin, 20_002L, 7L))
        assertTrue(liveSwitched.state.phase is TvEnded)
        assertTrue(liveSwitched.effects.any { it is TvSendDecision && !it.decision.approved && it.decision.requestId == "req-R" })
        assertTrue(liveSwitched.effects.any { it is TvRevokeBinding && it.peerId == phoneId })
        assertTrue(liveSwitched.effects.none { it is TvRevokeBinding && it.peerId != phoneId })
    }

    @Test
    fun rule12_tv_launch_or_nav_effect_deadline_starts_ending_keeps_pending_nav() {
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff()
        val op = launchOp(7L, h0, c)
        val base = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = true, mainReady = true, navigateEmitted = true),
            mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), seq = 50L, nextOp = 10L)
        val byLaunch = TvHandoffReducer.reduce(base, TvLaunchDeadline(origin, 7L, h0.id, 100_000L))
        val ending1 = byLaunch.state.phase as TvEnding
        assertEquals(TvEnding(op, b, "nav-7", TvEndReason.TIMEOUT, null, 110_000L), ending1)
        assertEquals(mapOf(
            "e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L),
            "tv-51" to pending(TvInFlight.InvalidateToken("nav-7"), 110_000L),
        ), byLaunch.state.inFlight)
        assertEquals(listOf(TvInvalidateToken("tv-51", origin, 7L, "nav-7", 100_000L, 110_000L)), byLaunch.effects)
        assertTrue(byLaunch.effects.none { it is TvClearNavToken })
        val byEffect = TvHandoffReducer.reduce(base, TvEffectDeadline("e-nav", origin, 7L, 11_000L))
        assertEquals(TvEnding(op, b, "nav-7", TvEndReason.TIMEOUT, null, 21_000L), byEffect.state.phase)
        assertEquals(mapOf(
            "e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L),
            "tv-51" to pending(TvInFlight.InvalidateToken("nav-7"), 21_000L),
        ), byEffect.state.inFlight)
        assertEquals(listOf(TvInvalidateToken("tv-51", origin, 7L, "nav-7", 11_000L, 21_000L)), byEffect.effects)
        assertTrue(byEffect.state.phase !is TvFailed && byEffect.effects.none { it is TvClearNavToken })
    }

    @Test
    fun rule13_tv_tokens_navigating_then_matching_accepted_launches_once_and_never_downgrades() {
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff()
        val op = launchOp(7L, h0, c)
        val launching = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = true, mainReady = true, navigateEmitted = true),
            mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), seq = 50L, nextOp = 10L)
        val ending = TvHandoffReducer.reduce(launching, TvLaunchDeadline(origin, 7L, h0.id, 100_000L)).state
        val navigating = TvHandoffReducer.reduce(ending,
            TvEffectDone("tv-51", origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.NAVIGATING), 100_001L))
        val endNav = navigating.state.phase as TvEnding
        assertEquals(TokenInvalidationOutcome.NAVIGATING, endNav.outcome)
        assertEquals(110_000L, endNav.endingDeadlineMs)
        assertEquals(mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), navigating.state.inFlight)
        assertTrue(navigating.effects.isEmpty())
        val accepted = TvHandoffReducer.reduce(navigating.state,
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateAccepted("nav-7"), 100_002L))
        assertEquals(TvLaunched(h0, origin, 7L), accepted.state.phase)
        assertTrue(accepted.state.inFlight.isEmpty())
        assertEquals(listOf(
            TvClearNavToken("tv-52", origin, 7L, "nav-7", false, 100_002L, 110_002L),
            TvSendStatus("tv-53", origin, 7L, HandoffStatus(h0.id, HandoffState.STARTED), 100_002L, 110_002L),
        ), accepted.effects)
        // Accepted after disconnect still Launched + Clearnav false, no STARTED when origin not live.
        val discOk = TvHandoffReducer.reduce(
            TvHandoffReducer.reduce(ending, TvSessionClosed(origin, 7L, 100_001L)).state,
            TvEffectDone("tv-51", origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.NAVIGATING), 100_001L),
        )
        val acceptedAfterDisconnect = TvHandoffReducer.reduce(discOk.state,
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateAccepted("nav-7"), 100_002L))
        assertTrue(acceptedAfterDisconnect.state.phase is TvLaunched)
        assertFalse(acceptedAfterDisconnect.effects.any { it is TvSendStatus && it.status.state == HandoffState.STARTED })
        assertEquals(1, acceptedAfterDisconnect.effects.count { it is TvClearNavToken && !it.discardTemporaryGenerator })
        val lateEvents = listOf(
            TvEffectFailed("e-nav", origin, 7L, "E", 100_003L),
            TvEffectDeadline("e-nav", origin, 7L, 100_004L),
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateRefused("nav-7"), 100_005L),
        )
        for (ev in lateEvents) {
            val r = TvHandoffReducer.reduce(accepted.state, ev)
            assertEquals(TvLaunched(h0, origin, 7L), r.state.phase)
            assertTrue(r.state.inFlight.isEmpty())
            assertTrue(r.effects.none { it is TvClearNavToken || it is TvSendStatus })
            assertEquals("SafeLog", eTag(r.effects.single()))
        }
    }

    @Test
    fun rule14_tv_won_or_refused_fails_once_clear_discard_true_no_started_unknown_failed_reconciles() {
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff()
        val op = launchOp(7L, h0, c)
        val launching = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = true, mainReady = true, navigateEmitted = true),
            mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), seq = 50L, nextOp = 10L)
        val ending = TvHandoffReducer.reduce(launching, TvLaunchDeadline(origin, 7L, h0.id, 100_000L)).state
        val won = TvHandoffReducer.reduce(ending,
            TvEffectDone("tv-51", origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.WON), 100_001L))
        assertEquals(TvFailed(h0.id, origin, 7L, HandoffFailure.NOT_READY, navRefCleared = true), won.state.phase)
        assertTrue(won.state.inFlight.isEmpty())
        assertEquals(listOf(
            TvClearNavToken("tv-52", origin, 7L, "nav-7", true, 100_001L, 110_001L),
            TvSendStatus("tv-53", origin, 7L, HandoffStatus(h0.id, HandoffState.REJECTED, HandoffReason.not_ready), 100_001L, 110_001L),
        ), won.effects)
        assertTrue(won.effects.none { it is TvSendStatus && it.status.state == HandoffState.STARTED })
        val lateAccepted = TvHandoffReducer.reduce(won.state,
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateAccepted("nav-7"), 100_002L))
        assertEquals(won.state.copy(effectSeq = won.state.effectSeq + 1L), lateAccepted.state)
        assertTrue(lateAccepted.effects.single() is TvSafeLog)
        assertTrue(lateAccepted.effects.none { it is TvSendStatus || it is TvClearNavToken })

        val refused = TvHandoffReducer.reduce(ending,
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateRefused("nav-7"), 100_001L))
        assertEquals(TvFailed(h0.id, origin, 7L, HandoffFailure.NOT_READY, navRefCleared = true), refused.state.phase)
        assertTrue(refused.state.inFlight.isEmpty())
        assertEquals(listOf(
            TvClearNavToken("tv-52", origin, 7L, "nav-7", true, 100_001L, 110_001L),
            TvSendStatus("tv-53", origin, 7L, HandoffStatus(h0.id, HandoffState.REJECTED, HandoffReason.not_ready), 100_001L, 110_001L),
        ), refused.effects)
        assertTrue(refused.effects.none { it is TvSendStatus && it.status.state == HandoffState.STARTED })

        // Navigate EffectFailed without proof dispatch did not run must reconcile (Launching -> Ending, Ending stays Ending).
        val unknownLaunch = TvHandoffReducer.reduce(launching,
            TvEffectFailed("e-nav", origin, 7L, "E", 100_000L, dispatchProvenNotRun = false))
        assertEquals(TvEnding(op, b, "nav-7", TvEndReason.TIMEOUT, null, 110_000L), unknownLaunch.state.phase)
        assertEquals(mapOf(
            "e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L),
            "tv-51" to pending(TvInFlight.InvalidateToken("nav-7"), 110_000L),
        ), unknownLaunch.state.inFlight)
        assertEquals(listOf(TvInvalidateToken("tv-51", origin, 7L, "nav-7", 100_000L, 110_000L)), unknownLaunch.effects)
        val unknownEnding = TvHandoffReducer.reduce(ending,
            TvEffectFailed("e-nav", origin, 7L, "E", 100_001L, dispatchProvenNotRun = false))
        assertEquals(ending.phase, unknownEnding.state.phase)
        assertEquals(ending.inFlight, unknownEnding.state.inFlight)
        assertEquals("SafeLog", eTag(unknownEnding.effects.single()))
        assertTrue(unknownEnding.effects.none { it is TvClearNavToken || it is TvSendStatus })
        val proven = TvHandoffReducer.reduce(ending,
            TvEffectFailed("e-nav", origin, 7L, "E", 100_001L, dispatchProvenNotRun = true))
        assertTrue(proven.state.phase is TvFailed)
        assertTrue(proven.state.inFlight.isEmpty())
        assertEquals(1, proven.effects.count { it is TvClearNavToken && it.discardTemporaryGenerator })
        assertTrue(proven.effects.none { it is TvSendStatus && it.status.state == HandoffState.STARTED })
    }

    @Test
    fun rule15_tv_ending_absolute_deadline_becomes_unknown_keeps_registration_late_accept_log_only() {
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff()
        val op = launchOp(7L, h0, c)
        val launching = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = true, mainReady = true, navigateEmitted = true),
            mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), seq = 50L, nextOp = 10L)
        val ending = TvHandoffReducer.reduce(launching, TvLaunchDeadline(origin, 7L, h0.id, 100_000L)).state
        val early = TvHandoffReducer.reduce(ending, TvEndingDeadline(origin, 7L, 109_999L))
        assertEquals(ending.copy(effectSeq = ending.effectSeq + 1L), early.state)
        assertEquals("SafeLog", eTag(early.effects.single()))
        val expired = TvHandoffReducer.reduce(ending, TvEndingDeadline(origin, 7L, 110_000L))
        val unknown = expired.state.phase as TvUnknown
        assertEquals(h0.id, unknown.handoffId)
        assertEquals(origin, unknown.origin)
        assertEquals(7L, unknown.actorOpId)
        assertEquals(TvEndReason.TIMEOUT, unknown.reason)
        assertTrue(expired.state.inFlight.isEmpty())
        assertTrue(expired.effects.isEmpty())
        assertTrue(expired.state.phase is TvUnknown)
        val late = TvHandoffReducer.reduce(expired.state,
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateAccepted("nav-7"), 110_001L))
        assertEquals(expired.state.phase, late.state.phase)
        assertEquals(listOf(TvSafeLog("tv-52", origin, 7L, "drop", "Dropped", 110_001L, 110_001L)), late.effects)
        assertTrue(late.effects.none { it is TvClearNavToken || it is TvSendStatus })
    }

    @Test
    fun rule16_tv_bound_handoff_cache_complete_emits_one_exact_navigate_from_preserved_handoff() {
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff()
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val await = tstate(c, TvAwaitHandoff(op7, b, 61_000L), emptyMap(), seq = 50L, nextOp = 10L)
        val accepted = TvHandoffReducer.reduce(await, TvWireHandoff(origin, 7L, h0, 20_000L))
        val launch = accepted.state.phase as TvLaunching
        assertEquals(op7.actorOpId, launch.op.actorOpId)
        assertEquals(h0, launch.op.handoff)
        assertEquals("nav-7-51", launch.navRef)
        assertEquals(30_000L, launch.launchDeadlineMs)
        assertEquals(false, launch.cacheDone)
        assertEquals(true, launch.mainReady)
        assertEquals(false, launch.navigateEmitted)
        assertEquals(listOf(
            TvNewToken("tv-51", origin, 7L, "nav-7-51", 20_000L, 20_000L),
            TvSendStatus("tv-52", origin, 7L, HandoffStatus(h0.id, HandoffState.RECEIVED), 20_000L, 30_000L),
            TvCacheWrite("tv-53", origin, 7L, h0, 20_000L, 30_000L),
        ), accepted.effects)
        val cached = TvHandoffReducer.reduce(accepted.state, TvEffectDone("tv-53", origin, 7L, TvDone.CacheDone(true), 20_001L))
        val navEffect = cached.effects.single() as TvNavigate
        assertEquals("tv-54", navEffect.effectId)
        assertEquals(origin, navEffect.origin)
        assertEquals(7L, navEffect.actorOpId)
        assertEquals("nav-7-51", navEffect.navRef)
        assertEquals(h0, navEffect.handoff)
        assertEquals(h0.header, navEffect.handoff.header)
        assertEquals(h0.episode, navEffect.handoff.episode)
        assertEquals(h0.links, navEffect.handoff.links)
        assertEquals(h0.subs, navEffect.handoff.subs)
        assertEquals(20_001L, navEffect.at)
        assertEquals(30_001L, navEffect.boundUntil)
        assertEquals(true, (cached.state.phase as TvLaunching).navigateEmitted)
        val duplicate = TvHandoffReducer.reduce(cached.state, TvWireHandoff(origin, 7L, h0, 20_002L))
        assertEquals(cached.state.copy(effectSeq = cached.state.effectSeq + 1L), duplicate.state)
        assertTrue(duplicate.effects.single() is TvSafeLog)
        assertTrue(duplicate.effects.none { it is TvCacheWrite || it is TvNavigate || it is TvPersistBinding })
        val other = handoff("handoff-2", ProfileBindingRef(2, 4, "3".repeat(32)))
        val busy = TvHandoffReducer.reduce(cached.state, TvWireHandoff(origin, 7L, other, 20_003L))
        assertEquals(cached.state.copy(effectSeq = cached.state.effectSeq + 1L), busy.state)
        assertEquals(listOf(TvSendStatus("tv-55", origin, 7L,
            HandoffStatus("handoff-2", HandoffState.REJECTED, HandoffReason.busy), 20_003L, 30_003L)), busy.effects)
        // Fresh bound Handoff via store lookup follows the same cache -> single exact Navigate chain.
        val validating = tstate(c, TvValidating(h0, 7L, origin, "e-lookup"),
            mapOf("e-lookup" to pending(TvInFlight.Lookup, 11_000L)), seq = 50L, nextOp = 10L)
        val looked = TvHandoffReducer.reduce(validating, TvEffectDone("e-lookup", origin, 7L, TvDone.Lookup(b), 20_000L))
        val lookedLaunch = looked.state.phase as TvLaunching
        assertEquals("nav-7-51", lookedLaunch.navRef)
        assertEquals(h0, lookedLaunch.op.handoff)
        val lookedCache = looked.effects.single { it is TvCacheWrite } as TvCacheWrite
        assertEquals(h0, lookedCache.handoff)
        val lookedCached = TvHandoffReducer.reduce(looked.state, TvEffectDone(lookedCache.effectId, origin, 7L, TvDone.CacheDone(true), 20_001L))
        val lookedNav = lookedCached.effects.single() as TvNavigate
        assertEquals(h0, lookedNav.handoff)
        assertEquals("nav-7-51", lookedNav.navRef)
        assertEquals(7L, lookedNav.actorOpId)
        assertEquals(origin, lookedNav.origin)
    }

    @Test
    fun rule18_tv_forget_peer_ends_matching_op_revokes_exact_peer_and_never_other() {
        val c = ctx(); val origin = c.origin()
        val op7 = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", origin)
        val activeA = tstate(c, TvConsenting(op7, TvConsentSubphase.AWAITING_DECISIONS, bindingId = bindingId,
            promptRendered = true, promptResumed = true, consentDeadlineMs = 61_000L),
            mapOf("e" to pending(TvInFlight.Persist, 11_000L)), seq = 50L, nextOp = 10L)
        val forgotten = TvHandoffReducer.reduce(activeA, TvForget(origin, 7L, phoneId, 20_000L))
        assertEquals(1, forgotten.effects.count { it is TvRevokeBinding })
        val revokeA = forgotten.effects.single() as TvRevokeBinding
        assertEquals(TvRevokeBinding("tv-51", origin, 7L, phoneId, 20_000L, 30_000L), revokeA)
        assertTrue(forgotten.state.phase is TvEnded)
        assertTrue(forgotten.state.inFlight.isEmpty())
        assertEquals(null, forgotten.state.ctx)
        // Active op for another peer is untouched by forgetting peerA, except explicit Revoke(peerA).
        val sB = session().copy(authenticatedPeerId = "peer-B")
        val cB = ctx(s = sB)
        val op7B = TvConsentOperation(7L, "req-R", offer("req-R"), phoneProfile, tvProfile, "Living Room TV", cB.origin())
        val activeB = tstate(cB, TvConsenting(op7B, TvConsentSubphase.AWAITING_DECISIONS, bindingId = bindingId,
            promptRendered = true, promptResumed = true, consentDeadlineMs = 61_000L),
            mapOf("e" to pending(TvInFlight.Persist, 11_000L)), seq = 50L, nextOp = 10L)
        val foreign = TvHandoffReducer.reduce(activeB, TvForget(origin, 7L, phoneId, 20_000L))
        assertEquals(activeB.copy(effectSeq = 51L), foreign.state)
        assertEquals(listOf(TvRevokeBinding("tv-51", origin, 7L, phoneId, 20_000L, 30_000L)), foreign.effects)
        assertTrue(foreign.effects.none { it is TvRevokeBinding && it.peerId == "peer-B" })
        val newCtx = c.copy(sessionInstanceId = 2L)
        val reconnected = TvHandoffReducer.reduce(forgotten.state, TvContextChanged(newCtx, origin, 20_100L, 7L))
        val oldHandle = TvHandoffReducer.reduce(reconnected.state, TvOk(TvHandle(origin, 7L), 20_101L))
        assertTrue(oldHandle.effects.single() is TvSafeLog)
        val freshOffer = TvHandoffReducer.reduce(reconnected.state,
            TvWireOffer(newCtx.origin(), 0L, offer("req-R2"), 20_102L))
        assertTrue(freshOffer.state.phase is TvConsenting)
        assertEquals(TvConsentSubphase.NEW_BINDING_ID, (freshOffer.state.phase as TvConsenting).subphase)

        // Forget during Launching/Ending must fence the nav token, preserving queued Navigate and ending registration.
        val h0 = handoff()
        val launchOp7 = launchOp(7L, h0, c)
        val launching = tstate(c, TvLaunching(launchOp7, binding(), "nav-7", 100_000L,
            cacheDone = true, mainReady = true, navigateEmitted = true),
            mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), seq = 50L, nextOp = 10L)
        val forgottenLaunch = TvHandoffReducer.reduce(launching, TvForget(origin, 7L, phoneId, 20_000L))
        assertEquals(TvEnding(launchOp7, binding(), "nav-7", TvEndReason.DISCONNECTED, null, 30_000L),
            forgottenLaunch.state.phase)
        assertEquals(mapOf(
            "e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L),
            "tv-51" to pending(TvInFlight.InvalidateToken("nav-7"), 30_000L),
        ), forgottenLaunch.state.inFlight)
        assertEquals(listOf(
            TvInvalidateToken("tv-51", origin, 7L, "nav-7", 20_000L, 30_000L),
            TvRevokeBinding("tv-52", origin, 7L, phoneId, 20_000L, 30_000L),
        ), forgottenLaunch.effects)
        assertNull(forgottenLaunch.state.ctx)
        val wonLaunch = TvHandoffReducer.reduce(forgottenLaunch.state,
            TvEffectDone("tv-51", origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.WON), 20_001L))
        assertEquals(TvEnded(h0.id, origin, 7L, TvEndReason.DISCONNECTED), wonLaunch.state.phase)
        assertTrue(wonLaunch.state.inFlight.isEmpty())
        assertEquals(listOf(
            TvClearNavToken("tv-53", origin, 7L, "nav-7", true, 20_001L, 30_001L),
        ), wonLaunch.effects)
        val lateNav = TvHandoffReducer.reduce(wonLaunch.state,
            TvEffectDone("e-nav", origin, 7L, TvDone.NavigateAccepted("nav-7"), 20_002L))
        assertEquals(wonLaunch.state.copy(effectSeq = wonLaunch.state.effectSeq + 1L), lateNav.state)
        assertTrue(lateNav.effects.single() is TvSafeLog)
        assertTrue(lateNav.effects.none { it is TvSendStatus || it is TvClearNavToken })

        val ending = TvHandoffReducer.reduce(launching,
            TvLaunchDeadline(origin, 7L, h0.id, 100_000L)).state
        val forgottenEnding = TvHandoffReducer.reduce(ending, TvForget(origin, 7L, phoneId, 100_001L))
        assertEquals(ending.phase, forgottenEnding.state.phase)
        assertEquals(ending.inFlight, forgottenEnding.state.inFlight)
        assertNull(forgottenEnding.state.ctx)
        assertEquals(listOf(
            TvRevokeBinding("tv-52", origin, 7L, phoneId, 100_001L, 110_001L),
        ), forgottenEnding.effects)
        assertTrue(forgottenEnding.effects.none { it is TvClearNavToken || it is TvInvalidateToken })
    }

    @Test
    fun rule20_tv_launch_cache_or_transition_failure_ends_invalidate_then_won_rejects_not_ready_no_nav() {
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff()
        val op = launchOp(7L, h0, c)
        for (kind in listOf(TvInFlight.CacheWrite, TvInFlight.TransitionSettings)) {
            val kindName = if (kind == TvInFlight.CacheWrite) "e-cache" else "e-trans"
            val launching = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = false, mainReady = kind != TvInFlight.TransitionSettings, navigateEmitted = false),
                mapOf(kindName to pending(kind, 11_000L)), seq = 50L, nextOp = 10L)
            val ending = TvHandoffReducer.reduce(launching, TvEffectFailed(kindName, origin, 7L, "E", 20_000L))
            assertEquals(TvEnding(op, b, "nav-7", TvEndReason.FAILURE, null, 30_000L), ending.state.phase)
            assertEquals(mapOf("tv-51" to pending(TvInFlight.InvalidateToken("nav-7"), 30_000L)), ending.state.inFlight)
            assertEquals(listOf(TvInvalidateToken("tv-51", origin, 7L, "nav-7", 20_000L, 30_000L)), ending.effects)
            assertTrue(ending.state.phase !is TvFailed && ending.effects.none { it is TvClearNavToken || it is TvNavigate })
            val won = TvHandoffReducer.reduce(ending.state,
                TvEffectDone("tv-51", origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.WON), 20_001L))
            assertEquals(TvFailed(h0.id, origin, 7L, HandoffFailure.NOT_READY, navRefCleared = true), won.state.phase)
            assertTrue(won.state.inFlight.isEmpty())
            assertEquals(listOf(
                TvClearNavToken("tv-52", origin, 7L, "nav-7", true, 20_001L, 30_001L),
                TvSendStatus("tv-53", origin, 7L, HandoffStatus(h0.id, HandoffState.REJECTED, HandoffReason.not_ready), 20_001L, 30_001L),
            ), won.effects)
            val late = TvHandoffReducer.reduce(won.state,
                TvEffectDone("e-nav", origin, 7L, TvDone.NavigateAccepted("nav-7"), 20_002L))
            assertEquals(won.state.copy(effectSeq = won.state.effectSeq + 1L), late.state)
            assertTrue(late.effects.single() is TvSafeLog)
            assertTrue(late.effects.none { it is TvCacheWrite || it is TvNavigate || it is TvSendStatus })
        }
        // Bound elapsed before navigate also enters Ending via InvalidateToken, never late Navigate.
        val cacheLaunching = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = false, mainReady = true, navigateEmitted = false),
            mapOf("e-cache" to pending(TvInFlight.CacheWrite, 11_000L)), seq = 50L, nextOp = 10L)
        val elapsed = TvHandoffReducer.reduce(cacheLaunching, TvEffectDeadline("e-cache", origin, 7L, 11_000L))
        assertEquals(TvEnding(op, b, "nav-7", TvEndReason.FAILURE, null, 21_000L), elapsed.state.phase)
        assertEquals(mapOf("tv-51" to pending(TvInFlight.InvalidateToken("nav-7"), 21_000L)), elapsed.state.inFlight)
        assertEquals(listOf(TvInvalidateToken("tv-51", origin, 7L, "nav-7", 11_000L, 21_000L)), elapsed.effects)
        assertTrue(elapsed.state.phase !is TvFailed && elapsed.effects.none { it is TvClearNavToken || it is TvNavigate })
    }

    @Test
    fun seeded_random_tv_sequence_invariants_only() {
        val rng = java.util.Random(0xC0FFEEL)
        val c = ctx(); val origin = c.origin(); val b = binding(); val h0 = handoff(); val op = launchOp(7L, h0, c)
        var state = tstate(c, TvLaunching(op, b, "nav-7", 100_000L, cacheDone = true, mainReady = true, navigateEmitted = true),
            mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L)), seq = 50L, nextOp = 10L)
        var time = 20_000L
        var launched = false
        var startedCount = 0
        repeat(300) {
            time += 5_000L
            val invId = state.inFlight.entries.firstOrNull { it.value.kind is TvInFlight.InvalidateToken }?.key ?: "inv-missing"
            val navId = state.inFlight.entries.firstOrNull { it.value.kind is TvInFlight.Navigate }?.key ?: "e-nav"
            val pending = state.inFlight.entries.firstOrNull()?.key ?: "none"
            val endingDeadline = (state.phase as? TvEnding)?.endingDeadlineMs ?: Long.MAX_VALUE
            val events = listOf(
                TvLaunchDeadline(origin, 7L, h0.id, 100_000L),
                TvEffectDeadline(navId, origin, 7L, time),
                TvEffectDeadline(pending, origin, 7L, time),
                TvEffectDone(navId, origin, 7L, TvDone.NavigateAccepted("nav-7"), time),
                TvEffectDone(navId, origin, 7L, TvDone.NavigateRefused("nav-7"), time),
                TvEffectFailed(navId, origin, 7L, "E", time, dispatchProvenNotRun = rng.nextBoolean()),
                TvEffectDone(invId, origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.NAVIGATING), time),
                TvEffectDone(invId, origin, 7L, TvDone.TokensInvalidated("nav-7", TokenInvalidationOutcome.WON), time),
                TvEndingDeadline(origin, 7L, time),
                TvSessionClosed(origin, 7L, time),
                TvContextChanged(c.copy(session = c.session.copy(localProfile = ProfileSnapshot(9, "Other"))), origin, time, 7L),
            )
            val chosen = events[rng.nextInt(events.size)]
            val r = TvHandoffReducer.reduce(state, chosen)
            if (launched) {
                assertTrue("never failure after Launched at $it", r.state.phase !is TvFailed && r.state.phase !is TvUnknown)
            }
            if (r.state.phase is TvLaunched) launched = true
            startedCount += r.effects.count { it is TvSendStatus && it.status.state == HandoffState.STARTED }
            assertTrue("single STARTED notification", startedCount <= 1)
            if (r.state.phase is TvLaunched || r.state.phase is TvFailed || r.state.phase is TvEnded || r.state.phase is TvUnknown) {
                assertTrue("terminal inFlight empty at $it", r.state.inFlight.isEmpty())
            }
            if (chosen is TvEndingDeadline && chosen.at >= endingDeadline) {
                assertTrue("Ending deadline must leave Ending", r.state.phase !is TvEnding)
            }
            state = r.state
        }
        // Drain bounded timers/context: Ending leaves by its absolute timer, Launching by launch timer.
        var guard = 0
        while (guard++ < 10) {
            val ph = state.phase
            if (ph is TvLaunching) {
                state = TvHandoffReducer.reduce(state, TvLaunchDeadline(ph.op.origin, ph.op.actorOpId, ph.op.handoff.id, ph.launchDeadlineMs + 1L)).state
            } else if (ph is TvEnding) {
                val before = state
                state = TvHandoffReducer.reduce(state, TvEndingDeadline(ph.op.origin, ph.op.actorOpId, ph.endingDeadlineMs + 1L)).state
                assertTrue("bounded ending timer leaves Ending", state.phase !is TvEnding || state.phase != before.phase)
            } else if (ph is TvValidating || ph is TvConsenting || ph is TvAwaitHandoff) {
                val opId = when (ph) {
                    is TvValidating -> ph.actorOpId
                    is TvConsenting -> ph.op.actorOpId
                    is TvAwaitHandoff -> ph.op.actorOpId
                }
                state = TvHandoffReducer.reduce(state, TvSessionClosed(origin, opId, time)).state
            } else break
        }
        assertTrue("drained terminal", state.phase is TvIdle || state.phase is TvLaunched || state.phase is TvFailed || state.phase is TvEnded || state.phase is TvUnknown)
        assertTrue("drained inFlight empty", state.inFlight.isEmpty())
    }

    @Test
    fun rule03b_tv_launching_own_settings_transition_pause_keeps_op_only_main_or_bad_gate_ends() {
        val c = ctx(); val settings = ctx(TvHostKind.SETTINGS); val origin = settings.origin()
        val b = binding(); val h0 = handoff(); val op = launchOp(7L, h0, settings)
        val pending = mapOf("e-nav" to pending(TvInFlight.Navigate("nav-7"), 11_000L))
        val launching = tstate(settings, TvLaunching(op, b, "nav-7", 100_000L,
            cacheDone = true, mainReady = false, navigateEmitted = true, ownTransitionPending = true),
            pending, seq = 50L, nextOp = 10L)
        // Settings pause/finish while our own transition is pending: expected, retain op/deadline/pending.
        val pausedCtx = settings.copy(session = settings.session.copy(eligibleLocalHost = false))
        val paused = TvHandoffReducer.reduce(launching, TvContextChanged(pausedCtx, origin, 20_000L, 7L))
        assertEquals(launching.phase, paused.state.phase)
        assertEquals(pending, paused.state.inFlight)
        assertEquals(100_000L, (paused.state.phase as TvLaunching).launchDeadlineMs)
        assertTrue(paused.effects.none { it is TvInvalidateToken || it is TvClearNavToken })
        // Main becomes eligible: clear own-transition pending, deadline unchanged, ready to continue.
        val mainCtx = ctx(TvHostKind.MAIN)
        val moved = TvHandoffReducer.reduce(paused.state, TvContextChanged(mainCtx, origin, 20_001L, 7L))
        val movedPhase = moved.state.phase as TvLaunching
        assertEquals(false, movedPhase.ownTransitionPending)
        assertEquals(100_000L, movedPhase.launchDeadlineMs)
        assertEquals(pending, moved.state.inFlight)
        // Selector/background while own transition pending is not allowed (host MAIN ineligible).
        val selectorCtx = ctx(TvHostKind.MAIN).copy(session = ctx(TvHostKind.MAIN).session.copy(eligibleLocalHost = false))
        val fenced = TvHandoffReducer.reduce(launching, TvContextChanged(selectorCtx, origin, 20_002L, 7L))
        assertTrue(fenced.state.phase is TvEnding)
        assertTrue(fenced.effects.any { it is TvInvalidateToken })
        // Revoked authorization and profile change end the op even while settings host is expected.
        val revoked = TvHandoffReducer.reduce(launching,
            TvContextChanged(pausedCtx.copy(session = pausedCtx.session.copy(localAuthorized = false)), origin, 20_003L, 7L))
        assertTrue(revoked.state.phase is TvEnding)
        val profileChanged = TvHandoffReducer.reduce(launching,
            TvContextChanged(pausedCtx.copy(session = pausedCtx.session.copy(localProfile = ProfileSnapshot(9, "Other"))), origin, 20_004L, 7L))
        assertTrue(profileChanged.state.phase is TvEnding)
        assertTrue(profileChanged.effects.any { it is TvRevokeBinding })
    }

}
