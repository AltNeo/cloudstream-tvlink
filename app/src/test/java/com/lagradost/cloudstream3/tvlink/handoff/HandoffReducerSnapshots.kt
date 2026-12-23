package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef

/** Full canonical payload snapshots used only to express explicit expected cell data. */
internal object HandoffReducerSnapshots {
    private fun esc(s: String?): String = s?.replace("\\", "\\\\")?.replace("|", "\\p")?.replace("\n", "\\n") ?: "<null>"
    private fun origin(o: ActorOrigin): String = "origin(${o.sessionInstanceId},${esc(o.peerId)})"
    private fun profile(p: ProfileSnapshot?): String =
        if (p == null) "<null>" else "profile(${p.accountKeyIndex},${esc(p.profileName)},locked=${p.locked})"
    private fun snapSession(s: ProfileBindingSessionContext?): String =
        if (s == null) "<null>" else "session(peer=${esc(s.authenticatedPeerId)},local=${esc(s.localDeviceId)},token=${esc(s.sessionToken)},gen=${s.sessionGeneration},pin=${s.pinned},auth=${s.authenticated},grant=${s.playGranted},eligible=${s.eligibleLocalHost},authorized=${s.localAuthorized},profile=${profile(s.localProfile)},name=${esc(s.localDeviceName)})"
    private fun phoneCtx(c: PhoneReducerContext?): String =
        if (c == null) "<null>" else "phoneCtx(instance=${c.sessionInstanceId},${snapSession(c.session)})"
    private fun tvCtx(c: TvHostContext?): String =
        if (c == null) "<null>" else "tvCtx(instance=${c.sessionInstanceId},host=${c.hostKind},${snapSession(c.session)})"
    private fun request(r: SendToTvRequest): String =
        "request(op=${esc(r.operationId)},episodeId=${r.episode.id},links=${r.links.size},subs=${r.subtitles.size})"
    private fun ref(r: ProfileBindingRef): String =
        "ref(peer=${esc(r.peerId)},phoneIdx=${r.phoneAccountKeyIndex},tvIdx=${r.tvAccountKeyIndex},binding=${esc(r.bindingId)})"
    private fun binding(b: ProfileBinding): String =
        "binding(peer=${esc(b.peerId)},phoneIdx=${b.phoneAccountKeyIndex},tvIdx=${b.tvAccountKeyIndex},phoneName=${esc(b.phoneProfileName)},tvName=${esc(b.tvProfileName)},id=${esc(b.bindingId)})"
    private fun offer(o: ProfileBindingOffer): String =
        "offer(req=${esc(o.requestId)},phoneIdx=${o.phoneAccountKeyIndex},phoneName=${esc(o.phoneProfileName)},phone=${esc(o.phoneName)})"
    private fun quote(q: ProfileBindingQuote): String =
        "quote(req=${esc(q.requestId)},tvIdx=${q.tvAccountKeyIndex},tvName=${esc(q.tvProfileName)},tv=${esc(q.tvName)},phone=${esc(q.phoneName)},id=${esc(q.bindingId)})"
    private fun decision(d: ProfileBindingDecision?): String =
        if (d == null) "<null>" else "decision(req=${esc(d.requestId)},approved=${d.approved},binding=${esc(d.bindingId)})"
    private fun handoff(h: Handoff): String =
        "handoff(id=${esc(h.id)},lease=${h.leaseGen},profile=${ref(h.profile)},header=${esc(h.header.apiName)}/${esc(h.header.url)}/${h.header.type}/${esc(h.header.name)}/${esc(h.header.poster)}/${h.header.id},episode=${esc(h.episode.headerName)}/${esc(h.episode.name)}/${esc(h.episode.poster)}/${h.episode.episode}/${h.episode.seasonIndex}/${h.episode.season}/${esc(h.episode.data)}/${esc(h.episode.apiName)}/${h.episode.id}/${h.episode.index}/${h.episode.position}/${h.episode.duration}/${h.episode.isFiller}/${h.episode.tvType}/${h.episode.parentId}/${h.episode.videoWatchState}/${h.episode.totalEpisodeIndex}/${h.episode.airDate}/${h.episode.runTime},siblings=${h.siblings?.size},links=${h.links.size},subs=${h.subs.size},preferred=${h.preferredLink},start=${h.startPositionMs})"
    private fun status(s: TvHandoffStatus): String = when (s) {
        TvHandoffStatus.Idle -> "Idle"
        is TvHandoffStatus.Sending -> "Sending(tv=${esc(s.tvName)},drops=${s.drops.joinToString(",") { "${esc(it.name)}:${it.count}" }})"
        is TvHandoffStatus.Playing -> "Playing(tv=${esc(s.tvName)},drops=${s.drops.joinToString(",") { "${esc(it.name)}:${it.count}" }})"
        is TvHandoffStatus.CantPlay -> "CantPlay(tv=${esc(s.tvName)},fail=${s.failure},detail=${esc(s.detail)},can=${s.canPlayHere})"
        TvHandoffStatus.Declined -> "Declined"
    }
    private fun wireStatus(s: HandoffStatus): String =
        "wireStatus(id=${esc(s.id)},state=${s.state},reason=${s.reason},detail=${esc(s.reasonDetail)})"

    private fun phoneOp(o: PhoneReducerOperation): String =
        "phoneOp(actorId=${o.actorOpId},uiOp=${esc(o.uiOperationId)},peer=${esc(o.peerId)},tv=${esc(o.tvName)},req=${request(o.request)},${origin(o.origin)},profile=${profile(o.phoneProfile)},drops=${o.drops.joinToString(",") { "${esc(it.name)}:${it.count}" }})"
    private fun phonePending(p: PendingEffect<PhoneInFlight>): String {
        val k = when (val x = p.kind) {
            PhoneInFlight.Lookup -> "Lookup"
            is PhoneInFlight.NewId -> "NewId(${x.purpose})"
            PhoneInFlight.SendOffer -> "SendOffer"
            PhoneInFlight.SendDecision -> "SendDecision"
            PhoneInFlight.Persist -> "Persist"
            is PhoneInFlight.SendHandoff -> "SendHandoff(${esc(x.handoffId)})"
        }
        return "pending($k,bound=${p.boundUntil})"
    }
    private fun phonePhase(p: PhonePhase): String = when (p) {
        PhoneIdle -> "PhoneIdle"
        is PhoneCheckBinding -> "CheckBinding(op=${phoneOp(p.op)},lookup=${esc(p.lookupEffectId)})"
        is PhoneConsenting -> "Consenting(op=${phoneOp(p.op)},sub=${p.subphase},req=${esc(p.requestId)},quote=${p.quote?.let(::quote)},local=${p.localApproved},tv=${p.tvApproved},pd=${decision(p.phoneDecision)},td=${decision(p.tvDecision)},deadline=${p.consentDeadlineMs},issued=${p.offerIssuedAtMs},sent=${p.offerSentAtMs})"
        is PhoneSending -> "Sending(op=${phoneOp(p.op)},stage=${p.stage},handoff=${esc(p.handoffId)},ref=${p.profileRef?.let(::ref)},launchDeadline=${p.launchDeadlineMs})"
        is PhonePlaying -> "Playing(op=${phoneOp(p.op)})"
        is PhoneCantPlay -> "CantPlay(op=${phoneOp(p.op)},fail=${p.failure},detail=${esc(p.detail)},can=${p.canPlayHere},held=${p.heldRequest?.let(::request)})"
        is PhoneCancelled -> "Cancelled(op=${phoneOp(p.op)})"
    }
    fun phoneState(s: PhoneActorState): String =
        "state(ctx=${phoneCtx(s.ctx)},phase=${phonePhase(s.phase)},status=${status(s.status)},inflight=[${s.inFlight.entries.joinToString(",") { "${esc(it.key)}=${phonePending(it.value)}" }}],seq=${s.effectSeq},nextOp=${s.nextOperationId})"
    fun phoneEffect(e: PhoneEffect): String {
        val head = "effect(id=${esc(e.effectId)},${origin(e.origin)},op=${e.actorOpId},at=${e.at},bound=${e.boundUntil})"
        val body = when (e) {
            is PhoneSafeLog -> "safeLog(label=${esc(e.opLabel)},error=${esc(e.errorClass)})"
            is PhoneNotice -> "notice(text=${esc(e.text)})"
            is PhoneLookupBinding -> "lookup(peer=${esc(e.peerId)})"
            is PhoneNewId -> "newId(purpose=${e.purpose})"
            is PhoneSendOffer -> "offer(${offer(e.offer)})"
            is PhoneSendDecision -> "sendDecision(decision=${decision(e.decision)})"
            is PhonePersistBinding -> "persist(req=${esc(e.requestId)},binding=${esc(e.bindingId)},phone=${profile(e.phoneProfile)},tv=${profile(e.tvProfile)},pd=${decision(e.phoneDecision)},td=${decision(e.tvDecision)})"
            is PhoneSendHandoff -> "sendHandoff(req=${request(e.request)},handoff=${esc(e.handoffId)},ref=${ref(e.profileRef)})"
            is PhonePlayLocal -> "playLocal(req=${request(e.request)})"
            is PhoneRevokeBinding -> "revoke(peer=${esc(e.peerId)})"
        }
        return "$head:$body"
    }
    fun phoneCell(s: PhoneActorState, effects: List<PhoneEffect>): String =
        phoneState(s) + "|effects[" + effects.joinToString(";") { phoneEffect(it) } + "]"

    private fun tvOp(o: TvConsentOperation): String =
        "consentOp(actorId=${o.actorOpId},req=${esc(o.requestId)},offer=${offer(o.offer)},phone=${profile(o.phoneProfile)},tv=${profile(o.tvProfile)},tvName=${esc(o.tvName)},${origin(o.origin)})"
    private fun tvLaunchOp(o: TvReducerLaunchOperation): String =
        "launchOp(actorId=${o.actorOpId},${origin(o.origin)},handoff=${handoff(o.handoff)})"
    private fun tvPending(p: TvPendingEffect): String {
        val k = when (val x = p.kind) {
            TvInFlight.Lookup -> "Lookup"
            is TvInFlight.NewId -> "NewId(${x.purpose})"
            TvInFlight.SendQuote -> "SendQuote"
            TvInFlight.Persist -> "Persist"
            TvInFlight.CacheWrite -> "CacheWrite"
            TvInFlight.TransitionSettings -> "TransitionSettings"
            is TvInFlight.Navigate -> "Navigate(${esc(x.navRef)})"
            is TvInFlight.InvalidateToken -> "InvalidateToken(${esc(x.navRef)})"
        }
        return "pending($k,bound=${p.boundUntil})"
    }
    private fun tvPhase(p: TvPhase): String = when (p) {
        TvIdle -> "TvIdle"
        is TvValidating -> "Validating(handoff=${handoff(p.handoff)},actorId=${p.actorOpId},${origin(p.origin)},lookup=${esc(p.lookupEffectId)})"
        is TvConsenting -> "Consenting(op=${tvOp(p.op)},sub=${p.subphase},binding=${esc(p.bindingId)},rendered=${p.promptRendered},resumed=${p.promptResumed},phone=${p.phoneApproved},tv=${p.tvApproved},pd=${decision(p.phoneDecision)},td=${decision(p.tvDecision)},deadline=${p.consentDeadlineMs})"
        is TvAwaitHandoff -> "AwaitHandoff(op=${tvOp(p.op)},binding=${binding(p.binding)},deadline=${p.consentDeadlineMs})"
        is TvLaunching -> "Launching(op=${tvLaunchOp(p.op)},binding=${binding(p.binding)},nav=${esc(p.navRef)},deadline=${p.launchDeadlineMs},cache=${p.cacheDone},main=${p.mainReady},navEmitted=${p.navigateEmitted})"
        is TvEnding -> "Ending(op=${tvLaunchOp(p.op)},binding=${binding(p.binding)},nav=${esc(p.navRef)},reason=${p.reason},outcome=${p.outcome})"
        is TvLaunched -> "Launched(handoff=${handoff(p.handoff)},${origin(p.origin)},actorId=${p.actorOpId})"
        is TvFailed -> "Failed(handoff=${esc(p.handoffId)},origin=${p.origin?.let(::origin)},actorId=${p.actorOpId},fail=${p.failure},cleared=${p.navRefCleared})"
        is TvEnded -> "Ended(req=${esc(p.requestId)},origin=${p.origin?.let(::origin)},actorId=${p.actorOpId},reason=${p.reason})"
    }
    fun tvState(s: TvActorState): String =
        "state(ctx=${tvCtx(s.ctx)},phase=${tvPhase(s.phase)},inflight=[${s.inFlight.entries.joinToString(",") { "${esc(it.key)}=${tvPending(it.value)}" }}],seq=${s.effectSeq},nextOp=${s.nextOperationId})"
    fun tvEffect(e: TvEffect): String {
        val head = "effect(id=${esc(e.effectId)},${origin(e.origin)},op=${e.actorOpId},at=${e.at},bound=${e.boundUntil})"
        val body = when (e) {
            is TvSafeLog -> "safeLog(label=${esc(e.opLabel)},error=${esc(e.errorClass)})"
            is TvLookupBinding -> "lookup(peer=${esc(e.peerId)})"
            is TvNewId -> "newId(purpose=${e.purpose})"
            is TvSendQuote -> "sendQuote(quote=${quote(e.quote)})"
            is TvSendDecision -> "sendDecision(decision=${decision(e.decision)})"
            is TvPersistBinding -> "persist(req=${esc(e.requestId)},binding=${esc(e.bindingId)},phone=${profile(e.phoneProfile)},tv=${profile(e.tvProfile)},pd=${decision(e.phoneDecision)},td=${decision(e.tvDecision)})"
            is TvRevokeBinding -> "revoke(peer=${esc(e.peerId)})"
            is TvNewToken -> "newToken(nav=${esc(e.navRef)})"
            is TvInvalidateToken -> "invalidateToken(nav=${esc(e.navRef)})"
            is TvClearNavToken -> "clearNav(nav=${esc(e.navRef)},discard=${e.discardTemporaryGenerator})"
            is TvCacheWrite -> "cache(handoff=${handoff(e.handoff)})"
            is TvTransitionSettingsToMain -> "transitionSettings"
            is TvNavigate -> "navigate(nav=${esc(e.navRef)},handoff=${handoff(e.handoff)})"
            is TvSendStatus -> "sendStatus(${wireStatus(e.status)})"
        }
        return "$head:$body"
    }
    fun tvCell(s: TvActorState, effects: List<TvEffect>): String =
        tvState(s) + "|effects[" + effects.joinToString(";") { tvEffect(it) } + "]"
}
