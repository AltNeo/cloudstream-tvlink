package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.tvlink.handoff.ActorOrigin
import com.lagradost.cloudstream3.tvlink.handoff.MappedWirePlayback
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.TvActorState
import com.lagradost.cloudstream3.tvlink.handoff.TvConsenting
import com.lagradost.cloudstream3.tvlink.handoff.TvConsentSubphase
import com.lagradost.cloudstream3.tvlink.handoff.TvContextChanged
import com.lagradost.cloudstream3.tvlink.handoff.TvDone
import com.lagradost.cloudstream3.tvlink.handoff.TvEffect
import com.lagradost.cloudstream3.tvlink.handoff.TvEffectDeadline
import com.lagradost.cloudstream3.tvlink.handoff.TvEffectDone
import com.lagradost.cloudstream3.tvlink.handoff.TvEffectFailed
import com.lagradost.cloudstream3.tvlink.handoff.TvEnding
import com.lagradost.cloudstream3.tvlink.handoff.TvEndingDeadline
import com.lagradost.cloudstream3.tvlink.handoff.TvEvent
import com.lagradost.cloudstream3.tvlink.handoff.TvHostContext
import com.lagradost.cloudstream3.tvlink.handoff.TvHostKind
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffReducer
import com.lagradost.cloudstream3.tvlink.handoff.TvIdle
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchDeadline
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunching
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.tvlink.handoff.TvOk
import com.lagradost.cloudstream3.tvlink.handoff.TvPromptVisible
import com.lagradost.cloudstream3.tvlink.handoff.TvReducerLaunchOperation
import com.lagradost.cloudstream3.tvlink.handoff.TvSafeLog
import com.lagradost.cloudstream3.tvlink.handoff.TvSendDecision
import com.lagradost.cloudstream3.tvlink.handoff.TvSendQuote
import com.lagradost.cloudstream3.tvlink.handoff.TvSendStatus
import com.lagradost.cloudstream3.tvlink.handoff.TvSessionClosed
import com.lagradost.cloudstream3.tvlink.handoff.TvTransitionSettingsToMain
import com.lagradost.cloudstream3.tvlink.handoff.TvUnknown
import com.lagradost.cloudstream3.tvlink.handoff.TvValidating
import com.lagradost.cloudstream3.tvlink.handoff.TvCancel
import com.lagradost.cloudstream3.tvlink.handoff.TvClearNavToken
import com.lagradost.cloudstream3.tvlink.handoff.TvConsentDeadline
import com.lagradost.cloudstream3.tvlink.handoff.TvInvalidateToken
import com.lagradost.cloudstream3.tvlink.handoff.TokenInvalidationOutcome
import com.lagradost.cloudstream3.tvlink.handoff.TvLookupBinding
import com.lagradost.cloudstream3.tvlink.handoff.TvNavigate
import com.lagradost.cloudstream3.tvlink.handoff.TvNewId
import com.lagradost.cloudstream3.tvlink.handoff.TvNewToken
import com.lagradost.cloudstream3.tvlink.handoff.TvWireDecision
import com.lagradost.cloudstream3.tvlink.handoff.TvWireHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvWireOffer
import com.lagradost.cloudstream3.tvlink.handoff.WirePlaybackMapper
import com.lagradost.cloudstream3.tvlink.handoff.TvHandle
import com.lagradost.cloudstream3.tvlink.handoff.TvAwaitHandoff
import com.lagradost.cloudstream3.tvlink.handoff.IdPurpose
import com.lagradost.cloudstream3.tvlink.handoff.TvCacheWrite
import com.lagradost.cloudstream3.tvlink.handoff.TvRevokeBinding
import com.lagradost.cloudstream3.tvlink.handoff.TvPersistBinding
import com.lagradost.cloudstream3.tvlink.tvConsentProjection
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.asCoroutineDispatcher
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Opaque TV operation handle retained from consent through Launching; carries actor origin/id. */
internal class TvLinkOperationHandle(
    internal val authenticatedPeerId: String,
    internal val sessionToken: String,
    internal val sessionGeneration: Long,
    internal val origin: ActorOrigin? = null,
    internal val actorOpId: Long = 0L,
) {
    internal var consentDeadlineMs: Long = Long.MAX_VALUE
    internal var launchDeadlineMs: Long? = null
    internal var consentApproved: Boolean = false
    val ended: Boolean get() = false
    internal fun beginConsent(nowMillis: Long, windowMs: Long = 60_000L) { consentDeadlineMs = nowMillis + windowMs }
    internal fun markConsentApproved() { consentApproved = true }
    internal fun beginLaunch(nowMillis: Long, windowMs: Long = 10_000L) { consentDeadlineMs = Long.MAX_VALUE; launchDeadlineMs = nowMillis + windowMs }
    internal fun end(): Boolean = false
    internal fun expired(nowMillis: Long): Boolean = false
    internal fun sameSession(session: ReceiverSessionTransport): Boolean =
        authenticatedPeerId == session.authenticatedPeerId &&
            sessionToken == session.sessionToken && sessionGeneration == session.sessionGeneration
    override fun toString(): String =
        "TvLinkOperationHandle(peerPresent=${authenticatedPeerId.isNotBlank()}, sessionGeneration=$sessionGeneration)"
}

internal data class TvLinkOwnedPrompt(
    val requestId: String,
    val prompt: BindingConsentPrompt,
    val authenticatedPeerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
    val handle: TvLinkOperationHandle,
) {
    override fun toString(): String =
        "TvLinkOwnedPrompt(role=${prompt.role}, requestPresent=${requestId.isNotBlank()}, sessionGeneration=$sessionGeneration)"
}

private class ActorNavToken {
    val state = AtomicInteger(VALID)
    fun invalidate(): Int {
        while (true) {
            val cur = state.get()
            if (cur == VALID && state.compareAndSet(VALID, INVALID)) return 0
            if (cur == NAVIGATING || cur == DONE) return 1
            if (cur == INVALID) return 0
        }
    }
    fun tryNavigate(): Boolean = state.compareAndSet(VALID, NAVIGATING)
    fun markDone() { state.set(DONE) }
    companion object { const val VALID = 0; const val NAVIGATING = 1; const val INVALID = 2; const val DONE = 3 }
}

/** TV actor session port: owns one actor reducer state and executes effects outside it. */
internal class TvLinkReceiverSessionPort(
    private val store: ProfileBindingStore,
    private val launcher: TvLauncher,
    private val contextProvider: (ReceiverSessionTransport) -> ProfileBindingSessionContext?,
    private val onConsentState: (ReceiverSessionTransport, ProfileBindingConsentUiState) -> Unit = { _, _ -> },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val playbackMapper: suspend (Handoff) -> MappedWirePlayback = { WirePlaybackMapper.map(it) },
    private val ioExecutor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tvlink-actor-io").apply { isDaemon = true }
    },
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tvlink-actor-timer").apply { isDaemon = true }
    },
    private val hostKindProvider: (ReceiverSessionTransport) -> TvHostKind? = { null },
) : ReceiverSessionPort, AutoCloseable {
    private val actor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tvlink-tv-actor").apply { isDaemon = true }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainDispatcher: CoroutineDispatcher get() = launcher.actorMainDispatcher
    @Volatile private var state = TvActorState()
    private val sessions = IdentityHashMap<ReceiverSessionTransport, Long>()
    private val sessionById = ConcurrentHashMap<Long, ReceiverSessionTransport>()
    private val contextsByOrigin = ConcurrentHashMap<ActorOrigin, ProfileBindingSessionContext>()
    private var nextInstance = 0L
    private var lastHostKind = TvHostKind.MAIN
    private var lastRequestId: String? = null
    private val tokens = ConcurrentHashMap<String, ActorNavToken>()
    private val mappedByHandoff = ConcurrentHashMap<String, MappedWirePlayback>()
    private val mutablePrompt = MutableStateFlow<TvLinkOwnedPrompt?>(null)
    val prompt: StateFlow<TvLinkOwnedPrompt?> = mutablePrompt
    private var publishedPrompt: TvLinkOwnedPrompt? = null
    private var lastConsent: ProfileBindingConsentUiState = ProfileBindingConsentUiState.Idle
    private var ticker: ScheduledFuture<*>? = null

    init {
        ticker = try {
            scheduler.scheduleAtFixedRate({
                submit { refreshAllContexts(); driveTimers(clockMillis()) }
            }, 50L, 100L, TimeUnit.MILLISECONDS)
        } catch (error: Throwable) {
            TvLinkFailureLog.log("tv-actor-ticker", error)
            null
        }
    }

    private fun submit(block: () -> Unit) {
        try {
            actor.execute {
                try { block() } catch (error: Throwable) { TvLinkFailureLog.log("tv-actor", error) }
            }
        } catch (error: Throwable) { TvLinkFailureLog.log("tv-actor-enqueue", error) }
    }

    private fun sessionOrigin(session: ReceiverSessionTransport): ActorOrigin? {
        val id = sessions[session] ?: return null
        return ActorOrigin(id, session.authenticatedPeerId)
    }

    private fun register(session: ReceiverSessionTransport): ActorOrigin {
        val existing = sessions[session]
        if (existing == null) {
            nextInstance += 1L
            val id = nextInstance
            sessions[session] = id
            sessionById[id] = session
        }
        val id = sessions[session]!!
        return ActorOrigin(id, session.authenticatedPeerId)
    }

    private fun currentActiveId(): Long = when (val p = state.phase) {
        is TvValidating -> p.actorOpId
        is TvConsenting -> p.op.actorOpId
        is TvAwaitHandoff -> p.op.actorOpId
        is TvLaunching -> p.op.actorOpId
        is TvEnding -> p.op.actorOpId
        else -> 0L
    }

    private fun currentActiveOrigin(): ActorOrigin? = when (val p = state.phase) {
        is TvValidating -> p.origin
        is TvConsenting -> p.op.origin
        is TvAwaitHandoff -> p.op.origin
        is TvLaunching -> p.op.origin
        is TvEnding -> p.op.origin
        else -> null
    }

    private fun buildContext(session: ReceiverSessionTransport, origin: ActorOrigin): TvHostContext? {
        val profileCtx = contextProvider(session) ?: return null
        contextsByOrigin[origin] = profileCtx
        val host = hostKindProvider(session) ?: lastHostKind
        lastHostKind = host
        return TvHostContext(profileCtx, host, origin.sessionInstanceId)
    }

    private fun refreshContext(session: ReceiverSessionTransport): ActorOrigin? {
        val origin = register(session)
        val newCtx = buildContext(session, origin) ?: return null
        val old = state.ctx
        if (old != newCtx) {
            reduceAndApply(TvContextChanged(
                ctx = newCtx,
                oldOrigin = old?.origin() ?: origin,
                at = clockMillis(),
                actorOpId = currentActiveId(),
            ))
        }
        return origin
    }

    private fun refreshAllContexts() {
        val list = sessionById.values.toList()
        for (session in list) if (session.isLive()) refreshContext(session)
    }

    override fun onSessionOpened(session: ReceiverSessionTransport) {
        submit { refreshContext(session); publishProjection() }
    }

    override fun onSessionClosed(session: ReceiverSessionTransport) {
        submit {
            val origin = sessionOrigin(session) ?: return@submit
            val active = currentActiveOrigin()
            if (active == origin || active == null) {
                reduceAndApply(TvSessionClosed(origin, currentActiveId(), clockMillis()))
            }
            sessions.remove(session)
            sessionById.remove(origin.sessionInstanceId)
            publishProjection()
        }
    }

    override fun onPayload(session: ReceiverSessionTransport, payload: Any): Boolean {
        submit {
            val origin = refreshContext(session) ?: return@submit
            val at = clockMillis()
            val active = currentActiveId()
            val event: TvEvent? = when (payload) {
                is Handoff -> TvWireHandoff(origin, active, payload, at)
                is ProfileBindingOffer -> TvWireOffer(origin, active, payload, at)
                is ProfileBindingDecision -> TvWireDecision(origin, active, payload, at)
                else -> null
            }
            if (event != null) reduceAndApply(event)
        }
        return true
    }

    fun promptRendered(handle: TvLinkOperationHandle, resumed: Boolean): Boolean {
        val origin = handle.origin ?: return false
        submit { reduceAndApply(TvPromptVisible(TvHandle(origin, handle.actorOpId), resumed, clockMillis())) }
        return true
    }

    fun tvOk(handle: TvLinkOperationHandle): Boolean {
        val origin = handle.origin ?: return false
        submit { reduceAndApply(TvOk(TvHandle(origin, handle.actorOpId), clockMillis())) }
        return true
    }

    fun tvCancel(handle: TvLinkOperationHandle): Boolean {
        val origin = handle.origin ?: return false
        submit { reduceAndApply(TvCancel(TvHandle(origin, handle.actorOpId), clockMillis())) }
        return true
    }

    fun hostStateChanged(): Boolean {
        submit { refreshAllContexts() }
        return true
    }

    fun queueFailure(operation: String, error: Throwable): Boolean {
        TvLinkFailureLog.log(operation, error)
        return true
    }

    private fun reduceAndApply(event: TvEvent) {
        val r = TvHandoffReducer.reduce(state, event)
        state = r.state
        publishProjection()
        applyEffects(r.effects)
    }

    private fun publishProjection() {
        val s = state
        val p = s.phase
        val consentUi = tvConsentProjection(s, lastRequestId)
        if (consentUi != lastConsent) {
            lastConsent = consentUi
            val session = s.ctx?.let { sessionById[it.sessionInstanceId] }
            if (session != null) {
                try { onConsentState(session, consentUi) } catch (error: Throwable) { TvLinkFailureLog.log("tv-consent-state", error) }
            }
        }
        val desiredPrompt = if (p is TvConsenting && p.subphase == TvConsentSubphase.AWAITING_DECISIONS && !p.tvApproved) {
            lastRequestId = p.op.requestId
            val existing = publishedPrompt
            if (existing != null && existing.requestId == p.op.requestId &&
                existing.handle.origin == p.op.origin && existing.handle.actorOpId == p.op.actorOpId
            ) existing else {
                val session = sessionById[p.op.origin.sessionInstanceId]
                val handle = TvLinkOperationHandle(
                    authenticatedPeerId = p.op.origin.peerId,
                    sessionToken = session?.sessionToken ?: "",
                    sessionGeneration = session?.sessionGeneration ?: 0L,
                    origin = p.op.origin,
                    actorOpId = p.op.actorOpId,
                )
                TvLinkOwnedPrompt(
                    requestId = p.op.requestId,
                    prompt = BindingConsentPrompt(
                        requestId = p.op.requestId,
                        phoneProfile = p.op.phoneProfile.profileName,
                        tvName = p.op.tvName,
                        tvProfile = p.op.tvProfile.profileName,
                        role = BindingConsentRole.TV,
                    ),
                    authenticatedPeerId = p.op.origin.peerId,
                    sessionToken = handle.sessionToken,
                    sessionGeneration = handle.sessionGeneration,
                    handle = handle,
                )
            }
        } else null
        publishedPrompt = desiredPrompt
        mutablePrompt.value = desiredPrompt
    }

    private fun applyEffects(effects: List<TvEffect>) {
        for (effect in effects) {
            when (effect) {
                is TvSafeLog -> TvLinkLog.log("op=${effect.opLabel} class=${effect.errorClass}")
                is TvLookupBinding -> runEffect(effect) {
                    TvDone.Lookup(store.bindingFor(effect.peerId))
                }
                is TvNewId -> runEffect(effect) {
                    TvDone.Id(effect.purpose, ProfileBindingStore.newBindingId())
                }
                is TvSendQuote -> runEffect(effect) {
                    val session = sessionById[effect.origin.sessionInstanceId]
                    if (session == null || !session.sendQuote(effect.quote)) throw IllegalStateException("quote-send")
                    TvDone.QuoteSent
                }
                is TvSendDecision -> {
                    val session = sessionById[effect.origin.sessionInstanceId]
                    if (session == null || !session.sendDecision(effect.decision)) {
                        TvLinkLog.log("op=tv-decision-send error=NotAccepted")
                    }
                }
                is TvSendStatus -> {
                    val session = sessionById[effect.origin.sessionInstanceId]
                    if (session == null || !session.sendStatus(effect.status)) {
                        TvLinkLog.log("op=tv-status-send error=NotAccepted")
                    }
                }
                is TvPersistBinding -> runEffect(effect) {
                    val ok = store.recordApprovedBinding(
                        authenticatedPeerId = effect.origin.peerId,
                        requestId = effect.requestId,
                        bindingId = effect.bindingId,
                        phoneProfile = effect.phoneProfile,
                        tvProfile = effect.tvProfile,
                        phoneDecision = effect.phoneDecision,
                        tvDecision = effect.tvDecision,
                    )
                    TvDone.PersistDone(ok)
                }
                is TvRevokeBinding -> scope.launch(ioExecutor.asCoroutineDispatcher()) {
                    try { store.revokeBinding(effect.peerId) } catch (error: Throwable) { TvLinkFailureLog.log("tv-revoke", error) }
                }
                is TvNewToken -> {
                    tokens[effect.navRef] = ActorNavToken()
                }
                is TvInvalidateToken -> {
                    val token = tokens[effect.navRef]
                    val outcome = if (token == null) TokenInvalidationOutcome.WON else
                        if (token.invalidate() == 0) TokenInvalidationOutcome.WON else TokenInvalidationOutcome.NAVIGATING
                    val done = TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                        TvDone.TokensInvalidated(effect.navRef, outcome), clockMillis())
                    // Interpreted synchronously before the next queued actor event.
                    reduceAndApply(done)
                }
                is TvClearNavToken -> {
                    val token = tokens.remove(effect.navRef)
                    token?.markDone()
                    mappedByHandoff.remove("")
                }
                is TvCacheWrite -> runEffect(effect) {
                    val mapped = playbackMapper(effect.handoff)
                    mappedByHandoff[effect.handoff.id] = mapped
                    val result = launcher.actorHeaderCache.write(mapped.header)
                    TvDone.CacheDone(result.ready)
                }
                is TvTransitionSettingsToMain -> {
                    scope.launch(ioExecutor.asCoroutineDispatcher()) {
                        try {
                            val snapshot = launcher.actorHostPort.captureSnapshot(effect.origin.peerId)
                            if (snapshot == null || snapshot.kind != com.lagradost.cloudstream3.tvlink.TvLaunchHostKind.SETTINGS) {
                                submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, "NoSettingsHost", clockMillis()))
                                return@launch
                            }
                            val transitioned = launcher.actorHostPort.transitionSettingsToMain(snapshot, effect.origin.peerId)
                            if (transitioned == null || transitioned.kind != com.lagradost.cloudstream3.tvlink.TvLaunchHostKind.MAIN) {
                                submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, "Transition", clockMillis()))
                            } else {
                                submitEvent(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId, TvDone.HostMainReady, clockMillis()))
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Throwable) {
                            TvLinkFailureLog.log("tv-transition", error)
                            submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, error.javaClass.simpleName, clockMillis()))
                        }
                    }
                }
                is TvNavigate -> runNavigate(effect)
            }
        }
    }

    private fun runEffect(effect: TvEffect, block: suspend () -> TvDone) {
        scope.launch(ioExecutor.asCoroutineDispatcher()) {
            try {
                val done = block()
                submitEvent(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId, done, clockMillis()))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                TvLinkFailureLog.log("tv-effect", error)
                submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, error.javaClass.simpleName, clockMillis()))
            }
        }
    }

    private fun submitEvent(event: TvEvent) = submit {
        refreshAllContexts()
        reduceAndApply(event)
    }

    private fun runNavigate(effect: TvNavigate) {
        scope.launch(mainDispatcher) {
            try {
                val token = tokens[effect.navRef]
                val session = sessionById[effect.origin.sessionInstanceId]
                val snapshot = launcher.actorHostPort.captureSnapshot(effect.origin.peerId)
                val mapped = mappedByHandoff[effect.handoff.id] ?: playbackMapper(effect.handoff).also {
                    mappedByHandoff[effect.handoff.id] = it
                }
                if (token == null || session == null || snapshot == null ||
                    snapshot.kind != com.lagradost.cloudstream3.tvlink.TvLaunchHostKind.MAIN ||
                    snapshot.authorization == null
                ) {
                    token?.let { it.invalidate() }
                    submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, "NavPrecondition", clockMillis(), dispatchProvenNotRun = true))
                    return@launch
                }
                val generator = RemoteLinkGenerator(
                    episodes = listOf(mapped.episode),
                    links = mapped.links,
                    subtitles = mapped.subtitles,
                    preferredLink = mapped.preferredLink,
                )
                if (!token.tryNavigate()) {
                    submitEvent(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                        TvDone.NavigateRefused(effect.navRef), clockMillis()))
                    return@launch
                }
                var accepted = false
                val navigated = try {
                    launcher.actorHostPort.navigateToPlayer(snapshot, generator, session) { accepted = true }
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("tv-navigate", error)
                    if (accepted) {
                        submitEvent(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                            TvDone.NavigateAccepted(effect.navRef), clockMillis()))
                    } else {
                        submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId,
                            error.javaClass.simpleName, clockMillis(), dispatchProvenNotRun = true))
                    }
                    return@launch
                }
                if (navigated || accepted) {
                    submitEvent(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                        TvDone.NavigateAccepted(effect.navRef), clockMillis()))
                } else {
                    submitEvent(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                        TvDone.NavigateRefused(effect.navRef), clockMillis()))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                TvLinkFailureLog.log("tv-nav-effect", error)
                submitEvent(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, error.javaClass.simpleName, clockMillis(), dispatchProvenNotRun = true))
            }
        }
    }

    private fun driveTimers(now: Long) {
        var guard = 0
        while (guard++ < 8) {
            val s = state
            val p = s.phase
            val opOrigin = currentActiveOrigin()
            val event: TvEvent? = when {
                p is TvEnding && now >= p.endingDeadlineMs ->
                    TvEndingDeadline(p.op.origin, p.op.actorOpId, now)
                p is TvConsenting && now >= p.consentDeadlineMs ->
                    TvConsentDeadline(p.op.origin, p.op.actorOpId, now)
                p is TvAwaitHandoff && now >= p.consentDeadlineMs ->
                    TvConsentDeadline(p.op.origin, p.op.actorOpId, now)
                p is TvLaunching && now >= p.launchDeadlineMs ->
                    TvLaunchDeadline(p.op.origin, p.op.actorOpId, p.op.handoff.id, now)
                else -> {
                    val pending = s.inFlight.entries.firstOrNull { it.value.boundUntil <= now }
                    if (pending != null && opOrigin != null) {
                        TvEffectDeadline(pending.key, opOrigin, currentActiveId(), now)
                    } else null
                }
            }
            if (event == null) break
            reduceAndApply(event)
        }
    }

    override fun close() {
        try { ticker?.cancel(false) } catch (_: Throwable) {}
        try { actor.shutdownNow() } catch (_: Throwable) {}
        try { scheduler.shutdownNow() } catch (_: Throwable) {}
        try { ioExecutor.shutdownNow() } catch (_: Throwable) {}
        try { scope.cancel() } catch (_: Throwable) {}
    }
} 
