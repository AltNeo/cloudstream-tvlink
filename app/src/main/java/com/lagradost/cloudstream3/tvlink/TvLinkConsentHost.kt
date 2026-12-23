package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.tvlink.handoff.MappedWirePlayback
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingTransport
import com.lagradost.cloudstream3.tvlink.handoff.ReceiverHandoffHandler
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.tvlink.handoff.WirePlaybackMapper
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Prompt state owned by one exact TV live session/request identity. */
internal data class TvLinkOwnedPrompt(
    val requestId: String,
    val prompt: BindingConsentPrompt,
    val authenticatedPeerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
) {
    override fun toString(): String =
        "TvLinkOwnedPrompt(role=${prompt.role}, requestPresent=${requestId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

/**
 * Per-live-session TV consent host. Fresh session/profile/host/grant context is requested
 * from the owner at every callback; prompt visibility is true only after the UI host reports
 * the prompt actually rendered while RESUMED.
 */
internal class TvLinkConsentHost(
    store: ProfileBindingStore,
    transport: ProfileBindingTransport,
    private val contextProvider: () -> ProfileBindingSessionContext?,
    newBindingId: () -> String = { ProfileBindingStore.newBindingId() },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onStateChanged: (ProfileBindingConsentUiState) -> Unit = {},
) {
    private val runtime = TvLinkProfileConsent(
        role = ProfileConsentRole.TV,
        store = store,
        transport = transport,
        newBindingId = newBindingId,
        clockMillis = clockMillis,
    )
    val state: StateFlow<ProfileBindingConsentUiState> = runtime.state
    val consentState: StateFlow<ProfileBindingConsentUiState> = runtime.state
    private val mutablePrompt = MutableStateFlow<TvLinkOwnedPrompt?>(null)
    val prompt: StateFlow<TvLinkOwnedPrompt?> = mutablePrompt
    private var renderedRequestId: String? = null
    private var resumed = false
    private var lastContext: ProfileBindingSessionContext? = null

    fun onOffer(offer: ProfileBindingOffer): Boolean {
        val context = contextProvider() ?: return false
        lastContext = context
        val result = runtime.onOffer(offer, context)
        publish()
        return result
    }

    fun onPhoneDecision(decision: ProfileBindingDecision): Boolean {
        val context = contextProvider() ?: return false
        lastContext = context
        val result = runtime.onPhoneDecision(decision, context)
        publish()
        return result
    }

    fun onPromptRendered(requestId: String, resumed: Boolean): Boolean {
        this.resumed = resumed
        if (!resumed) {
            renderedRequestId = null
            val hidden = runtime.onTvPromptHidden(requestId)
            publish()
            return hidden
        }
        renderedRequestId = requestId
        val visible = runtime.onTvPromptVisible(requestId)
        publish()
        return visible
    }

    fun onResumedChanged(resumed: Boolean) {
        this.resumed = resumed
        if (!resumed) {
            val requestId = renderedRequestId
            renderedRequestId = null
            runtime.onTvPromptHidden(requestId)
            publish()
        }
    }

    fun onTvOk(requestId: String): Boolean {
        if (!resumed || renderedRequestId != requestId) return false
        val context = contextProvider() ?: return false
        lastContext = context
        val result = runtime.onTvOk(requestId, context)
        publish()
        return result
    }

    /** Explicit TV OK/approve callback; only valid after rendered+RESUMED. */
    fun onApprove(requestId: String): Boolean = onTvOk(requestId)

    fun onTvCancel(requestId: String): Boolean {
        val context = contextProvider() ?: return false
        lastContext = context
        val result = runtime.onTvCancel(requestId, context)
        publish()
        return result
    }

    /** Explicit TV Cancel callback. */
    fun onCancel(requestId: String): Boolean = onTvCancel(requestId)

    fun onPromptHidden(requestId: String? = renderedRequestId): Boolean {
        if (requestId != null && renderedRequestId == requestId) renderedRequestId = null
        val result = runtime.onTvPromptHidden(requestId)
        publish()
        return result
    }

    fun onHostStateChanged(): Boolean {
        val context = contextProvider()
        lastContext = context
        val result = runtime.onLocalStateChanged(context)
        publish()
        return result
    }

    fun onSessionDisconnected() {
        runtime.onSessionDisconnected()
        publish()
    }

    fun tick(nowMillis: Long = clockMillis()): Boolean {
        val result = runtime.checkTimeout(nowMillis)
        publish()
        return result
    }

    fun onLocalProfileChanged(authenticatedPeerId: String, currentProfile: com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot?): Boolean {
        val result = runtime.onLocalProfileChanged(authenticatedPeerId, currentProfile)
        publish()
        return result
    }

    fun forgetPeer(authenticatedPeerId: String): Boolean {
        val result = runtime.forgetPeer(authenticatedPeerId)
        publish()
        return result
    }

    fun currentPrompt(): BindingConsentPrompt? = runtime.bindingConsentPrompt()

    private fun publish() {
        val ui = runtime.state.value
        val prompt = runtime.bindingConsentPrompt()
        mutablePrompt.value = if (prompt != null && ui is ProfileBindingConsentUiState.Prompt) {
            val context = lastContext
            TvLinkOwnedPrompt(
                requestId = prompt.requestId,
                prompt = prompt,
                authenticatedPeerId = context?.authenticatedPeerId.orEmpty(),
                sessionToken = context?.sessionToken.orEmpty(),
                sessionGeneration = context?.sessionGeneration ?: 0L,
            )
        } else {
            null
        }
        onStateChanged(ui)
    }
}

/**
 * Production-shaped receiver session port: routes typed envelopes on IO, creates a fresh
 * consent host per live session, drives 60 s monotonic timeout ticks, and runs handoff
 * launch through the existing TvLauncher/TvLaunchSession contract.
 */
internal class TvLinkReceiverSessionPort(
    private val store: ProfileBindingStore,
    private val launcher: TvLauncher,
    private val contextProvider: (ReceiverSessionTransport) -> ProfileBindingSessionContext?,
    private val onConsentState: (ReceiverSessionTransport, ProfileBindingConsentUiState) -> Unit = { _, _ -> },
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val playbackMapper: suspend (Handoff) -> MappedWirePlayback = { WirePlaybackMapper.map(it) },
    private val ioExecutor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tvlink-consent-io").apply { isDaemon = true }
    },
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tvlink-consent-timer").apply { isDaemon = true }
    },
) : ReceiverSessionPort, AutoCloseable {
    private class SessionState(
        val session: ReceiverSessionTransport,
        val host: TvLinkConsentHost,
        val handler: ReceiverHandoffHandler,
        var ticker: ScheduledFuture<*>? = null,
        /** Single in-flight handoff per session; cancelled with the session (terminal fence). */
        val handoffJob: java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?> =
            java.util.concurrent.atomic.AtomicReference(null),
    )

    private val handoffScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )
    private val lock = Any()
    private val sessions = IdentityHashMap<ReceiverSessionTransport, SessionState>()
    private val mutablePrompt = MutableStateFlow<TvLinkOwnedPrompt?>(null)
    val prompt: StateFlow<TvLinkOwnedPrompt?> = mutablePrompt
    @Volatile
    private var activeState: SessionState? = null

    override fun onSessionOpened(session: ReceiverSessionTransport) {
        var hostRef: TvLinkConsentHost? = null
        val host = TvLinkConsentHost(
            store = store,
            transport = session,
            contextProvider = { contextProvider(session) },
            clockMillis = clockMillis,
            onStateChanged = { state ->
                mutablePrompt.value = hostRef?.prompt?.value
                try {
                    onConsentState(session, state)
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("consent-state-callback", error)
                }
            },
        )
        hostRef = host
        val handler = ReceiverHandoffHandler(launcher, playbackMapper)
        val state = SessionState(session, host, handler)
        synchronized(lock) {
            sessions[session] = state
            activeState = state
        }
        state.ticker = try {
            scheduler.scheduleAtFixedRate(
                {
                    try {
                        ioExecutor.execute {
                            try {
                                host.tick(clockMillis())
                                host.onHostStateChanged()
                            } catch (error: Throwable) {
                                failOwnedSession(session, "consent-timeout-tick", error)
                            }
                        }
                    } catch (error: Throwable) {
                        TvLinkFailureLog.log("consent-timer-executor", error)
                        failOwnedSession(session, "consent-timer-executor", error)
                    }
                },
                TICK_MILLIS,
                TICK_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-timer-schedule", error)
            failOwnedSession(session, "consent-timer-schedule", error)
            null
        }
    }

    override fun onSessionClosed(session: ReceiverSessionTransport) {
        val state = synchronized(lock) {
            val removed = sessions.remove(session)
            if (activeState === removed) activeState = null
            removed
        } ?: return
        state.ticker?.cancel(false)
        state.handoffJob.get()?.cancel()
        mutablePrompt.value = null
        try {
            ioExecutor.execute {
                try {
                    state.host.onSessionDisconnected()
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("consent-session-close", error)
                }
            }
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-close-executor", error)
        }
    }

    private fun queue(operation: String, action: (SessionState) -> Unit): Boolean {
        val state = activeState ?: return false
        return try {
            ioExecutor.execute {
                try {
                    action(state)
                } catch (error: Throwable) {
                    failOwnedSession(state.session, operation, error)
                }
            }
            true
        } catch (error: Throwable) {
            TvLinkFailureLog.log("$operation-executor", error)
            failOwnedSession(state.session, "$operation-executor", error)
            false
        }
    }

    /** Queue UI callback onto the IO owner; never runs directly on UI thread. */
    fun queuePromptRendered(requestId: String, resumed: Boolean): Boolean =
        queue("consent-prompt-rendered") { state -> state.host.onPromptRendered(requestId, resumed).let { } }

    fun queueApprove(requestId: String): Boolean =
        queue("consent-approve") { state -> state.host.onApprove(requestId).let { } }

    fun queueCancel(requestId: String): Boolean =
        queue("consent-cancel") { state -> state.host.onCancel(requestId).let { } }

    fun queueHostStateChanged(): Boolean =
        queue("consent-host-state") { state -> state.host.onHostStateChanged().let { } }

    /** Host adapter failure hook for exact active session (safe static operation name only). */
    fun queueFailure(operation: String, error: Throwable): Boolean {
        val state = activeState ?: return false
        return try {
            ioExecutor.execute { failOwnedSession(state.session, operation, error) }
            true
        } catch (executorError: Throwable) {
            TvLinkFailureLog.log("$operation-executor", executorError)
            failOwnedSession(state.session, "$operation-executor", executorError)
            false
        }
    }

    private fun failOwnedSession(
        session: ReceiverSessionTransport,
        operation: String,
        error: Throwable,
        requestId: String? = null,
        handoffId: String? = null,
    ) {
        TvLinkFailureLog.log(operation, error)
        val state = synchronized(lock) {
            val removed = sessions.remove(session)
            if (activeState === removed) activeState = null
            removed
        }
        mutablePrompt.value = null
        if (state != null) {
            state.ticker?.cancel(false)
            state.handoffJob.get()?.cancel()
            try {
                state.host.onSessionDisconnected()
            } catch (cleanupError: Throwable) {
                TvLinkFailureLog.log("$operation-clear", cleanupError)
            }
            try {
                if (requestId != null) {
                    session.sendDecision(ProfileBindingDecision(requestId, approved = false))
                }
                if (handoffId != null) {
                    session.sendStatus(
                        HandoffStatus(
                            id = handoffId,
                            state = com.lagradost.cloudstream3.lanlink.wire.HandoffState.REJECTED,
                            reason = com.lagradost.cloudstream3.lanlink.wire.HandoffReason.not_ready,
                        ),
                    )
                }
            } catch (notifyError: Throwable) {
                TvLinkFailureLog.log("$operation-notify", notifyError)
            }
        }
        session.failClosed()
    }

    override fun onPayload(session: ReceiverSessionTransport, payload: Any): Boolean {
        val state = synchronized(lock) { sessions[session] } ?: return false
        return when (payload) {
            is Handoff -> {
                // One handoff at a time per session: a second is rejected explicitly (phone must not wait).
                val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
                val job = handoffScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    gate.await()
                    try {
                        state.handler.handle(payload, session)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (error: Throwable) {
                        failOwnedSession(session, "handoff-runtime", error, handoffId = payload.id)
                    }
                }
                val previous = state.handoffJob.get()
                if ((previous != null && previous.isActive) || !state.handoffJob.compareAndSet(previous, job)) {
                    job.cancel()
                    try {
                        session.sendStatus(
                            HandoffStatus(
                                id = payload.id,
                                state = com.lagradost.cloudstream3.lanlink.wire.HandoffState.REJECTED,
                                reason = com.lagradost.cloudstream3.lanlink.wire.HandoffReason.busy,
                            ),
                        )
                    } catch (error: Throwable) {
                        TvLinkFailureLog.log("handoff-busy-reject", error)
                    }
                    return false
                }
                gate.complete(Unit)
                job.start()
                true
            }
            is ProfileBindingOffer -> {
                try {
                    ioExecutor.execute {
                        try {
                            state.host.onOffer(payload)
                        } catch (error: Throwable) {
                            failOwnedSession(
                                session,
                                "consent-offer",
                                error,
                                requestId = payload.requestId,
                            )
                        }
                    }
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("consent-offer-executor", error)
                    failOwnedSession(session, "consent-offer-executor", error, requestId = payload.requestId)
                    return false
                }
                true
            }
            is ProfileBindingDecision -> {
                try {
                    ioExecutor.execute {
                        try {
                            state.host.onPhoneDecision(payload)
                        } catch (error: Throwable) {
                            failOwnedSession(
                                session,
                                "consent-decision",
                                error,
                                requestId = payload.requestId,
                            )
                        }
                    }
                } catch (error: Throwable) {
                    TvLinkFailureLog.log("consent-decision-executor", error)
                    failOwnedSession(session, "consent-decision-executor", error, requestId = payload.requestId)
                    return false
                }
                true
            }
            is HandoffStatus -> true
            else -> false
        }
    }

    /**
     * UI callbacks. Bound to the exact [TvLinkOwnedPrompt] (request + session token + generation) the
     * UI rendered; a different session's prompt with the same request id is never touched. Returns
     * false when no live session still owns exactly that prompt, or the IO owner rejected the work.
     */
    fun promptRendered(owner: TvLinkOwnedPrompt, resumed: Boolean): Boolean =
        routePrompt(owner, "promptRendered") { it.host.onPromptRendered(owner.requestId, resumed) }

    fun tvOk(owner: TvLinkOwnedPrompt): Boolean =
        routePrompt(owner, "tvOk") { it.host.onTvOk(owner.requestId) }

    fun tvCancel(owner: TvLinkOwnedPrompt): Boolean =
        routePrompt(owner, "tvCancel") { it.host.onTvCancel(owner.requestId) }

    private fun routePrompt(owner: TvLinkOwnedPrompt, operation: String, action: (SessionState) -> Unit): Boolean {
        val target = synchronized(lock) {
            sessions.values.firstOrNull { it.host.prompt.value.isSameOwner(owner) }
        } ?: return false
        // Re-check on the IO owner so a prompt replaced meanwhile is not acted on.
        ioExecutor.execute {
            try {
                if (target.host.prompt.value.isSameOwner(owner)) action(target)
            } catch (error: Exception) {
                logHostFailure(operation, error)
            }
        }
        return true
    }

    private fun TvLinkOwnedPrompt?.isSameOwner(owner: TvLinkOwnedPrompt): Boolean =
        this != null && requestId == owner.requestId &&
            sessionToken == owner.sessionToken && sessionGeneration == owner.sessionGeneration

    /** Test hook: drive pending consent deadlines deterministically on the IO owner. */
    fun checkTimeouts(nowMillis: Long) {
        val snapshot = synchronized(lock) { sessions.values.toList() }
        try {
            ioExecutor.execute {
                snapshot.forEach { state ->
                    try {
                        state.host.tick(nowMillis)
                        state.host.onHostStateChanged()
                    } catch (error: Throwable) {
                        failOwnedSession(state.session, "consent-timeout", error)
                    }
                }
            }
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-timeout-executor", error)
            snapshot.forEach { state ->
                failOwnedSession(state.session, "consent-timeout-executor", error)
            }
        }
    }

    override fun close() {
        val snapshot = synchronized(lock) {
            val values = sessions.values.toList()
            sessions.clear()
            values
        }
        snapshot.forEach { it.ticker?.cancel(false) }
        snapshot.forEach { it.handoffJob.get()?.cancel() }
        handoffScope.cancel()
        try {
            scheduler.shutdownNow()
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-scheduler-close", error)
        }
        try {
            ioExecutor.shutdownNow()
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-io-close", error)
        }
    }

    private companion object {
        const val TICK_MILLIS = 250L
    }
}
