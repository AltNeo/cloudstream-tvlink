package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.tvlink.BindingConsentPrompt
import com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState
import com.lagradost.cloudstream3.tvlink.ProfileConsentRole
import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneInbound
import com.lagradost.cloudstream3.tvlink.TvLinkProfileConsent
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * P1 phone coordinator backend implementing the existing UI [TvLinkHandoffBackend] contract.
 *
 * Real adapters inject the live session/transport and phone header cache; this class never owns
 * sockets or Android UI. Mapping, cache reads, consent/store and transport delivery run on
 * [ioDispatcher], never on the caller's main dispatcher. All statuses are tagged with the exact
 * [SendToTvRequest.operationId]; stale/unknown updates are ignored. No media values are logged or
 * exposed in exception/diagnostic strings.
 */
internal class TvLinkPhoneHandoff(
    private val sessionPort: HandoffSessionPort,
    private val transport: HandoffTransportPort,
    private val headerCache: HeaderCachePort,
    private val capabilities: ProviderCapabilityLookup,
    bindingStore: ProfileBindingStore,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    newConsentRequestId: () -> String = { ProfileBindingStore.newBindingId() },
    newHandoffId: () -> String = { ProfileBindingStore.newBindingId() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    effects: java.util.concurrent.Executor = boundedEffectExecutor(),
) : TvLinkHandoffBackend {
    private val transportRouter = HandoffTransportRouter(transport)
    private val profileConsent = TvLinkProfileConsent(
        role = ProfileConsentRole.PHONE,
        store = bindingStore,
        transport = transportRouter,
        newBindingId = { ProfileBindingStore.newBindingId() },
        clockMillis = clockMillis,
    )
    private val coordinator = HandoffCoordinator(
        sessionPort = sessionPort,
        transport = transport,
        transportRouter = transportRouter,
        consent = profileConsent,
        newConsentRequestId = newConsentRequestId,
        newHandoffId = newHandoffId,
        clockMillis = clockMillis,
        effects = effects,
    )
    private val mutableTargets = MutableStateFlow<List<TvTarget>>(emptyList())
    override val targets: StateFlow<List<TvTarget>> = mutableTargets

    override val status: StateFlow<TvHandoffUpdate> get() = coordinator.status

    /** Observable consent-core state for the separate phone consent prompt component. */
    val consentState: StateFlow<ProfileBindingConsentUiState> get() = profileConsent.state

    /** Host mapping to the existing consent prompt model. */
    fun bindingConsentPrompt(): BindingConsentPrompt? = profileConsent.bindingConsentPrompt()

    /** Session adapter target/readiness update hook. */
    fun updateTargets(targets: List<TvTarget>) {
        mutableTargets.value = Collections.unmodifiableList(ArrayList(targets))
    }

    override fun isSendable(peerId: String): Boolean {
        val target = mutableTargets.value.firstOrNull { it.peerId == peerId } ?: return false
        if (!target.sendable) return false
        val session = sessionPort.currentSession() ?: return false
        return session.authenticatedPeerId == peerId &&
            session.authenticated &&
            session.pinned &&
            session.playGranted &&
            session.localDeviceId.isNotBlank() &&
            session.sessionToken.isNotBlank() &&
            session.sessionGeneration >= 1L &&
            session.localProfile != null
    }

    override suspend fun send(peerId: String, request: SendToTvRequest) {
        val operationId = request.operationId
        val tvName = mutableTargets.value.firstOrNull { it.peerId == peerId }?.name ?: "TV"
        // Claim synchronously before any async header-cache or mapper I/O. A second send while
        // an operation is active is rejected busy; the first op/prompt/session/deadline survive.
        val operationToken = coordinator.begin(operationId)
        if (operationToken <= 0L) {
            coordinator.rejectBusy(operationId, tvName)
            return
        }
        try {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                if (!isSendable(peerId)) {
                    coordinator.reject(
                        operationToken = operationToken,
                        operationId = operationId,
                        tvName = tvName,
                        failure = HandoffFailure.DISCONNECTED,
                        canPlayHere = true,
                    )
                    return@withContext
                }

                val parentId = request.episode.parentId
                val cachedHeader = try {
                    headerCache.read(parentId.toString())
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    TvLinkFailureLog.log("handoff-cache-read", error)
                    null
                }
                if (cachedHeader == null || cachedHeader.id != parentId) {
                    coordinator.reject(
                        operationToken = operationToken,
                        operationId = operationId,
                        tvName = tvName,
                        failure = HandoffFailure.NO_LINKS,
                    )
                    return@withContext
                }

                val mapped = try {
                    WireMapper.map(
                        header = cachedHeader,
                        episode = request.episode,
                        links = request.links,
                        capabilities = capabilities,
                        subtitles = request.subtitles,
                    )
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    TvLinkFailureLog.log("handoff-map", error)
                    coordinator.reject(
                        operationToken = operationToken,
                        operationId = operationId,
                        tvName = tvName,
                        failure = HandoffFailure.UNSUPPORTED,
                    )
                    return@withContext
                }

                if (mapped.links.isEmpty()) {
                    val failure = when {
                        mapped.droppedBySource.values.any {
                            it.credential > 0 || it.requiresPhone > 0
                        } -> HandoffFailure.REQUIRES_PHONE
                        mapped.droppedBySource.values.any { it.unsupported > 0 } ||
                            mapped.hasOverflow -> HandoffFailure.UNSUPPORTED
                        else -> HandoffFailure.NO_LINKS
                    }
                    coordinator.reject(
                        operationToken = operationToken,
                        operationId = operationId,
                        tvName = tvName,
                        failure = failure,
                    )
                    return@withContext
                }
                if (mapped.hasOverflow) {
                    coordinator.reject(
                        operationToken = operationToken,
                        operationId = operationId,
                        tvName = tvName,
                        failure = HandoffFailure.UNSUPPORTED,
                    )
                    return@withContext
                }
                if (!fitsWireBudget(mapped)) {
                    coordinator.reject(
                        operationToken = operationToken,
                        operationId = operationId,
                        tvName = tvName,
                        failure = HandoffFailure.UNSUPPORTED,
                    )
                    return@withContext
                }

                currentCoroutineContext().ensureActive()
                coordinator.send(
                    operationToken = operationToken,
                    operationId = operationId,
                    peerId = peerId,
                    tvName = tvName,
                    mapped = mapped,
                    startPositionMs = mapped.episode.position,
                )
            }
        } catch (cancel: CancellationException) {
            // Cancelled before the coordinator created its pending op: release the claim so a
            // later send is not rejected busy by a dead operation.
            coordinator.cancelOperation(operationToken, operationId)
            throw cancel
        }
    }

    /**
     * Early pure preflight before any consent offer/prompt/store mutation. Uses fixed valid
     * placeholder ids/numeric widths so it is conservative; placeholder is never sent/persisted.
     * The final actual-ref encode guard in [HandoffCoordinator] still runs before transport send.
     */
    private fun fitsWireBudget(mapped: MappedHandoff): Boolean {
        val placeholder = Handoff(
            id = "a".repeat(HandoffLimits.MAX_ID_UTF8_BYTES),
            leaseGen = Long.MAX_VALUE,
            profile = ProfileBindingRef(
                peerId = "a".repeat(HandoffLimits.MAX_PEER_ID_UTF8_BYTES),
                phoneAccountKeyIndex = Int.MAX_VALUE,
                tvAccountKeyIndex = Int.MAX_VALUE,
                bindingId = "0".repeat(HandoffLimits.BINDING_ID_HEX_CHARS),
            ),
            header = mapped.header,
            episode = mapped.episode,
            siblings = null,
            links = mapped.links,
            subs = mapped.subs,
            preferredLink = mapped.preferredLink,
            startPositionMs = Long.MAX_VALUE,
        )
        return try {
            WireCodec.encode(WireCodec.handoffEnvelope(placeholder, sequence = 0L))
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            TvLinkFailureLog.log("handoff-budget", error)
            false
        }
    }

    // ----- Inbound session/message hooks for real adapters -----

    fun onProfileBindingQuote(
        quote: ProfileBindingQuote,
        session: ProfileBindingSessionContext,
    ): Boolean = coordinator.onQuote(quote, session)

    fun onProfileBindingDecision(
        decision: ProfileBindingDecision,
        session: ProfileBindingSessionContext,
    ): Boolean = coordinator.onTvDecision(decision, session)

    fun onHandoffStatus(
        status: HandoffStatus,
        session: ProfileBindingSessionContext,
    ): Boolean = coordinator.onHandoffStatus(status, session)

    /** Typed adapter dispatch; [session] must be the captured origin snapshot of the frame. */
    fun deliverMessage(
        payload: TvLinkPhoneInbound,
        session: ProfileBindingSessionContext,
    ): Boolean = when (payload) {
        is TvLinkPhoneInbound.Quote -> coordinator.onQuote(payload.quote, session)
        is TvLinkPhoneInbound.Decision -> coordinator.onTvDecision(payload.decision, session)
        is TvLinkPhoneInbound.Status -> coordinator.onHandoffStatus(payload.status, session)
        is TvLinkPhoneInbound.Offer -> {
            // Offer is TV-bound; receiving it here is unexpected input: log safe class + end op.
            TvLinkFailureLog.log("phone-inbound-unexpected", IllegalArgumentException())
            coordinator.onUnexpectedInbound()
            false
        }
    }

    /** Owner of the phone prompt being shown; the UI captures it once and then acts only through it. */
    fun promptOwner(requestId: String): PhoneOperation? = coordinator.promptOwner(requestId)

    fun onSessionChanged(session: ProfileBindingSessionContext?) {
        coordinator.onSessionChanged(session)
    }

    fun onSessionDisconnected() {
        coordinator.onSessionDisconnected()
    }

    /** Timer hook: resumes the 60 s consent core window or 10 s play-start timeout. */
    fun checkTimeouts(nowMillis: Long = clockMillis()): Boolean =
        coordinator.checkTimeouts(nowMillis)
}
