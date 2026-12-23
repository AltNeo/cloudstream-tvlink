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
    private fun handoff(id: String = "handoff-1", ref: ProfileBindingRef = ProfileBindingRef(phoneId, 2, 4, bindingId)) = Handoff(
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
            "HandoffSecond" to TvWireHandoff(origin, activeId, handoff("handoff-2", ProfileBindingRef(phoneId, 2, 4, bindingIdOther)), at),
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

    private data class Exp(val phase: String? = null, val effects: List<String> = emptyList())
    private val fixtures = buildFixtures()
    private val expected = HashMap<String, Exp>()
    private fun exp(state: String, event: String, phase: String? = null, vararg effects: String) {
        expected["$state|$event"] = Exp(phase, effects.toList())
    }

    private fun buildExpected() {
        val names = fixtures.map { it.name }
        for (s in names) for (e in allEventNames) expected["$s|$e"] = Exp(null, listOf("SafeLog"))
        for (s in names) { exp(s, "CtxSame"); exp(s, "HostMain") }
        // Idle.
        exp("Idle", "OfferNew", "Consenting:NEW_BINDING_ID", "NewId:BINDING_ID")
        exp("Idle", "HandoffNew", "Validating", "Lookup")
        exp("Idle", "HandoffSecond", "Validating", "Lookup")
        exp("Idle", "ProfileLocked", null, "Revoke")
        exp("Idle", "ProfileSwitch", null, "Revoke")
        for (e in listOf("SessionClosed", "GrantLoss", "Selector", "Pause")) exp("Idle", e)
        // Validating.
        exp("Validating", "OfferNew", null, "Decision:false")
        exp("Validating", "HandoffSecond", null, "Status:REJECTED:busy")
        exp("Validating", "DoneLookup", "Launching:cache=false:main=true:nav=false", "NewToken", "Status:RECEIVED:-", "Cache")
        exp("Validating", "DoneLookupNone", "Idle", "Status:REJECTED:profile_mismatch", "Revoke")
        exp("Validating", "FailedLookup", "Failed", "Status:REJECTED:not_ready")
        exp("Validating", "DeadlineLookup", "Failed", "Status:REJECTED:not_ready")
        exp("Validating", "ProfileLocked", "Failed", "Revoke", "Status:REJECTED:profile_locked")
        exp("Validating", "ProfileSwitch", "Failed", "Revoke", "Status:REJECTED:profile_mismatch")
        exp("Validating", "SessionClosed", "Failed")
        for (e in listOf("GrantLoss", "Selector", "Pause")) exp("Validating", e, "Failed", "Status:REJECTED:not_ready")
        // Consenting fixtures.
        val consentStates = listOf("ConsentingNewBinding", "ConsentingSendQuote", "ConsentingAwaitDecisions", "ConsentingAwaitLocalOk", "ConsentingPersist")
        for (s in consentStates) {
            exp(s, "OfferNew", null, "Decision:false")
            exp(s, "HandoffNew", null, "Status:REJECTED:busy")
            exp(s, "HandoffSecond", null, "Status:REJECTED:busy")
            exp(s, "Cancel", "Ended:DECLINED", "Decision:false")
            exp(s, "DeadlineConsent", "Ended:CONSENT_TIMEOUT", "Decision:false")
            exp(s, "ProfileLocked", "Ended:PROFILE_LOCKED", "Revoke", "Decision:false")
            exp(s, "ProfileSwitch", "Ended:PROFILE_MISMATCH", "Revoke", "Decision:false")
            exp(s, "SessionClosed", "Ended:DISCONNECTED", "Decision:false")
            for (e in listOf("GrantLoss", "Selector", "Pause")) exp(s, e, "Ended:NOT_READY", "Decision:false")
        }
        for (s in listOf("ConsentingSendQuote", "ConsentingAwaitDecisions", "ConsentingAwaitLocalOk")) {
            exp(s, "DecisionDeclined", "Ended:DECLINED", "Decision:false")
        }
        exp("ConsentingSendQuote", "DecisionApproved", "Consenting:AWAITING_DECISIONS")
        exp("ConsentingAwaitDecisions", "DecisionApproved")
        exp("ConsentingAwaitDecisions", "PromptVisible")
        exp("ConsentingAwaitDecisions", "Ok")
        exp("ConsentingAwaitLocalOk", "PromptVisible")
        exp("ConsentingAwaitLocalOk", "Ok", "Consenting:PERSISTING", "Persist")
        exp("ConsentingPersist", "DonePersistTrue", "AwaitHandoff", "Decision:true")
        exp("ConsentingPersist", "DonePersistFalse", "Failed", "Decision:false")
        exp("ConsentingNewBinding", "DoneNewId", "Consenting:SENDING_QUOTE", "Quote")
        exp("ConsentingSendQuote", "DoneQuote", "Consenting:AWAITING_DECISIONS")
        for ((s, e) in listOf("ConsentingNewBinding" to "FailedNewId", "ConsentingNewBinding" to "DeadlineNewId",
            "ConsentingSendQuote" to "FailedQuote", "ConsentingSendQuote" to "DeadlineQuote",
            "ConsentingPersist" to "FailedPersist", "ConsentingPersist" to "DeadlinePersist")) {
            exp(s, e, "Failed", "Decision:false")
        }
        // AwaitHandoff.
        exp("AwaitHandoff", "OfferNew", null, "Decision:false")
        exp("AwaitHandoff", "HandoffNew", "Launching:cache=false:main=true:nav=false", "NewToken", "Status:RECEIVED:-", "Cache")
        exp("AwaitHandoff", "HandoffSecond", null, "Status:REJECTED:busy")
        exp("AwaitHandoff", "DeadlineConsent", "Ended:CONSENT_TIMEOUT")
        exp("AwaitHandoff", "ProfileLocked", "Ended:PROFILE_LOCKED", "Revoke")
        exp("AwaitHandoff", "ProfileSwitch", "Ended:PROFILE_MISMATCH", "Revoke")
        exp("AwaitHandoff", "SessionClosed", "Ended:DISCONNECTED")
        for (e in listOf("GrantLoss", "Selector", "Pause")) exp("AwaitHandoff", e, "Ended:NOT_READY")
        // Launching fixtures.
        val launchStates = listOf("LaunchingCaching", "LaunchingNavigate", "LaunchingSettings")
        for (s in launchStates) {
            exp(s, "OfferNew", null, "Decision:false")
            exp(s, "HandoffSecond", null, "Status:REJECTED:busy")
            exp(s, "DeadlineLaunch", "Ending:TIMEOUT:-", "InvalidateToken")
            exp(s, "ProfileLocked", "Ending:PROFILE_LOCKED:-", "Revoke", "InvalidateToken")
            exp(s, "ProfileSwitch", "Ending:PROFILE_MISMATCH:-", "Revoke", "InvalidateToken")
            exp(s, "SessionClosed", "Ending:DISCONNECTED:-", "InvalidateToken")
            for (e in listOf("GrantLoss", "Selector", "Pause")) exp(s, e, "Ending:PAUSE:-", "InvalidateToken")
        }
        exp("LaunchingCaching", "DoneCacheTrue", "Launching:cache=true:main=true:nav=true", "Navigate")
        exp("LaunchingCaching", "DoneCacheFalse", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingCaching", "FailedCache", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingCaching", "DeadlineCache", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingNavigate", "DoneNavAccepted", "Launched", "ClearNav:false", "Status:STARTED:-")
        exp("LaunchingNavigate", "DoneNavRefused", "Failed", "ClearNav:true")
        exp("LaunchingNavigate", "FailedNavigate", "Failed", "ClearNav:true")
        exp("LaunchingNavigate", "DeadlineNavigate", "Failed", "ClearNav:true")
        exp("LaunchingSettings", "DoneCacheTrue", "Launching:cache=true:main=false:nav=false")
        exp("LaunchingSettings", "DoneCacheFalse", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingSettings", "DoneTransition", "Launching:cache=false:main=true:nav=false")
        exp("LaunchingSettings", "FailedCache", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingSettings", "FailedTransition", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingSettings", "DeadlineCache", "Ending:FAILURE:-", "InvalidateToken")
        exp("LaunchingSettings", "DeadlineTransition", "Ending:FAILURE:-", "InvalidateToken")
        // Ending fixtures.
        exp("EndingInvalidating", "OfferNew", null, "Decision:false")
        exp("EndingInvalidating", "HandoffSecond", null, "Status:REJECTED:busy")
        exp("EndingInvalidating", "DoneTokensWon", "Failed", "ClearNav:true")
        exp("EndingInvalidating", "DoneTokensNavigating", "Failed", "ClearNav:true")
        exp("EndingInvalidating", "FailedInvalidate", "Failed", "ClearNav:true")
        exp("EndingInvalidating", "DeadlineInvalidate", "Failed", "ClearNav:true")
        exp("EndingNavigating", "OfferNew", null, "Decision:false")
        exp("EndingNavigating", "HandoffSecond", null, "Status:REJECTED:busy")
        exp("EndingNavigating", "DoneTokensWon", "Failed", "ClearNav:true")
        exp("EndingNavigating", "DoneTokensNavigating", "Ending:TIMEOUT:NAVIGATING")
        exp("EndingNavigating", "DoneNavAccepted", "Launched", "ClearNav:false", "Status:STARTED:-")
        exp("EndingNavigating", "DoneNavRefused", "Failed", "ClearNav:true")
        exp("EndingNavigating", "FailedNavigate", "Failed", "ClearNav:true")
        exp("EndingNavigating", "FailedInvalidate", "Failed", "ClearNav:true")
        exp("EndingNavigating", "DeadlineNavigate", "Failed", "ClearNav:true")
        exp("EndingNavigating", "DeadlineInvalidate", "Failed", "ClearNav:true")
        exp("EndingAwaitNav", "OfferNew", null, "Decision:false")
        exp("EndingAwaitNav", "HandoffSecond", null, "Status:REJECTED:busy")
        exp("EndingAwaitNav", "DoneNavAccepted", "Launched", "ClearNav:false", "Status:STARTED:-")
        exp("EndingAwaitNav", "DoneNavRefused", "Failed", "ClearNav:true")
        exp("EndingAwaitNav", "FailedNavigate", "Failed", "ClearNav:true")
        exp("EndingAwaitNav", "DeadlineNavigate", "Failed", "ClearNav:true")
        for (s in listOf("EndingInvalidating", "EndingNavigating", "EndingAwaitNav")) {
            exp(s, "ProfileLocked", null, "Revoke")
            exp(s, "ProfileSwitch", null, "Revoke")
            for (e in listOf("SessionClosed", "GrantLoss", "Selector", "Pause")) exp(s, e)
        }
        // Terminal states new ops + context.
        for (s in listOf("Launched", "Failed", "Ended")) {
            exp(s, "OfferNew", "Consenting:NEW_BINDING_ID", "NewId:BINDING_ID")
            exp(s, "HandoffNew", "Validating", "Lookup")
            exp(s, "HandoffSecond", "Validating", "Lookup")
            exp(s, "ProfileLocked", "Idle", "Revoke")
            exp(s, "ProfileSwitch", "Idle", "Revoke")
            for (e in listOf("SessionClosed", "GrantLoss", "Selector", "Pause")) exp(s, e, "Idle")
        }
    }

    @Test
    fun matrix_explicit_expected_state_event_data_matches_all_pairs() {
        buildExpected()
        val names = fixtures.map { it.name }
        val covered = names.flatMap { s -> allEventNames.map { e -> "$s|$e" } }.toSet()
        assertEquals("missing expected cells", covered, expected.keys)
        for (f in fixtures) {
            for ((name, event) in eventsFor(f)) {
                val e = expected["${f.name}|$name"] ?: error("missing cell ${f.name}|$name")
                val r = TvHandoffReducer.reduce(f.state, event)
                val actualPhase = pTag(r.state.phase)
                val actualEffects = r.effects.map(::eTag)
                if (e.phase == null) assertEquals("${f.name}|$name phase", pTag(f.state.phase), actualPhase)
                else assertEquals("${f.name}|$name phase", e.phase, actualPhase)
                assertEquals("${f.name}|$name effects", e.effects, actualEffects)
                assertEquals("unique ids ${f.name}|$name", r.effects.map { it.effectId }.distinct().size, r.effects.size)
                assertTrue("bounds ${f.name}|$name", r.effects.all { it.boundUntil >= it.at })
                assertTrue("seq ${f.name}|$name", r.state.effectSeq >= f.state.effectSeq)
            }
        }
    }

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
        assertEquals(listOf("ClearNav:true"), refused.effects.map(::eTag))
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
}
