package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.tvlink.BindingConsentPrompt
import com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneInbound
import com.lagradost.cloudstream3.tvlink.phoneConsentProjection
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Phone actor backend: one single-thread actor owns the approved pure reducer state.
 * Effects execute outside the actor and report completions back as actor events.
 */
internal class TvLinkPhoneHandoff(
    private val sessionPort: HandoffSessionPort,
    private val transport: HandoffTransportPort,
    private val headerCache: HeaderCachePort,
    private val capabilities: ProviderCapabilityLookup,
    private val bindingStore: ProfileBindingStore,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    newConsentRequestId: () -> String = { ProfileBindingStore.newBindingId() },
    newHandoffId: () -> String = { ProfileBindingStore.newBindingId() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    effects: Executor = boundedEffectExecutor(),
    private val effectScope: CoroutineScope? = null,
    private val reconnectSaved: (suspend (String) -> Boolean)? = null,
) : TvLinkHandoffBackend {
    private val actor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tvlink-phone-actor").apply { isDaemon = true }
    }
    private val scope = effectScope ?: CoroutineScope(SupervisorJob() + ioDispatcher)
    private val newConsentId = newConsentRequestId
    private val newHandoffId = newHandoffId
    @Volatile private var state = PhoneActorState()
    @Volatile private var latestOrigin: ActorOrigin? = null
    private val originsBySession = ConcurrentHashMap<String, ActorOrigin>()
    private val contextsByOrigin = ConcurrentHashMap<ActorOrigin, ProfileBindingSessionContext>()
    private var nextSessionInstanceId = 0L
    private var lastRequestId: String? = null
    private var lastTvName: String = "TV"
    private val waiters = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val operationsByActor = ConcurrentHashMap<Long, String>()

    private val mutableTargets = MutableStateFlow<List<TvTarget>>(emptyList())
    override val targets: StateFlow<List<TvTarget>> = mutableTargets

    private val mutableStatus = MutableStateFlow(TvHandoffUpdate(null, TvHandoffStatus.Idle))
    override val status: StateFlow<TvHandoffUpdate> = mutableStatus

    private val mutableConsent = MutableStateFlow<ProfileBindingConsentUiState>(ProfileBindingConsentUiState.Idle)
    val consentState: StateFlow<ProfileBindingConsentUiState> = mutableConsent
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = mutableNotice
    private val mutablePlayedLocally = MutableStateFlow<SendToTvRequest?>(null)
    val playedLocally: StateFlow<SendToTvRequest?> = mutablePlayedLocally

    fun updateTargets(targets: List<TvTarget>) {
        mutableTargets.value = Collections.unmodifiableList(ArrayList(targets))
    }

    override fun isSendable(peerId: String): Boolean {
        val target = mutableTargets.value.firstOrNull { it.peerId == peerId } ?: return false
        return target.playGranted && (target.ready || target.paired)
    }

    override suspend fun send(peerId: String, request: SendToTvRequest) {
        val waiter = CompletableFuture<Unit>()
        val wasActive = isActivePhase(state.phase)
        if (!wasActive) waiters[request.operationId] = waiter
        val at = clockMillis()
        submit {
            val target = mutableTargets.value.firstOrNull { it.peerId == peerId }
            val tvName = target?.name?.takeIf { it.isNotBlank() } ?: "TV"
            val session = sessionPort.currentSession()
            val connected = target?.ready == true && session != null && session.authenticatedPeerId == peerId
            val origin = if (connected) {
                refreshSessionContext(session) ?: ActorOrigin(0L, peerId)
            } else ActorOrigin(0L, peerId)
            val event = PhoneSend(
                request = request,
                tvName = tvName,
                peerId = peerId,
                drops = emptyList(),
                targetReady = connected,
                targetPaired = target?.let { it.paired || it.ready } ?: false,
                origin = origin,
                actorOpId = 0L,
                at = at,
            )
            reduceAndApply(event)
        }
        if (!wasActive) {
            try {
                withContext(ioDispatcher) { waiter.get() }
            } catch (_: Exception) {
                waiters.remove(request.operationId)
            }
        }
    }

    private fun contextMatchesLive(peerId: String): Boolean {
        val session = sessionPort.currentSession() ?: return false
        return session.authenticatedPeerId == peerId && session.authenticated && session.pinned
    }

    private fun isActivePhase(p: PhonePhase): Boolean =
        p is PhoneCheckBinding || p is PhoneConsenting || p is PhoneSending || p is PhoneConnecting

    private fun submit(block: () -> Unit) {
        try {
            actor.execute {
                try { block() } catch (error: Throwable) { TvLinkFailureLog.log("phone-actor", error) }
            }
        } catch (error: Throwable) { TvLinkFailureLog.log("phone-actor-enqueue", error) }
    }

    private fun submitEvent(event: PhoneEvent) = submit { reduceAndApply(event) }

    private fun registerSession(session: ProfileBindingSessionContext): ActorOrigin {
        val key = "${session.authenticatedPeerId}|${session.sessionToken}|${session.sessionGeneration}"
        return originsBySession.computeIfAbsent(key) {
            nextSessionInstanceId += 1L
            val origin = ActorOrigin(nextSessionInstanceId, session.authenticatedPeerId)
            contextsByOrigin[origin] = session
            origin
        }
    }

    /** Refresh fresh session context at actor processing time (trusted owner snapshot). */
    private fun refreshSessionContext(session: ProfileBindingSessionContext?): ActorOrigin? {
        if (session == null) return null
        val origin = registerSession(session)
        contextsByOrigin[origin] = session
        val currentCtx = state.ctx
        val newCtx = PhoneReducerContext(session, origin.sessionInstanceId)
        if (currentCtx?.session != session || currentCtx.sessionInstanceId != origin.sessionInstanceId) {
            if (state.ctx != null || state.phase is PhoneConnecting) {
                val oldOrigin = state.ctx?.origin() ?: currentActiveOrigin() ?: ActorOrigin(0L, session.authenticatedPeerId)
                reduceAndApply(PhoneContextChanged(newCtx, oldOrigin, clockMillis(), currentActiveId()))
            } else {
                reduceAndApply(PhoneContextChanged(newCtx, ActorOrigin(0L, session.authenticatedPeerId), clockMillis(), 0L))
            }
        }
        latestOrigin = origin
        return origin
    }

    fun onSessionChanged(session: ProfileBindingSessionContext?) {
        submit {
            if (session == null) {
                refreshSessionContext(sessionPort.currentSession())
            } else {
                refreshSessionContext(session)
            }
        }
    }

    fun onSessionDisconnected() {
        submit {
            val ctx = state.ctx
            if (ctx != null) {
                val event = PhoneSessionClosed(ctx.origin(), currentActiveId(), clockMillis())
                reduceAndApply(event)
            }
            latestOrigin = null
        }
    }

    fun deliverMessage(payload: TvLinkPhoneInbound, session: ProfileBindingSessionContext): Boolean {
        submit {
            val origin = refreshSessionContext(session) ?: return@submit
            val opId = currentActiveId()
            val at = clockMillis()
            val event = when (payload) {
                is TvLinkPhoneInbound.Quote -> PhoneWireQuote(origin, opId, payload.quote, at)
                is TvLinkPhoneInbound.Decision -> PhoneWireDecision(origin, opId, payload.decision, at)
                is TvLinkPhoneInbound.Status -> PhoneWireStatus(origin, opId, payload.status, at)
                is TvLinkPhoneInbound.Offer -> {
                    TvLinkLog.log("op=phone-unexpected-offer error=IllegalStateException")
                    return@submit
                }
            }
            reduceAndApply(event)
        }
        return true
    }

    fun onProfileBindingQuote(quote: ProfileBindingQuote, session: ProfileBindingSessionContext): Boolean =
        deliverMessage(TvLinkPhoneInbound.Quote(quote), session)

    fun onProfileBindingDecision(decision: ProfileBindingDecision, session: ProfileBindingSessionContext): Boolean =
        deliverMessage(TvLinkPhoneInbound.Decision(decision), session)

    fun onHandoffStatus(status: HandoffStatus, session: ProfileBindingSessionContext): Boolean =
        deliverMessage(TvLinkPhoneInbound.Status(status), session)

    private var cachedPromptOp: PhoneOperation? = null
    private var cachedPromptKey: String? = null

    fun promptOwner(requestId: String): PhoneOperation? {
        val s = state
        val p = s.phase as? PhoneConsenting ?: return null
        if (p.requestId != requestId || p.quote == null) return null
        val key = "${p.op.actorOpId}:${p.requestId}:${p.op.origin.sessionInstanceId}:${p.op.origin.peerId}"
        cachedPromptOp?.takeIf { cachedPromptKey == key }?.let { return it }
        val handle = PhoneHandle(p.op.origin, p.op.actorOpId)
        val op = PhoneOperation(
            allowAction = {
                submitEvent(PhoneAllow(handle, clockMillis()))
                true
            },
            cancelAction = {
                submitEvent(PhoneCancel(handle, clockMillis()))
                true
            },
        )
        cachedPromptKey = key
        cachedPromptOp = op
        return op
    }

    fun bindingConsentPrompt(): BindingConsentPrompt? {
        val prompt = (mutableConsent.value as? ProfileBindingConsentUiState.Prompt)?.prompt ?: return null
        return BindingConsentPrompt(
            requestId = prompt.requestId,
            phoneProfile = prompt.phoneProfile,
            tvName = prompt.tvName,
            tvProfile = prompt.tvProfile,
            role = com.lagradost.cloudstream3.tvlink.BindingConsentRole.PHONE,
        )
    }

    fun checkTimeouts(nowMillis: Long = clockMillis()): Boolean {
        submit { driveTimers(nowMillis) }
        return true
    }

    private fun currentActiveId(): Long = when (val p = state.phase) {
        is PhoneCheckBinding -> p.op.actorOpId
        is PhoneConsenting -> p.op.actorOpId
        is PhoneSending -> p.op.actorOpId
        is PhoneConnecting -> p.op.actorOpId
        is PhonePlaying -> p.op.actorOpId
        is PhoneCantPlay -> p.op.actorOpId
        is PhoneCancelled -> p.op.actorOpId
        PhoneIdle -> 0L
    }

    private fun currentActiveOrigin(): ActorOrigin? = when (val p = state.phase) {
        is PhoneCheckBinding -> p.op.origin
        is PhoneConsenting -> p.op.origin
        is PhoneSending -> p.op.origin
        is PhoneConnecting -> p.op.origin
        is PhonePlaying -> p.op.origin
        is PhoneCantPlay -> p.op.origin
        is PhoneCancelled -> p.op.origin
        PhoneIdle -> null
    }

    private fun reduceAndApply(event: PhoneEvent) {
        val r = PhoneHandoffReducer.reduce(state, event)
        state = r.state
        publishProjection()
        applyEffects(r.effects)
        finishWaiters()
    }

    private fun publishProjection() {
        val s = state
        val op = when (val p = s.phase) {
            is PhoneCheckBinding -> p.op
            is PhoneConsenting -> p.op
            is PhoneSending -> p.op
            is PhoneConnecting -> p.op
            is PhonePlaying -> p.op
            is PhoneCantPlay -> p.op
            is PhoneCancelled -> p.op
            PhoneIdle -> null
        }
        if (op != null) {
            lastTvName = op.tvName
            operationsByActor[op.actorOpId] = op.uiOperationId
        }
        val status = s.status
        val uiId = op?.uiOperationId ?: operationsByActor.values.lastOrNull()
        mutableStatus.value = TvHandoffUpdate(uiId, status)
        val p = s.phase
        if (p is PhoneConsenting) {
            lastRequestId = p.requestId ?: lastRequestId
        }
        mutableConsent.value = phoneConsentProjection(s, lastRequestId, lastTvName)
    }

    private fun finishWaiters() {
        val p = state.phase
        val ui = when (p) {
            is PhoneCantPlay -> p.op.uiOperationId
            is PhonePlaying -> p.op.uiOperationId
            is PhoneCancelled -> p.op.uiOperationId
            else -> null
        }
        if (ui != null) waiters.remove(ui)?.complete(Unit)
    }

    private fun applyEffects(effects: List<PhoneEffect>) {
        for (effect in effects) {
            when (effect) {
                is PhoneSafeLog -> TvLinkLog.log("op=${effect.opLabel} class=${effect.errorClass}")
                is PhoneNotice -> {
                    mutableNotice.value = effect.text
                    TvLinkLog.log("op=phone-notice class=Notice")
                }
                is PhoneLookupBinding -> runEffect(effect) {
                    val binding = bindingStore.bindingFor(effect.peerId)
                    PhoneDone.Lookup(binding)
                }
                is PhoneNewId -> runEffect(effect) {
                    val id = when (effect.purpose) {
                        IdPurpose.CONSENT_REQUEST_ID -> newConsentId()
                        IdPurpose.HANDOFF_ID -> newHandoffId()
                        IdPurpose.BINDING_ID -> ProfileBindingStore.newBindingId()
                    }
                    PhoneDone.Id(effect.purpose, id)
                }
                is PhoneSendOffer -> runEffect(effect) {
                    val binding = transportBinding(effect.origin, effect.actorOpId)
                    val ok = transport.sendOffer(effect.offer, binding)
                    if (!ok) throw IllegalStateException("offer-send")
                    PhoneDone.OfferSent(clockMillis())
                }
                is PhoneSendDecision -> runEffect(effect) {
                    val binding = transportBinding(effect.origin, effect.actorOpId)
                    val ok = transport.sendDecision(effect.decision, binding)
                    if (!ok) throw IllegalStateException("decision-send")
                    PhoneDone.DecisionSent
                }
                is PhonePersistBinding -> runEffect(effect) {
                    val ok = bindingStore.recordApprovedBinding(
                        authenticatedPeerId = effect.origin.peerId,
                        requestId = effect.requestId,
                        bindingId = effect.bindingId,
                        phoneProfile = effect.phoneProfile,
                        tvProfile = effect.tvProfile,
                        phoneDecision = effect.phoneDecision,
                        tvDecision = effect.tvDecision,
                    )
                    PhoneDone.PersistDone(ok)
                }
                is PhoneSendHandoff -> runEffect(effect) {
                    val mapped = mapRequest(effect.request)
                    val handoff = Handoff(
                        id = effect.handoffId,
                        leaseGen = 0L,
                        profile = effect.profileRef,
                        header = mapped.header,
                        episode = mapped.episode,
                        siblings = null,
                        links = mapped.links,
                        subs = mapped.subs,
                        preferredLink = mapped.preferredLink,
                        startPositionMs = mapped.episode.position,
                    )
                    WireCodec.encode(WireCodec.handoffEnvelope(handoff, sequence = 0L))
                    val binding = transportBinding(effect.origin, effect.actorOpId)
                    val ok = transport.sendHandoff(handoff, binding)
                    if (!ok) throw IllegalStateException("handoff-send")
                    val at = clockMillis()
                    val ui = operationsByActor[effect.actorOpId]
                    if (ui != null) waiters.remove(ui)?.complete(Unit)
                    PhoneDone.HandoffSent(effect.handoffId, at)
                }
                is PhonePlayLocal -> {
                    mutablePlayedLocally.value = effect.request
                    TvLinkLog.log("op=phone-play-local class=Local")
                }
                is PhoneRevokeBinding -> scope.launch(ioDispatcher) {
                    try { bindingStore.revokeBinding(effect.peerId) } catch (e: Throwable) { TvLinkFailureLog.log("phone-revoke", e) }
                }
                is PhoneConnectAttempt -> startConnectLoop(effect)
            }
        }
    }

    private fun transportBinding(origin: ActorOrigin, actorOpId: Long): HandoffTransportBinding {
        val session = contextsByOrigin[origin] ?: sessionPort.currentSession()
            ?: throw IllegalStateException("no-session")
        return HandoffTransportBinding(
            operationToken = actorOpId,
            operationId = actorOpId.toString(),
            session = session,
        )
    }

    private suspend fun mapRequest(request: SendToTvRequest): MappedHandoff {
        val parentId = request.episode.parentId
        val cached = headerCache.read(parentId.toString()) ?: throw IllegalStateException("no-header")
        if (cached.id != parentId) throw IllegalStateException("bad-header")
        val mapped = WireMapper.map(cached, request.episode, request.links, capabilities, request.subtitles)
        if (mapped.links.isEmpty() || mapped.hasOverflow) throw IllegalStateException("no-links")
        return mapped
    }

    private fun runEffect(effect: PhoneEffect, block: suspend () -> PhoneDone) {
        scope.launch(ioDispatcher) {
            try {
                val done = block()
                submitEvent(PhoneEffectDone(effect.effectId, effect.origin, effect.actorOpId, done, clockMillis()))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                TvLinkFailureLog.log("phone-effect", error)
                submitEvent(PhoneEffectFailed(effect.effectId, effect.origin, effect.actorOpId, error.javaClass.simpleName, clockMillis()))
            }
        }
    }

    private fun startConnectLoop(effect: PhoneConnectAttempt) {
        scope.launch(ioDispatcher) {
            var backoff = 250L
            while (isStillConnecting(effect.actorOpId) && clockMillis() < effect.deadlineMs) {
                try {
                    val ok = reconnectSaved?.invoke(effect.peerId) ?: false
                    if (ok) return@launch
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("phone-reconnect", error)
                }
                val remaining = effect.deadlineMs - clockMillis()
                if (remaining <= 0L) break
                delay(minOf(backoff, remaining))
                backoff = minOf(backoff * 2L, 2_000L)
            }
            if (isStillConnecting(effect.actorOpId)) {
                submitEvent(PhoneConnectDeadline(effect.origin, effect.actorOpId, maxOf(clockMillis(), effect.deadlineMs)))
            }
        }
    }

    private fun isStillConnecting(actorOpId: Long): Boolean {
        val p = state.phase as? PhoneConnecting ?: return false
        return p.op.actorOpId == actorOpId
    }

    private fun driveTimers(now: Long) {
        var guard = 0
        while (guard++ < 8) {
            val s = state
            val p = s.phase
            val event: PhoneEvent? = when {
                p is PhoneConnecting && now >= p.connectDeadlineMs ->
                    PhoneConnectDeadline(p.op.origin, p.op.actorOpId, now)
                p is PhoneConsenting && p.consentDeadlineMs != null && now >= p.consentDeadlineMs!! ->
                    PhoneConsentDeadline(p.op.origin, p.op.actorOpId, now)
                p is PhoneSending && p.launchDeadlineMs != null && now >= p.launchDeadlineMs!! ->
                    PhoneLaunchDeadline(p.op.origin, p.op.actorOpId, now)
                else -> {
                    val pending = s.inFlight.entries.firstOrNull { it.value.boundUntil <= now }
                    val op = when (p) {
                        is PhoneCheckBinding -> p.op
                        is PhoneConsenting -> p.op
                        is PhoneSending -> p.op
                        else -> null
                    }
                    if (pending != null && op != null) {
                        PhoneEffectDeadline(pending.key, op.origin, op.actorOpId, now)
                    } else null
                }
            }
            if (event == null) break
            reduceAndApply(event)
        }
    }

    /** Explicit local Play here action from UI terminal offer; routed into actor state. */
    fun playHere(request: SendToTvRequest): Boolean {
        val p = state.phase as? PhoneCantPlay ?: return false
        if (p.heldRequest !== request && p.heldRequest?.operationId != request.operationId) return false
        submitEvent(PhonePlayHere(PhoneHandle(p.op.origin, p.op.actorOpId), clockMillis()))
        return true
    }
}
