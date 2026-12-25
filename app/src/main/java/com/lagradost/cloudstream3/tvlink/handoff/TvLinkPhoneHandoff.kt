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
    private val phoneResumePositionStore: PhoneResumePositionStore = UpstreamPhoneResumePositionStore,
) : TvLinkHandoffBackend, AutoCloseable {
    private val core = HandoffActorCore("phone")
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingSends = ConcurrentHashMap.newKeySet<kotlinx.coroutines.CompletableDeferred<Unit>>()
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
    private val waiters = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Unit>>()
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

    private var preparationId = 0L
    private var preparing = false
    private var preparingOperationId: String? = null
    @Volatile private var selectedPeer: String? = null

    private fun currentSession(): ProfileBindingSessionContext? = selectedPeer?.let { sessionPort.currentSessionForPeer(it) }
        ?: sessionPort.currentSession().takeIf { selectedPeer == null }
    private val mappedRequests = ConcurrentHashMap<SendToTvRequest, MappedHandoff>()

    override suspend fun send(peerId: String, request: SendToTvRequest) {
        if (closed.get()) throw CancellationException("ClosedHandoff")
        val waiter = kotlinx.coroutines.CompletableDeferred<Unit>()
        pendingSends.add(waiter)
        val accepted = if (closed.get()) false else submit {
            if (preparing || isActivePhase(state.phase)) {
                mutableNotice.value = HandoffText.ALREADY_SENDING
                waiter.complete(Unit)
                return@submit
            }
            preparing = true
            preparingOperationId = request.operationId
            selectedPeer = peerId
            val ticket = ++preparationId
            val issuedAt = clockMillis()
            val initialProfile = currentSession()?.localProfile
            val target = mutableTargets.value.firstOrNull { it.peerId == peerId }
            val name = target?.name?.takeIf { it.isNotBlank() } ?: "TV"
            mutableStatus.value = TvHandoffUpdate(request.operationId, TvHandoffStatus.Sending(name))
            waiters[request.operationId] = waiter
            core.prepare(block = { preflight(request) }, completed = { mapped ->
                if (!preparing || ticket != preparationId) return@prepare
                preparing = false
                val session = currentSession()
                if (initialProfile != null && session?.localProfile != null && session.localProfile != initialProfile) {
                    mutableStatus.value = TvHandoffUpdate(request.operationId,
                        TvHandoffStatus.CantPlay(name, HandoffFailure.PROFILE_MISMATCH))
                    waiters.remove(request.operationId)?.complete(Unit)
                    return@prepare
                }
                val freshTarget = mutableTargets.value.firstOrNull { it.peerId == peerId }
                val connected = freshTarget?.ready == true && session != null && session.authenticatedPeerId == peerId
                val origin = if (connected) refreshSessionContext(session) ?: ActorOrigin(0L, peerId) else ActorOrigin(0L, peerId)
                mappedRequests[request] = mapped
                reduceAndApply(PhoneSend(request, name, peerId, HandoffText.dropsOf(mapped.droppedBySource),
                    targetReady = connected, targetPaired = freshTarget?.let { it.paired || it.ready } ?: false,
                    origin = origin, actorOpId = 0L, at = issuedAt))
            }, failed = { error ->
                if (!preparing || ticket != preparationId) return@prepare
                preparing = false
                TvLinkFailureLog.log("phone-preflight", error)
                val reason = (error as? PreflightFailure)?.reason ?: HandoffFailure.NOT_READY
                mutableStatus.value = TvHandoffUpdate(request.operationId, TvHandoffStatus.CantPlay(name, reason))
                waiters.remove(request.operationId)?.complete(Unit)
            })
        }
        if (!accepted) waiter.cancel()
        try { waiter.await() } catch (cancel: CancellationException) {
            this.cancel(request.operationId)
            throw cancel
        } finally {
            pendingSends.remove(waiter)
        }
    }

    override fun cancel(operationId: String) {
        submit {
            if (preparing && preparingOperationId == operationId) {
                preparing = false
                preparingOperationId = null
                preparationId++
                mappedRequests.clear()
                waiters.remove(operationId)?.cancel()
                mutableStatus.value = TvHandoffUpdate(operationId, TvHandoffStatus.Idle)
                return@submit
            }
            val id = currentActiveId()
            val origin = currentActiveOrigin() ?: return@submit
            if (operationsByActor[id] != operationId) return@submit
            val event: PhoneEvent = if (isActivePhase(state.phase))
                PhoneCancel(PhoneHandle(origin, id), clockMillis())
            else PhoneDismiss(origin, id, clockMillis())
            reduceAndApply(event)
            waiters.remove(operationId)?.cancel()
        }
    }

    private class PreflightFailure(val reason: HandoffFailure) : IllegalStateException()

    private suspend fun preflight(request: SendToTvRequest): MappedHandoff {
        var observed: MappedHandoff? = null
        var reason = "OK"
        var trimmed = 0
        var cannotFitFailure = false
        try {
            return prepareHandoff(request) { raw -> observed = raw }.let { raw ->
                val fitted = try { WireMapper.fitBody(raw) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    cannotFitFailure = true
                    throw PreflightFailure(HandoffFailure.UNSUPPORTED)
                }
                trimmed = raw.links.size - fitted.links.size + raw.subs.size - fitted.subs.size
                observed = fitted
                fitted
            }
        } catch (cancel: CancellationException) {
            reason = "CANCELLED"
            throw cancel
        } catch (error: PreflightFailure) {
            reason = error.reason.name
            throw error
        } catch (error: Exception) {
            reason = "UNSUPPORTED"
            throw error
        } finally {
            val mapped = observed
            val ruleCounts = LinkedHashMap<HandoffDropRule, Int>(mapped?.droppedRules.orEmpty())
            if (cannotFitFailure) {
                ruleCounts[HandoffDropRule.CANNOT_FIT] = (ruleCounts[HandoffDropRule.CANNOT_FIT] ?: 0) + 1
            }
            TvLinkLog.log("preflight in=${request.links.size} sent=${mapped?.links?.size ?: 0} " +
                HandoffDropRule.entries.joinToString(" ") { "${it.name}=${ruleCounts[it] ?: 0}" } +
                " subsIn=${request.subtitles.size} subsSent=${mapped?.subs?.size ?: 0}" +
                " trimmed=${trimmed + (mapped?.overflow?.total ?: 0)} reason=$reason")
        }
    }

    private suspend fun prepareHandoff(request: SendToTvRequest, mappedResult: (MappedHandoff) -> Unit): MappedHandoff {
        val parentId = request.episode.parentId
        val cached = request.headerOverride ?: try { headerCache.read(parentId.toString()) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
            ?: throw PreflightFailure(HandoffFailure.NO_LINKS)
        if (cached.id != parentId) throw PreflightFailure(HandoffFailure.NO_LINKS)
        val stored = try {
            phoneResumePositionStore.read(request.episode.id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }
        TvLinkLog.log(if (stored != null) "tvresume source=phone" else "tvresume source=none")
        val episode = if (stored != null) {
            request.episode.copy(position = stored.position, duration = stored.duration)
        } else {
            request.episode
        }
        val mapped = WireMapper.map(cached, episode, request.links, capabilities, request.subtitles, siblings = request.siblings)
        mappedResult(mapped)
        if (mapped.links.isEmpty()) {
            val reason = if (mapped.droppedRules.isNotEmpty()) {
                HandoffFailure.UNSUPPORTED
            } else {
                HandoffFailure.NO_LINKS
            }
            throw PreflightFailure(reason)
        }
        return mapped
    }

    private fun contextMatchesLive(peerId: String): Boolean {
        val session = currentSession() ?: return false
        return session.authenticatedPeerId == peerId && session.authenticated && session.pinned
    }

    private fun isActivePhase(p: PhonePhase): Boolean =
        p is PhoneCheckBinding || p is PhoneConsenting || p is PhoneSending || p is PhoneConnecting

    fun onPeerForgotten(peerId: String) {
        core.fencePeer(peerId)
        submit {
            val origin = currentActiveOrigin()?.takeIf { it.peerId == peerId }
                ?: ActorOrigin(0L, peerId)
            reduceAndApply(PhoneForget(origin, currentActiveId(), peerId, clockMillis()))
        }
    }

    private fun submit(block: () -> Unit): Boolean = core.post(block)

    private fun submitEvent(event: PhoneEvent) = submit {
        val current = currentSession()
        if (current != null) refreshSessionContext(current)
        reduceAndApply(event)
    }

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
            val current = currentSession()
            if (current == null) {
                state.ctx?.let { core.closeSession(it.origin()); reduceAndApply(PhoneSessionClosed(it.origin(), currentActiveId(), clockMillis())) }
            } else refreshSessionContext(current)
        }
    }

    fun onSessionDisconnected() {
        // Capture ownership before enqueueing; the mailbox may start another operation first.
        val snapshot = state
        val ctx = snapshot.ctx ?: return
        val origin = ctx.origin()
        val owner = when (val phase = snapshot.phase) {
            is PhoneCheckBinding -> phase.op
            is PhoneConsenting -> phase.op
            is PhoneSending -> phase.op
            is PhoneConnecting -> phase.op
            is PhonePlaying -> phase.op
            is PhoneCantPlay -> phase.op
            is PhoneCancelled -> phase.op
            PhoneIdle -> null
        }?.takeIf { it.origin == origin }
        // Zero means this session had no owning operation at capture time.
        val event = PhoneSessionClosed(origin, owner?.actorOpId ?: 0L, clockMillis())
        submit {
            val live = currentSession()
            if (live != null) {
                val liveOrigin = registerSession(live)
                if (liveOrigin != event.origin) core.closeSession(event.origin)
                refreshSessionContext(live)
                return@submit
            }
            core.closeSession(event.origin)
            reduceAndApply(event)
            if (latestOrigin == event.origin) latestOrigin = null
        }
    }

    fun deliverMessage(payload: TvLinkPhoneInbound, session: ProfileBindingSessionContext): Boolean {
        submit {
            val current = currentSession()
            if (current != null) refreshSessionContext(current)
            val key = "${session.authenticatedPeerId}|${session.sessionToken}|${session.sessionGeneration}"
            val origin = originsBySession[key] ?: return@submit
            if (current == null || current.authenticatedPeerId != session.authenticatedPeerId ||
                current.sessionToken != session.sessionToken || current.sessionGeneration != session.sessionGeneration) {
                TvLinkLog.log("op=phone-inbound class=StaleSession")
                return@submit
            }
            val opId = currentActiveId()
            val at = clockMillis()
            val event = when (payload) {
                is TvLinkPhoneInbound.Quote -> PhoneWireQuote(origin, opId, payload.quote, at)
                is TvLinkPhoneInbound.Decision -> PhoneWireDecision(origin, opId, payload.decision, at)
                is TvLinkPhoneInbound.Status -> PhoneWireStatus(origin, opId, payload.status, at)
                is TvLinkPhoneInbound.Offer -> {
                    TvLinkLog.log("op=phone-unexpected-offer error=IllegalStateException")
                    reduceAndApply(PhoneSessionClosed(origin, opId, at))
                    return@submit
                }
                is TvLinkPhoneInbound.PlayerSnapshot -> return@submit
                is TvLinkPhoneInbound.ContinueWatchingRequest -> return@submit
                is TvLinkPhoneInbound.ContinueWatchingCancel -> return@submit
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
            phoneName = prompt.phoneName,
        )
    }

    fun checkTimeouts(nowMillis: Long = clockMillis()): Boolean {
        submit {
            val current = currentSession()
            if (current != null) refreshSessionContext(current)
            else state.ctx?.let { core.closeSession(it.origin()); reduceAndApply(PhoneSessionClosed(it.origin(), currentActiveId(), nowMillis)) }
            driveTimers(nowMillis)
        }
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
        core.update(currentActiveOrigin(), currentActiveId(), isActivePhase(state.phase))
        publishProjection()
        applyEffects(r.effects)
        finishWaiters()
        if (!isActivePhase(state.phase) || (state.phase as? PhoneSending)?.stage == PhoneSendStage.WAITING_STATUS) {
            mappedRequests.clear()
        }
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
            is PhoneSending -> if (p.stage == PhoneSendStage.WAITING_STATUS) p.op.uiOperationId else null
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
                    val binding = irreversible(effect, allowWithoutHost = true) { bindingStore.bindingFor(effect.peerId) }
                    PhoneDone.Lookup(binding)
                }
                is PhoneNewId -> runEffect(effect) {
                    val allowWithoutHost = effect.purpose == IdPurpose.HANDOFF_ID
                    val id = irreversible(effect, allowWithoutHost = allowWithoutHost) {
                        when (effect.purpose) {
                            IdPurpose.CONSENT_REQUEST_ID -> newConsentId()
                            IdPurpose.HANDOFF_ID -> newHandoffId()
                            IdPurpose.BINDING_ID -> ProfileBindingStore.newBindingId()
                        }
                    }
                    PhoneDone.Id(effect.purpose, id)
                }
                is PhoneSendOffer -> runEffect(effect) {
                    val binding = transportBinding(effect.origin, effect.actorOpId)
                    val ok = irreversible(effect) { transport.sendOffer(effect.offer, binding) }
                    if (!ok) throw IllegalStateException("offer-send")
                    PhoneDone.OfferSent(clockMillis())
                }
                is PhoneSendDecision -> runEffect(effect) {
                    val binding = transportBinding(effect.origin, effect.actorOpId)
                    val ok = irreversible(effect, !effect.decision.approved) { transport.sendDecision(effect.decision, binding) }
                    if (!ok) throw IllegalStateException("decision-send")
                    PhoneDone.DecisionSent
                }
                is PhonePersistBinding -> runEffect(effect) {
                    val ok = irreversible(effect) { bindingStore.recordApprovedBinding(
                        authenticatedPeerId = effect.origin.peerId,
                        requestId = effect.requestId,
                        bindingId = effect.bindingId,
                        phoneProfile = effect.phoneProfile,
                        tvProfile = effect.tvProfile,
                        phoneDecision = effect.phoneDecision,
                        tvDecision = effect.tvDecision,
                        stillCurrent = { core.isCurrent(effect.origin, effect.actorOpId) },
                    ) }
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
                        siblings = mapped.siblings.takeIf { it.isNotEmpty() },
                        links = mapped.links,
                        subs = mapped.subs,
                        preferredLink = mapped.preferredLink,
                        startPositionMs = mapped.episode.position,
                        correlationId = effect.request.correlationId,
                    )
                    WireCodec.encode(WireCodec.handoffEnvelope(handoff, sequence = 0L))
                    val binding = transportBinding(effect.origin, effect.actorOpId, allowWithoutHost = true)
                    val ok = irreversible(effect, allowWithoutHost = true) { transport.sendHandoff(handoff, binding) }
                    if (!ok) throw IllegalStateException("handoff-send")
                    val at = clockMillis()
                    PhoneDone.HandoffSent(effect.handoffId, at)
                }
                is PhonePlayLocal -> {
                    mutablePlayedLocally.value = effect.request
                    TvLinkLog.log("op=phone-play-local class=Local")
                }
                is PhoneRevokeBinding -> core.prepare(
                    block = { bindingStore.revokeBinding(effect.peerId) },
                    completed = {}, failed = { TvLinkFailureLog.log("phone-revoke", it) })
                is PhoneConnectAttempt -> startConnectLoop(effect)
            }
        }
    }

    private fun transportBinding(origin: ActorOrigin, actorOpId: Long, allowWithoutHost: Boolean = false): HandoffTransportBinding {
        val session = contextsByOrigin[origin] ?: throw IllegalStateException("no-session")
        val current = currentSession() ?: throw IllegalStateException("closed-session")
        val allowed = if (allowWithoutHost) current.canSendWithBinding() else current.isConsentEligible()
        check(current.authenticatedPeerId == session.authenticatedPeerId && current.sessionToken == session.sessionToken &&
            current.sessionGeneration == session.sessionGeneration && current.localProfile == session.localProfile &&
            allowed) { "stale-session" }
        return HandoffTransportBinding(
            operationToken = actorOpId,
            operationId = actorOpId.toString(),
            session = session,
        )
    }

    private suspend fun mapRequest(request: SendToTvRequest): MappedHandoff =
        mappedRequests[request] ?: throw IllegalStateException("MissingPreflight")

    private fun runEffect(effect: PhoneEffect, block: suspend () -> PhoneDone) {
        val cleanup = effect is PhoneSendDecision && !effect.decision.approved
        core.effect(effect.origin, effect.actorOpId, cleanup,
            (effect.boundUntil - clockMillis()).coerceAtLeast(1L),
            guard = { cleanup || state.inFlight.containsKey(effect.effectId) },
            block = { lease ->
                lease.requireValid()
                block()
            },
            completed = { done -> reduceAndApply(PhoneEffectDone(effect.effectId, effect.origin, effect.actorOpId, done, clockMillis())) },
            failed = { error ->
                TvLinkFailureLog.log("phone-effect", error)
                reduceAndApply(PhoneEffectFailed(effect.effectId, effect.origin, effect.actorOpId, error.javaClass.simpleName, clockMillis()))
            })
    }

    private suspend fun <T> irreversible(
        effect: PhoneEffect,
        cleanup: Boolean = false,
        allowWithoutHost: Boolean = false,
        block: () -> T,
    ): T {
        val lease = core.authorize(effect.origin, effect.actorOpId, cleanup) {
            val captured = contextsByOrigin[effect.origin]
            val current = currentSession()
            val allowed = current != null &&
                (if (allowWithoutHost) current.canSendWithBinding() else current.isConsentEligible())
            val exact = captured != null && current != null && current.authenticatedPeerId == captured.authenticatedPeerId &&
                current.sessionToken == captured.sessionToken && current.sessionGeneration == captured.sessionGeneration &&
                current.localProfile == captured.localProfile && allowed
            exact && (cleanup || state.inFlight.containsKey(effect.effectId))
        } ?: error("EndedEffect")
        return core.irreversible(lease, block)
    }

    private fun startConnectLoop(effect: PhoneConnectAttempt) {
        scope.launch(ioDispatcher) {
            var backoff = 250L
            while (isStillConnecting(effect.actorOpId) && clockMillis() < effect.deadlineMs) {
                try {
                    val remainingAttempt = (effect.deadlineMs - clockMillis()).coerceIn(1L, 2_000L)
                    val ok = kotlinx.coroutines.withTimeoutOrNull(remainingAttempt) { reconnectSaved?.invoke(effect.peerId) ?: false } ?: false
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pendingSends.forEach { it.cancel() }
        pendingSends.removeAll(pendingSends.toSet())
        core.close()
        waiters.values.forEach { it.cancel() }
        waiters.clear()
        mappedRequests.clear()
    }

    /** Explicit local Play here action from UI terminal offer; routed into actor state. */
    fun playHere(request: SendToTvRequest): Boolean {
        val p = state.phase as? PhoneCantPlay ?: return false
        if (p.heldRequest !== request && p.heldRequest?.operationId != request.operationId) return false
        submitEvent(PhonePlayHere(PhoneHandle(p.op.origin, p.op.actorOpId), clockMillis()))
        return true
    }
}
