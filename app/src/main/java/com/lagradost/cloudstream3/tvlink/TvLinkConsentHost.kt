package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.tvlink.handoff.MappedWirePlayback
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingOutcome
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Opaque TV operation handle retained from consent through AwaitHandoff and Launching. */
internal class TvLinkOperationHandle(
    internal val authenticatedPeerId: String,
    internal val sessionToken: String,
    internal val sessionGeneration: Long,
) {
    private val endedRef = AtomicBoolean(false)
    @Volatile internal var consentDeadlineMs: Long = Long.MAX_VALUE
    @Volatile internal var launchDeadlineMs: Long? = null
    @Volatile internal var consentApproved: Boolean = false

    val ended: Boolean get() = endedRef.get()

    internal fun beginConsent(nowMillis: Long, windowMs: Long = 60_000L) {
        consentDeadlineMs = nowMillis + windowMs
        launchDeadlineMs = null
        consentApproved = false
        endedRef.set(false)
    }

    internal fun markConsentApproved() {
        consentApproved = true
    }

    internal fun beginLaunch(nowMillis: Long, windowMs: Long = 10_000L) {
        consentDeadlineMs = Long.MAX_VALUE
        launchDeadlineMs = nowMillis + windowMs
    }

    internal fun end(): Boolean = endedRef.compareAndSet(false, true)

    internal fun expired(nowMillis: Long): Boolean {
        if (ended) return false
        val launch = launchDeadlineMs
        return if (launch != null) nowMillis >= launch else nowMillis >= consentDeadlineMs
    }

    internal fun sameSession(session: ReceiverSessionTransport): Boolean =
        authenticatedPeerId == session.authenticatedPeerId &&
            sessionToken == session.sessionToken &&
            sessionGeneration == session.sessionGeneration

    override fun toString(): String =
        "TvLinkOperationHandle(peerPresent=${authenticatedPeerId.isNotBlank()}, " +
            "sessionGeneration=$sessionGeneration)"
}

/** Prompt state owned by one exact TV live session/operation handle. */
internal data class TvLinkOwnedPrompt(
    val requestId: String,
    val prompt: BindingConsentPrompt,
    val authenticatedPeerId: String,
    val sessionToken: String,
    val sessionGeneration: Long,
    val handle: TvLinkOperationHandle,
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
    @Volatile private var operationHandle: TvLinkOperationHandle? = null

    internal fun setOperationHandle(handle: TvLinkOperationHandle?) {
        operationHandle = handle
    }

    internal fun currentOperationHandle(): TvLinkOperationHandle? = operationHandle

    fun onOffer(offer: ProfileBindingOffer): Boolean {
        val context = contextProvider() ?: return false
        lastContext = context
        runtime.resetTvOutcome()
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

    fun onPromptRenderedHandle(handle: TvLinkOperationHandle, resumed: Boolean): Boolean {
        if (operationHandle !== handle || handle.ended) return false
        val requestId = runtime.bindingConsentPrompt()?.requestId ?: return false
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

    fun onTvOkHandle(handle: TvLinkOperationHandle): Boolean {
        if (operationHandle !== handle || handle.ended) return false
        if (!resumed) return false
        val requestId = runtime.bindingConsentPrompt()?.requestId ?: return false
        if (renderedRequestId != requestId) return false
        val context = contextProvider() ?: return false
        lastContext = context
        val result = runtime.onTvOk(requestId, context)
        publish()
        return result
    }

    fun onTvCancelHandle(handle: TvLinkOperationHandle): Boolean {
        if (operationHandle !== handle) return false
        val requestId = runtime.bindingConsentPrompt()?.requestId ?: return false
        val context = contextProvider() ?: return false
        lastContext = context
        val result = runtime.onTvCancel(requestId, context)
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

    fun lastOutcome(): ProfileBindingOutcome? = runtime.lastTvOutcome()

    fun isEligibleNow(): Boolean = contextProvider()?.isConsentEligible() == true

    private fun publish() {
        val ui = runtime.state.value
        val prompt = runtime.bindingConsentPrompt()
        val handle = operationHandle
        mutablePrompt.value = if (prompt != null && ui is ProfileBindingConsentUiState.Prompt &&
            handle != null && !handle.ended
        ) {
            val context = lastContext
            TvLinkOwnedPrompt(
                requestId = prompt.requestId,
                prompt = prompt,
                authenticatedPeerId = context?.authenticatedPeerId ?: handle.authenticatedPeerId,
                sessionToken = context?.sessionToken ?: handle.sessionToken,
                sessionGeneration = context?.sessionGeneration ?: handle.sessionGeneration,
                handle = handle,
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
        val handoffJob: AtomicReference<kotlinx.coroutines.Job?> = AtomicReference(null),
        /** Opaque one-operation handle retained across consent, AwaitHandoff and Launching. */
        val operation: AtomicReference<TvLinkOperationHandle?> = AtomicReference(null),
    )

    private val handoffScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )
    private val lock = Any()
    private val sessions = IdentityHashMap<ReceiverSessionTransport, SessionState>()
    private val mutablePrompt = MutableStateFlow<TvLinkOwnedPrompt?>(null)
    val prompt: StateFlow<TvLinkOwnedPrompt?> = mutablePrompt
    override fun onSessionOpened(session: ReceiverSessionTransport) {
        var hostRef: TvLinkConsentHost? = null
        val stateRef = AtomicReference<SessionState?>(null)
        val host = TvLinkConsentHost(
            store = store,
            transport = session,
            contextProvider = { contextProvider(session) },
            clockMillis = clockMillis,
            onStateChanged = { state ->
                val sessionState = stateRef.get()
                val owned = hostRef?.prompt?.value
                synchronized(lock) {
                    if (owned != null) {
                        mutablePrompt.value = owned
                    } else if (mutablePrompt.value?.handle?.sameSession(session) == true) {
                        mutablePrompt.value = null
                    }
                }
                if (sessionState != null) {
                    when (state) {
                        ProfileBindingConsentUiState.Idle -> {
                            val op = sessionState.operation.get()
                            if (op != null && !op.ended) {
                                if (sessionState.host.lastOutcome() == ProfileBindingOutcome.APPROVED) {
                                    op.markConsentApproved()
                                } else if (!op.consentApproved) {
                                    endOperation(sessionState, "consent-cleared")
                                }
                            }
                        }
                        is ProfileBindingConsentUiState.Status -> {
                            when (state.message) {
                                BindingConsentText.DECLINED,
                                BindingConsentText.TIMED_OUT,
                                BindingConsentText.PIN_LOCKED,
                                PROFILE_BINDING_SAVE_FAILED,
                                -> endOperation(sessionState, state.message)
                            }
                        }
                        else -> Unit
                    }
                }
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
        stateRef.set(state)
        synchronized(lock) {
            sessions[session] = state
        }
        state.ticker = try {
            scheduler.scheduleAtFixedRate(
                {
                    try {
                        val now = clockMillis()
                        // Deadline owner never waits behind consent network/store or its lock.
                        val op = state.operation.get()
                        if (op != null && op.expired(now)) {
                            endOperation(state, "deadline")
                        }
                        try {
                            ioExecutor.execute {
                                try {
                                    host.tick(now)
                                    if (!host.isEligibleNow()) {
                                        endOperation(state, "eligibility")
                                    }
                                    host.onHostStateChanged()
                                } catch (error: Throwable) {
                                    failOwnedSession(session, "consent-timeout-tick", error)
                                }
                            }
                        } catch (error: Throwable) {
                            TvLinkFailureLog.log("consent-timer-executor", error)
                            failOwnedSession(session, "consent-timer-executor", error)
                        }
                    } catch (error: Throwable) {
                        failOwnedSession(session, "consent-timeout-tick", error)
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
            if (mutablePrompt.value?.handle?.sameSession(session) == true) {
                mutablePrompt.value = null
            }
            removed
        } ?: return
        state.ticker?.cancel(false)
        state.handoffJob.get()?.cancel()
        state.operation.getAndSet(null)?.end()
        endOwnedPrompt(session)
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

    private fun endOwnedPrompt(session: ReceiverSessionTransport) {
        synchronized(lock) {
            if (mutablePrompt.value?.handle?.sameSession(session) == true) {
                mutablePrompt.value = null
            }
        }
    }

    private fun endOperation(state: SessionState, operation: String) {
        val handle = state.operation.getAndSet(null) ?: return
        if (!handle.end()) return
        endOwnedPrompt(state.session)
        state.handoffJob.getAndSet(null)?.cancel()
        if (operation == "deadline") {
            try {
                ioExecutor.execute {
                    try {
                        state.host.onSessionDisconnected()
                    } catch (error: Throwable) {
                        TvLinkFailureLog.log("consent-deadline-clear", error)
                    }
                }
            } catch (error: Throwable) {
                TvLinkFailureLog.log("consent-deadline-executor", error)
            }
        }
    }

    fun hostStateChanged(): Boolean {
        val snapshot = synchronized(lock) { sessions.values.toList() }
        if (snapshot.isEmpty()) return false
        return try {
            ioExecutor.execute {
                snapshot.forEach { state ->
                    try {
                        if (!state.host.isEligibleNow()) {
                            endOperation(state, "eligibility")
                        }
                        state.host.onHostStateChanged()
                    } catch (error: Throwable) {
                        TvLinkFailureLog.log("consent-host-state", error)
                    }
                }
            }
            true
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-host-state-executor", error)
            false
        }
    }

    private fun queueOperation(
        operation: String,
        action: (SessionState) -> Unit,
    ): Boolean {
        val snapshot = synchronized(lock) { sessions.values.firstOrNull() } ?: return false
        return try {
            ioExecutor.execute {
                try {
                    action(snapshot)
                } catch (error: Throwable) {
                    failOwnedSession(snapshot.session, operation, error)
                }
            }
            true
        } catch (error: Throwable) {
            TvLinkFailureLog.log("$operation-executor", error)
            false
        }
    }

    fun promptRendered(handle: TvLinkOperationHandle, resumed: Boolean): Boolean =
        routeHandle(handle, "consent-prompt-rendered") { state ->
            state.host.onPromptRenderedHandle(handle, resumed).let { }
        }

    fun tvOk(handle: TvLinkOperationHandle): Boolean =
        routeHandle(handle, "consent-approve") { state -> state.host.onTvOkHandle(handle).let { } }

    fun tvCancel(handle: TvLinkOperationHandle): Boolean =
        routeHandle(handle, "consent-cancel") { state -> state.host.onTvCancelHandle(handle).let { } }

    fun queueFailure(operation: String, error: Throwable): Boolean =
        queueOperation(operation) { state -> failOwnedSession(state.session, operation, error) }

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
            if (mutablePrompt.value?.handle?.sameSession(session) == true) {
                mutablePrompt.value = null
            }
            removed
        }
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

    private fun rejectOffer(session: ReceiverSessionTransport, requestId: String) {
        try {
            session.sendDecision(ProfileBindingDecision(requestId, approved = false))
        } catch (error: Throwable) {
            TvLinkFailureLog.log("consent-offer-reject", error)
        }
    }

    override fun onPayload(session: ReceiverSessionTransport, payload: Any): Boolean {
        val state = synchronized(lock) { sessions[session] } ?: return false
        return when (payload) {
            is Handoff -> {
                val now = clockMillis()
                if (contextProvider(session)?.isConsentEligible() != true) {
                    // Denied actions never touch the launcher or emit a status (fresh eligibility at use).
                    TvLinkFailureLog.log("handoff-not-eligible", IllegalStateException())
                    return false
                }
                var rejectReason: com.lagradost.cloudstream3.lanlink.wire.HandoffReason? = null
                val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
                val accepted = synchronized(state) {
                    if (state.handoffJob.get() != null) {
                        rejectReason = com.lagradost.cloudstream3.lanlink.wire.HandoffReason.busy
                        false
                    } else {
                        val existing = state.operation.get()
                        val handle = if (existing != null) {
                            if (existing.ended || existing.expired(now)) {
                                endOperation(state, "deadline")
                                rejectReason = com.lagradost.cloudstream3.lanlink.wire.HandoffReason.not_ready
                                null
                            } else if (state.host.currentOperationHandle() === existing &&
                                !existing.consentApproved
                            ) {
                                rejectReason = com.lagradost.cloudstream3.lanlink.wire.HandoffReason.not_ready
                                null
                            } else {
                                existing.beginLaunch(now)
                                existing
                            }
                        } else {
                            TvLinkOperationHandle(
                                authenticatedPeerId = session.authenticatedPeerId,
                                sessionToken = session.sessionToken,
                                sessionGeneration = session.sessionGeneration,
                            ).also {
                                it.beginLaunch(now)
                                state.operation.set(it)
                                state.host.setOperationHandle(it)
                            }
                        }
                        if (handle == null) {
                            false
                        } else {
                            val job = handoffScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                                gate.await()
                                try {
                                    state.handler.handle(payload, session)
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (error: Throwable) {
                                    failOwnedSession(session, "handoff-runtime", error, handoffId = payload.id)
                                } finally {
                                    if (state.operation.compareAndSet(handle, null)) handle.end()
                                }
                            }
                            state.handoffJob.set(job)
                            job.invokeOnCompletion { state.handoffJob.compareAndSet(job, null) }
                            gate.complete(Unit)
                            job.start()
                            true
                        }
                    }
                }
                if (!accepted) {
                    rejectHandoff(
                        session,
                        payload.id,
                        rejectReason ?: com.lagradost.cloudstream3.lanlink.wire.HandoffReason.busy,
                    )
                }
                accepted
            }
            is ProfileBindingOffer -> {
                try {
                    ioExecutor.execute {
                        try {
                            val repeat = synchronized(state) {
                                if (state.operation.get() != null) {
                                    val activePrompt = state.host.prompt.value
                                    if (activePrompt == null || activePrompt.requestId != payload.requestId) {
                                        rejectOffer(session, payload.requestId)
                                    }
                                    true
                                } else {
                                    val now = clockMillis()
                                    val handle = TvLinkOperationHandle(
                                        authenticatedPeerId = session.authenticatedPeerId,
                                        sessionToken = session.sessionToken,
                                        sessionGeneration = session.sessionGeneration,
                                    )
                                    handle.beginConsent(now)
                                    state.operation.set(handle)
                                    state.host.setOperationHandle(handle)
                                    false
                                }
                            }
                            if (!repeat) {
                                val accepted = state.host.onOffer(payload)
                                if (!accepted) {
                                    val op = state.operation.getAndSet(null)
                                    op?.end()
                                    endOwnedPrompt(session)
                                }
                            }
                        } catch (error: Throwable) {
                            failOwnedSession(session, "consent-offer", error, requestId = payload.requestId)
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
                            failOwnedSession(session, "consent-decision", error, requestId = payload.requestId)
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
            else -> {
                TvLinkFailureLog.log("receiver-inbound-unexpected", IllegalArgumentException())
                failOwnedSession(session, "receiver-inbound-unexpected", IllegalArgumentException())
                false
            }
        }
    }

    private fun rejectHandoff(
        session: ReceiverSessionTransport,
        handoffId: String,
        reason: com.lagradost.cloudstream3.lanlink.wire.HandoffReason,
    ): Boolean = try {
        session.sendStatus(
            HandoffStatus(
                id = handoffId,
                state = com.lagradost.cloudstream3.lanlink.wire.HandoffState.REJECTED,
                reason = reason,
            ),
        )
    } catch (error: Throwable) {
        TvLinkFailureLog.log("handoff-reject", error)
        false
    }

    private fun routeHandle(
        handle: TvLinkOperationHandle,
        operation: String,
        action: (SessionState) -> Unit,
    ): Boolean {
        val target = synchronized(lock) {
            sessions.values.firstOrNull { it.operation.get() === handle && !handle.ended }
        } ?: return false
        if (!handle.sameSession(target.session)) return false
        return try {
            ioExecutor.execute {
                try {
                    if (target.operation.get() === handle && !handle.ended) action(target)
                } catch (error: Throwable) {
                    TvLinkFailureLog.log(operation, error)
                }
            }
            true
        } catch (error: Throwable) {
            TvLinkFailureLog.log("$operation-executor", error)
            failOwnedSession(target.session, "$operation-executor", error)
            false
        }
    }

    /** Test hook: drive pending consent/launch deadlines without waiting behind IO/network. */
    fun checkTimeouts(nowMillis: Long) {
        val snapshot = synchronized(lock) { sessions.values.toList() }
        snapshot.forEach { state ->
            val op = state.operation.get()
            if (op != null && op.expired(nowMillis)) {
                endOperation(state, "deadline")
            } else if (op != null && !state.host.isEligibleNow()) {
                endOperation(state, "eligibility")
            }
        }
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
