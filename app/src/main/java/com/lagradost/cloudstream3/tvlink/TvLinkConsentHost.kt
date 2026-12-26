package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.tvlink.handoff.HandoffActorCore
import com.lagradost.cloudstream3.tvlink.handoff.ActorOrigin
import com.lagradost.cloudstream3.tvlink.handoff.MappedWirePlayback
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileGate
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
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionWriter
import com.lagradost.cloudstream3.tvlink.handoff.TvPersistBinding
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingTvHook
import com.lagradost.cloudstream3.tvlink.player.TvEpisodeNavTvHook
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingTvPort
import com.lagradost.cloudstream3.tvlink.cw.CwLivePhone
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
    private val resumePositionWriter: TvResumePositionWriter = TvResumePositionWriter(),
    private val onPlayerSessionOpened: (ReceiverSessionTransport) -> Unit = {},
    private val onPlayerSessionClosed: (ReceiverSessionTransport) -> Unit = {},
    private val onPlayerCommand: (ReceiverSessionTransport, PlayerCommand) -> Unit = { _, _ -> },
    private val onPlayerOptionCommand: (ReceiverSessionTransport, PlayerOptionCommand) -> Unit = { _, _ -> },
    private val onPlayerVolumeCommand: (ReceiverSessionTransport, PlayerVolumeCommand) -> Unit = { _, _ -> },
    private val onPlayerEpisodeCommand: (ReceiverSessionTransport, PlayerEpisodeCommand) -> Unit = { _, _ -> },
    private val onRemotePayload: (ReceiverSessionTransport, Any) -> Unit = { _, _ -> },
    private val continueWatchingHook: ContinueWatchingTvHook? = null,
    private val phoneNameProvider: (String) -> String? = { null },
) : ReceiverSessionPort, ContinueWatchingTvPort, AutoCloseable {
    private val core = HandoffActorCore("tv")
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
    @Volatile private var episodeNavHook: TvEpisodeNavTvHook? = null
    @Volatile private var progressSyncHook: com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTvHook? = null

    fun setEpisodeNavHook(hook: TvEpisodeNavTvHook?) {
        episodeNavHook = hook
    }

    fun setProgressSyncHook(hook: com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTvHook?) {
        progressSyncHook = hook
    }

    fun sendProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean {
        val session = cwSessionById(peerId, token, generation) ?: return false
        return when (payload) {
            is com.lagradost.cloudstream3.lanlink.wire.ProgressClock -> session.sendProgressClock(payload)
            is com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage -> session.sendProgressSummaryPage(payload)
            is com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage -> session.sendProgressRequestPage(payload)
            is com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage -> session.sendProgressEntryPage(payload)
            else -> false
        }
    }

    private fun cwSessionById(peerId: String, token: String, generation: Long): ReceiverSessionTransport? =
        sessionById.values.firstOrNull {
            it.authenticatedPeerId == peerId && it.sessionToken == token &&
                it.sessionGeneration == generation && it.isLive()
        }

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

    fun fencePeer(peerId: String) = core.fencePeer(peerId)

    fun onPeerForgotten(peerId: String) {
        core.fencePeer(peerId)
        submit {
            val origin = currentActiveOrigin()?.takeIf { it.peerId == peerId }
                ?: ActorOrigin(0L, peerId)
            reduceAndApply(com.lagradost.cloudstream3.tvlink.handoff.TvForget(origin, currentActiveId(), peerId, clockMillis()))
        }
    }

    private fun submit(block: () -> Unit) { core.post(block) }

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
        val owner = currentActiveOrigin()
        if (owner != null && owner != origin) return origin
        val newCtx = buildContext(session, origin) ?: run {
            if (state.ctx != null) {
                reduceAndApply(TvContextChanged(null, origin, clockMillis(), currentActiveId()))
            }
            return null
        }
        val old = state.ctx
        if (old != null && old.session.localProfile != newCtx.session.localProfile) {
            try {
                continueWatchingHook?.onContinueWatchingProfileChanged(session, newCtx.session.localProfile)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("cw-profile-change", error)
            }
            try {
                episodeNavHook?.onEpisodeProfileChanged(session, newCtx.session.localProfile)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("episode-profile-change", error)
            }
        }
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
        val owner = currentActiveOrigin()
        val activeSession = owner?.let { sessionById[it.sessionInstanceId] }
        if (activeSession != null) refreshContext(activeSession)
        else state.ctx?.let { ctx -> sessionById[ctx.sessionInstanceId]?.let { refreshContext(it) } }
    }

    override fun onSessionOpened(session: ReceiverSessionTransport) {
        try {
            onPlayerSessionOpened(session)
        } catch (error: Throwable) {
            TvLinkFailureLog.log("player-session-open", error)
        }
        submit {
            refreshContext(session); publishProjection()
            // Only now is the session registered, so the first summary can actually go out.
            try {
                progressSyncHook?.onProgressSessionOpened(
                    session.authenticatedPeerId, session.sessionToken, session.sessionGeneration,
                )
            } catch (error: Throwable) {
                TvLinkFailureLog.log("progress-session-open", error)
            }
        }
    }

    override fun onSessionClosed(session: ReceiverSessionTransport) {
        try {
            onPlayerSessionClosed(session)
        } catch (error: Throwable) {
            TvLinkFailureLog.log("player-session-close", error)
        }
        try {
            continueWatchingHook?.onContinueWatchingSessionEnded(session)
        } catch (error: Throwable) {
            TvLinkFailureLog.log("cw-session-close", error)
        }
        submit {
            // Same ordered queue as open and payload: close can never overtake open.
            try {
                progressSyncHook?.onProgressSessionClosed(
                    session.authenticatedPeerId, session.sessionToken, session.sessionGeneration,
                )
            } catch (error: Throwable) {
                TvLinkFailureLog.log("progress-session-close", error)
            }
            val origin = sessionOrigin(session) ?: return@submit
            core.closeSession(origin)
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
        if (payload is com.lagradost.cloudstream3.lanlink.wire.ProgressClock ||
            payload is com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage ||
            payload is com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage ||
            payload is com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage
        ) {
            if (!session.isLive()) return true
            // Ordered behind the submitted open, so early frames are not dropped.
            submit {
                try {
                    progressSyncHook?.onProgressPayload(
                        session.authenticatedPeerId, session.sessionToken,
                        session.sessionGeneration, payload,
                    )
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("progress-payload", error)
                }
            }
            return true
        }
        if (payload is PlayerCommand) {
            if (!session.isLive() || !session.authorizeControl()) {
                TvLinkLog.log("player-command drop reason=unauthorized")
                return true
            }
            try {
                onPlayerCommand(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("player-command", error)
            }
            return true
        }
        if (payload is PlayerOptionCommand) {
            if (!session.isLive() || !session.authorizeControl()) {
                TvLinkLog.log("player-option drop reason=unauthorized")
                return true
            }
            try {
                onPlayerOptionCommand(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("player-option", error)
            }
            return true
        }
        if (payload is PlayerVolumeCommand) {
            if (!session.isLive() || !session.authorizeControl()) {
                TvLinkLog.log("player-volume drop reason=unauthorized")
                return true
            }
            try {
                onPlayerVolumeCommand(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("player-volume", error)
            }
            return true
        }
        if (payload is PlayerEpisodeCommand) {
            if (!session.isLive() || !session.authorizeControl()) {
                TvLinkLog.log("player-episode drop reason=unauthorized")
                return true
            }
            try {
                onPlayerEpisodeCommand(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("player-episode", error)
            }
            return true
        }
        if (payload is com.lagradost.cloudstream3.lanlink.wire.RemoteKey ||
            payload is com.lagradost.cloudstream3.lanlink.wire.RemoteText ||
            payload is com.lagradost.cloudstream3.lanlink.wire.RemoteSubmit
        ) {
            if (!session.isLive() || !session.authorizeControl()) {
                TvLinkLog.log("remote drop reason=unauthorized")
                return true
            }
            try {
                onRemotePayload(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("remote", error)
            }
            return true
        }
        if (payload is PlayerSnapshot) return true
        if (payload is ContinueWatchingResult) {
            try {
                continueWatchingHook?.onContinueWatchingResult(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("cw-result", error)
            }
            try {
                episodeNavHook?.onEpisodeContinueWatchingResult(session, payload)
            } catch (error: Throwable) {
                TvLinkFailureLog.log("episode-result", error)
            }
            return true
        }
        if (payload is ContinueWatchingRequest || payload is ContinueWatchingCancel) return true
        if (payload is Handoff) {
            val correlation = payload.correlationId
            if (correlation != null) {
                val staged = try {
                    episodeNavHook?.onEpisodePrefetchedHandoff(session, payload) == true
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("episode-prefetch", error)
                    false
                }
                if (staged) return true
            }
            val hook = continueWatchingHook
            if (correlation != null && hook != null) {
                val allowed = try {
                    hook.onHandoffReceipt(session, payload, cwProfile(session))
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("cw-handoff-receipt", error)
                    false
                }
                if (!allowed) {
                    try {
                        session.sendStatus(
                            HandoffStatus(payload.id, HandoffState.REJECTED, HandoffReason.unsupported),
                        )
                    } catch (_: Throwable) {
                        // Best effort; stale correlated handoff never reaches the actor.
                    }
                    return true
                }
            }
        }
        submit {
            val origin = register(session)
            val owner = currentActiveOrigin()
            if (owner != null && owner != origin) {
                core.allowNotification(origin, 0L)
                when (payload) {
                    is Handoff -> core.effect(origin, 0L, cleanup = true,
                        block = { lease -> core.irreversible(lease) { session.sendStatus(HandoffStatus(payload.id, HandoffState.REJECTED, HandoffReason.busy)) } },
                        completed = {}, failed = { TvLinkFailureLog.log("tv-busy", it) })
                    is ProfileBindingOffer -> core.effect(origin, 0L, cleanup = true,
                        block = { lease -> core.irreversible(lease) { session.sendDecision(ProfileBindingDecision(payload.requestId, false)) } },
                        completed = {}, failed = { TvLinkFailureLog.log("tv-busy", it) })
                    else -> TvLinkLog.log("op=tv-inbound class=ForeignSession")
                }
                return@submit
            }
            refreshContext(session)
            val at = clockMillis()
            val active = currentActiveId()
            val event: TvEvent? = when (payload) {
                is Handoff -> TvWireHandoff(origin, active, payload, at)
                is ProfileBindingOffer -> TvWireOffer(origin, active, payload, at)
                is ProfileBindingDecision -> TvWireDecision(origin, active, payload, at)
                else -> {
                    TvLinkLog.log("op=tv-inbound class=UnexpectedType")
                    reduceAndApply(TvSessionClosed(origin, active, at))
                    null
                }
            }
            if (event != null) reduceAndApply(event)
        }
        return true
    }

    private fun cwProfile(session: ReceiverSessionTransport): ProfileSnapshot? = try {
        contextProvider(session)?.localProfile
    } catch (_: Throwable) {
        null
    }

    private fun cwSession(phone: CwLivePhone): ReceiverSessionTransport? =
        sessionById.values.firstOrNull { session ->
            session.authenticatedPeerId == phone.peerId &&
                session.sessionToken == phone.sessionToken &&
                session.sessionGeneration == phone.sessionGeneration &&
                session.isLive()
        }

    override fun livePhones(): List<CwLivePhone> {
        val result = ArrayList<CwLivePhone>()
        val ordered = sessionById.entries.sortedBy { it.key }
        for ((id, session) in ordered) {
            if (!session.isLive()) continue
            val play = try { session.authorizePlay() } catch (_: Throwable) { false }
            if (!play) continue
            val name = phoneNameProvider(session.authenticatedPeerId)?.takeIf { it.isNotBlank() } ?: "Phone"
            result += CwLivePhone(
                peerId = session.authenticatedPeerId,
                sessionToken = session.sessionToken,
                sessionGeneration = session.sessionGeneration,
                name = name,
                connectionOrder = id,
                playGranted = true,
            )
        }
        return result
    }

    override fun profileFor(phone: CwLivePhone): ProfileSnapshot? =
        cwSession(phone)?.let { cwProfile(it) }

    override fun profileForSession(peerId: String, token: String, generation: Long): ProfileSnapshot? =
        sessionById.values.firstOrNull {
            it.authenticatedPeerId == peerId && it.sessionToken == token && it.sessionGeneration == generation
        }?.let { cwProfile(it) }

    override fun sendRequest(phone: CwLivePhone, request: ContinueWatchingRequest): Boolean =
        try {
            cwSession(phone)?.sendContinueWatchingRequest(request) == true
        } catch (_: Throwable) {
            false
        }

    override fun sendCancel(phone: CwLivePhone, cancel: ContinueWatchingCancel): Boolean =
        try {
            cwSession(phone)?.sendContinueWatchingCancel(cancel) == true
        } catch (_: Throwable) {
            false
        }

    fun promptRendered(handle: TvLinkOperationHandle, resumed: Boolean): Boolean {
        val origin = handle.origin ?: return false
        submit { refreshAllContexts(); reduceAndApply(TvPromptVisible(TvHandle(origin, handle.actorOpId), resumed, clockMillis())) }
        return true
    }

    fun tvOk(handle: TvLinkOperationHandle): Boolean {
        val origin = handle.origin ?: return false
        submit { refreshAllContexts(); reduceAndApply(TvOk(TvHandle(origin, handle.actorOpId), clockMillis())) }
        return true
    }

    fun tvCancel(handle: TvLinkOperationHandle): Boolean {
        val origin = handle.origin ?: return false
        submit { refreshAllContexts(); reduceAndApply(TvCancel(TvHandle(origin, handle.actorOpId), clockMillis())) }
        return true
    }

    fun hostStateChanged(): Boolean {
        submit { refreshAllContexts() }
        return true
    }

    fun queueFailure(operation: String, error: Throwable): Boolean {
        TvLinkFailureLog.log(operation, error)
        submit { currentActiveOrigin()?.let { reduceAndApply(TvSessionClosed(it, currentActiveId(), clockMillis())) } }
        return true
    }

    private fun reduceAndApply(event: TvEvent) {
        val r = TvHandoffReducer.reduce(state, event)
        state = r.state
        val active = currentActiveOrigin()
        core.update(active, currentActiveId(), active != null)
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
                        phoneName = p.op.offer.phoneName,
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
        if (desiredPrompt != null) {
            try {
                continueWatchingHook?.onContinueWatchingPromptShown()
            } catch (error: Throwable) {
                TvLinkFailureLog.log("cw-prompt-shown", error)
            }
        }
    }

    private fun applyEffects(effects: List<TvEffect>) {
        for (effect in effects) {
            when (effect) {
                is TvSafeLog -> TvLinkLog.log("op=${effect.opLabel} class=${effect.errorClass}")
                is TvLookupBinding -> runEffect(effect) {
                    TvDone.Lookup(irreversible(effect) { store.bindingFor(effect.peerId) })
                }
                is TvNewId -> runEffect(effect) {
                    TvDone.Id(effect.purpose, ProfileBindingStore.newBindingId())
                }
                is TvSendQuote -> runEffect(effect) {
                    val session = sessionById[effect.origin.sessionInstanceId]
                    if (session == null || !irreversible(effect) { session.sendQuote(effect.quote) }) throw IllegalStateException("quote-send")
                    TvDone.QuoteSent
                }
                is TvSendDecision -> runNotification(effect) { session -> session.sendDecision(effect.decision) }
                is TvSendStatus -> runNotification(effect) { session -> session.sendStatus(effect.status) }
                is TvPersistBinding -> runEffect(effect) {
                    val ok = irreversible(effect) { store.recordApprovedBinding(
                        authenticatedPeerId = effect.origin.peerId,
                        requestId = effect.requestId,
                        bindingId = effect.bindingId,
                        phoneProfile = effect.phoneProfile,
                        tvProfile = effect.tvProfile,
                        phoneDecision = effect.phoneDecision,
                        tvDecision = effect.tvDecision,
                        stillCurrent = { core.isCurrent(effect.origin, effect.actorOpId) },
                    ) }
                    TvDone.PersistDone(ok)
                }
                is TvRevokeBinding -> core.prepare(
                    block = { store.revokeBinding(effect.peerId) },
                    completed = {}, failed = { TvLinkFailureLog.log("tv-revoke", it) })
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
                    // Mapped data belongs to the operation; accepted generator is player-owned.
                    mappedByHandoff.entries.removeAll { it.key != (state.phase as? com.lagradost.cloudstream3.tvlink.handoff.TvLaunched)?.handoff?.id }
                }
                is TvCacheWrite -> runEffect(effect) {
                    val mapped = playbackMapper(effect.handoff)
                    mappedByHandoff[effect.handoff.id] = mapped
                    val lease = core.authorize(effect.origin, effect.actorOpId) {
                        val session = sessionById[effect.origin.sessionInstanceId]
                        if (session != null) refreshContext(session)
                        session != null && session.isLive() && session.authorizePlay() && state.inFlight.containsKey(effect.effectId)
                    } ?: error("EndedEffect")
                    lease.requireValid()
                    val result = launcher.actorHeaderCache.write(mapped.header, beforeWrite = { lease.requireValid() }, effectDispatcher = core.effectDispatcher)
                    TvDone.CacheDone(result.ready)
                }
                is TvTransitionSettingsToMain -> runEffect(effect) {
                    val snapshot = launcher.actorHostPort.captureSnapshot(effect.origin.peerId)
                    if (snapshot == null || snapshot.kind != TvLaunchHostKind.SETTINGS) error("NoSettingsHost")
                    val transitioned = launcher.actorHostPort.transitionSettingsToMain(snapshot, effect.origin.peerId)
                    if (transitioned == null || transitioned.kind != TvLaunchHostKind.MAIN) error("Transition")
                    TvDone.HostMainReady
                }
                is TvNavigate -> runNavigate(effect)
            }
        }
    }

    private fun runNotification(effect: TvEffect, send: (ReceiverSessionTransport) -> Boolean) {
        // Preflight rejection has no allocated operation, but still belongs to this exact session.
        if (effect.actorOpId == 0L) core.allowNotification(effect.origin, 0L)
        val capturedProfile = contextsByOrigin[effect.origin]?.localProfile
        fun eligible(): Boolean {
            if (effect !is TvSendStatus || effect.status.state != HandoffState.STARTED) return true
            val session = sessionById[effect.origin.sessionInstanceId] ?: return false
            val current = contextProvider(session) ?: return false
            return current.isConsentEligible() && current.localProfile == capturedProfile
        }
        core.effect(effect.origin, effect.actorOpId, cleanup = true, guard = { eligible() },
            block = { lease -> core.irreversible(lease) {
                val session = sessionById[effect.origin.sessionInstanceId] ?: error("ClosedSession")
                check(session.isLive() && eligible()) { "ClosedSession" }
                check(send(session)) { "SendRejected" }
            } },
            completed = {}, failed = { TvLinkFailureLog.log("tv-notification", it) })
    }

    private fun runEffect(effect: TvEffect, block: suspend () -> TvDone) {
        core.effect(effect.origin, effect.actorOpId, boundMs = (effect.boundUntil - clockMillis()).coerceAtLeast(1L),
            guard = { state.inFlight.containsKey(effect.effectId) },
            block = { lease -> lease.requireValid(); block() },
            completed = { done -> refreshAllContexts(); reduceAndApply(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId, done, clockMillis())) },
            failed = { error ->
                TvLinkFailureLog.log("tv-effect", error)
                reduceAndApply(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId, error.javaClass.simpleName, clockMillis()))
            })
    }

    private suspend fun <T> irreversible(effect: TvEffect, block: () -> T): T {
        val lease = core.authorize(effect.origin, effect.actorOpId) {
            val session = sessionById[effect.origin.sessionInstanceId]
            if (session != null) refreshContext(session)
            session != null && session.isLive() && session.authorizePlay() && state.inFlight.containsKey(effect.effectId)
        } ?: error("EndedEffect")
        return core.irreversible(lease, block)
    }

    private fun submitEvent(event: TvEvent) = submit {
        refreshAllContexts()
        reduceAndApply(event)
    }

    private fun runNavigate(effect: TvNavigate) {
        val expectedProfile = contextsByOrigin[effect.origin]?.localProfile
        val acceptedFact = java.util.concurrent.atomic.AtomicBoolean(false)
        fun settle(outcome: TvNavigationOutcome) {
            refreshAllContexts()
            when (outcome) {
                TvNavigationOutcome.ACCEPTED -> reduceAndApply(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                    TvDone.NavigateAccepted(effect.navRef), clockMillis()))
                TvNavigationOutcome.NOT_RUN -> reduceAndApply(TvEffectDone(effect.effectId, effect.origin, effect.actorOpId,
                    TvDone.NavigateRefused(effect.navRef), clockMillis()))
                TvNavigationOutcome.UNKNOWN -> reduceAndApply(TvEffectFailed(effect.effectId, effect.origin, effect.actorOpId,
                    "NavigationUnknown", clockMillis(), dispatchProvenNotRun = false))
            }
        }
        core.effect(effect.origin, effect.actorOpId,
            boundMs = (effect.boundUntil - clockMillis()).coerceAtLeast(1L),
            guard = { state.inFlight.containsKey(effect.effectId) },
            block = { lease ->
                val session = sessionById[effect.origin.sessionInstanceId] ?: error("ClosedSession")
                val mapped = mappedByHandoff[effect.handoff.id] ?: error("MissingCache")
                data class NavPlan(val snapshot: TvLaunchHostSnapshot, val token: ActorNavToken)
                val plan = kotlinx.coroutines.withContext(mainDispatcher) {
                    val snapshot = launcher.actorHostPort.captureSnapshot(effect.origin.peerId)
                    val token = tokens[effect.navRef]
                    if (snapshot == null || snapshot.kind != TvLaunchHostKind.MAIN || snapshot.authorization == null ||
                        snapshot.caller?.peerId != effect.origin.peerId || snapshot.caller?.hasPlayGrant != true ||
                        expectedProfile == null || snapshot.profile != expectedProfile || snapshot.profile?.locked != false ||
                        snapshot.profile?.accountKeyIndex != effect.handoff.profile.tvAccountKeyIndex ||
                        !session.isLive() || !session.authorizePlay() || !core.isCurrent(effect.origin, effect.actorOpId) || token == null) {
                        null
                    } else NavPlan(snapshot, token)
                } ?: return@effect TvNavigationOutcome.NOT_RUN
                resumePositionWriter.apply(
                    handoff = effect.handoff,
                    accountKeyIndex = effect.handoff.profile.tvAccountKeyIndex,
                    beforeWrite = {
                        val hook = continueWatchingHook
                        if (effect.handoff.correlationId != null && hook != null) {
                            check(hook.onHandoffBeforeWrite(session, effect.handoff, cwProfile(session))) {
                                "CwCorrelation"
                            }
                        }
                        lease.requireValid()
                        val actorLease = core.authorize(effect.origin, effect.actorOpId) {
                            val currentSession = sessionById[effect.origin.sessionInstanceId]
                            if (currentSession != null) refreshContext(currentSession)
                            val ctx = contextsByOrigin[effect.origin]
                            val current = state.ctx
                            currentSession === session && session.isLive() && session.authorizePlay() &&
                                state.inFlight.containsKey(effect.effectId) &&
                                current?.origin() == effect.origin &&
                                current.hostKind == TvHostKind.MAIN &&
                                ctx != null && ctx.localProfile == expectedProfile &&
                                current.session.localProfile?.accountKeyIndex == effect.handoff.profile.tvAccountKeyIndex &&
                                current.session.localProfile?.locked == false
                        } ?: error("StalePosition")
                        actorLease.requireValid()
                        check(plan.token.state.get() == ActorNavToken.VALID) { "StaleToken" }
                    },
                    effectDispatcher = core.effectDispatcher,
                )
                kotlinx.coroutines.withContext(mainDispatcher) {
                    val finalSnapshot = launcher.actorHostPort.captureSnapshot(effect.origin.peerId)
                    if (finalSnapshot == null || finalSnapshot.kind != TvLaunchHostKind.MAIN ||
                        finalSnapshot.instance !== plan.snapshot.instance ||
                        finalSnapshot.authorization == null || finalSnapshot.authorization !== plan.snapshot.authorization ||
                        finalSnapshot.caller?.peerId != effect.origin.peerId || finalSnapshot.caller?.hasPlayGrant != true ||
                        expectedProfile == null || finalSnapshot.profile != expectedProfile || finalSnapshot.profile?.locked != false ||
                        finalSnapshot.profile?.accountKeyIndex != effect.handoff.profile.tvAccountKeyIndex ||
                        !session.isLive() || !session.authorizePlay() || !core.isCurrent(effect.origin, effect.actorOpId) ||
                        plan.token.state.get() != ActorNavToken.VALID) {
                        TvNavigationOutcome.NOT_RUN
                    } else {
                        val hook = continueWatchingHook
                        val correlationOk = if (effect.handoff.correlationId == null || hook == null) {
                            true
                        } else {
                            try {
                                hook.onHandoffClaimNavigation(session, effect.handoff, cwProfile(session))
                            } catch (error: Throwable) {
                                TvLinkFailureLog.log("cw-claim", error)
                                false
                            }
                        }
                        if (!correlationOk || !plan.token.tryNavigate()) {
                            TvNavigationOutcome.NOT_RUN
                        } else {
                            val generator = RemoteLinkGenerator(listOf(mapped.episode), mapped.links, mapped.subtitles, mapped.preferredLink, mapped.nextSibling)
                            launcher.actorHostPort.navigateOutcome(finalSnapshot, generator, session) {
                                acceptedFact.set(true)
                                try {
                                    continueWatchingHook?.onHandoffLaunched(session, effect.handoff)
                                } catch (error: Throwable) {
                                    TvLinkFailureLog.log("cw-launched", error)
                                }
                                try {
                                    episodeNavHook?.onEpisodeHandoffLaunched(session, effect.handoff)
                                } catch (error: Throwable) {
                                    TvLinkFailureLog.log("episode-launched", error)
                                }
                            }
                        }
                    }
                }
            },
            completed = { settle(if (acceptedFact.get()) TvNavigationOutcome.ACCEPTED else it) },
            failed = { error ->
                TvLinkFailureLog.log("tv-nav-effect", error)
                val tokenState = tokens[effect.navRef]?.state?.get()
                settle(if (acceptedFact.get()) TvNavigationOutcome.ACCEPTED
                    else if (tokenState == ActorNavToken.NAVIGATING || tokenState == ActorNavToken.DONE)
                        TvNavigationOutcome.UNKNOWN else TvNavigationOutcome.NOT_RUN)
            })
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

    /**
     * Launches an already received prefetched handoff without needing the originating phone
     * session. Profile mismatch/change or dead TV host refuses; link/session loss does not.
     */
    fun launchStagedEpisodeHandoff(
        handoff: Handoff,
        senderPeerId: String?,
        onResult: (Boolean) -> Unit = {},
    ): Boolean {
        fun report(ok: Boolean) {
            try { onResult(ok) } catch (_: Throwable) {}
        }
        val peer = senderPeerId?.takeIf { it.isNotBlank() } ?: run {
            report(false)
            return false
        }
        if (state.phase is TvLaunching) {
            report(false)
            return false
        }
        scope.launch {
            var accepted = false
            try {
                val mapped = playbackMapper(handoff)
                val snapshot = kotlinx.coroutines.withContext(mainDispatcher) {
                    launcher.actorHostPort.captureSnapshot(peer)
                } ?: return@launch
                val binding = store.bindingFor(peer) ?: return@launch
                val gate = ProfileGate.evaluate(
                    ref = handoff.profile,
                    storedBinding = binding,
                    activeProfile = snapshot.profile,
                    authenticatedPeerId = peer,
                )
                if (!gate.approved ||
                    snapshot.kind != TvLaunchHostKind.MAIN ||
                    snapshot.authorization == null
                ) return@launch
                val cache = launcher.actorHeaderCache.write(mapped.header)
                if (!cache.ready) return@launch
                try {
                    resumePositionWriter.apply(
                        handoff = handoff,
                        accountKeyIndex = handoff.profile.tvAccountKeyIndex,
                        beforeWrite = {},
                    )
                } catch (_: Throwable) {
                }
                val generator = com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator(
                    episodes = listOf(mapped.episode),
                    links = mapped.links,
                    subtitles = mapped.subtitles,
                    preferredLink = mapped.preferredLink,
                    nextSiblingMeta = mapped.nextSibling,
                )
                kotlinx.coroutines.withContext(mainDispatcher) {
                    val localSession = object : TvLaunchSession {
                        override fun isLive(): Boolean = true
                        override fun <T : Any> withLive(action: () -> T): T = action()
                    }
                    val outcome = launcher.actorHostPort.navigateOutcome(
                        snapshot,
                        generator,
                        localSession,
                    ) { accepted = true }
                    if (outcome == TvNavigationOutcome.ACCEPTED) accepted = true
                    if (!accepted) {
                        com.lagradost.cloudstream3.tvlink.PlayerRemotePort.clearForcedInitialLink(generator)
                    }
                }
            } catch (error: Throwable) {
                TvLinkFailureLog.log("episode-launch-staged", error)
            } finally {
                report(accepted)
            }
        }
        return true
    }

    override fun close() {
        try { ticker?.cancel(false) } catch (_: Throwable) {}
        core.close()
        try { scheduler.shutdownNow() } catch (_: Throwable) {}
        try { ioExecutor.shutdownNow() } catch (_: Throwable) {}
        try { scope.cancel() } catch (_: Throwable) {}
    }
} 
