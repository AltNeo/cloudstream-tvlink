package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.DefaultManualEndpointParser
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPhonePairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PhonePairingExchange
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.wire.Bye
import com.lagradost.cloudstream3.lanlink.wire.DisplayName
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Owns phone pairing and pinned IK reconnect sessions. Ready is published only after the
 * qualified handshake authenticates the pinned TV key and a Hello acknowledgement is validated.
 */
internal interface PhoneDeadlineScheduler : TransportDeadlineScheduler, AutoCloseable

internal class TvLinkPhoneRuntime(
    private val state: ObservedTvLinkState,
    private val noise: TvLinkReceiverNoise,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discoveryHints: DiscoveryEndpointHints = discoveryEndpointHints(),
    phoneStateSink: MutableStateFlow<TvLinkPhoneState> = MutableStateFlow(TvLinkPhoneState()),
    private val initialRetryMillis: Long = 1_000L,
    private val maxRetryMillis: Long = 30_000L,
    private val localDeviceName: () -> String = { TvLinkDeviceName.FALLBACK },
    private val sessionSchedulerFactory: (() -> PhoneDeadlineScheduler)? = null,
    private val sessionKeepAliveEnabled: Boolean = true,
    private val progressSyncHook: com.lagradost.cloudstream3.tvlink.progress.ProgressSyncPhoneHook? = null,
) : TvLinkPairingActions, TvLinkPhoneActions, TvLinkPhoneLiveGateway, AutoCloseable {
    private val mutablePhoneState = phoneStateSink
    override val phoneState: StateFlow<TvLinkPhoneState> = mutablePhoneState
    private val mutableTargets = MutableStateFlow<List<TvLinkPhoneTarget>>(emptyList())
    override val targets: StateFlow<List<TvLinkPhoneTarget>> = mutableTargets
    private val mutableIncoming = MutableSharedFlow<TvLinkPhoneSessionInbound>(extraBufferCapacity = 64)
    override val incoming: SharedFlow<TvLinkPhoneSessionInbound> = mutableIncoming

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val workMutex = Mutex()
    private val lock = Any()
    private var closed = false
    @Volatile
    private var lastPairFailure: TvLinkPairingFailure = TvLinkPairingFailure.OTHER
    private var foreground = false
    /** Keeps the link alive while backgrounded (set only during an active TV player session). */
    private var hold = false
    private val active: Boolean get() = foreground || hold
    private var notifyCount = 0
    private var targetPeerId: String? = null
    private var generation = 0L
    private var reconnectJob: Job? = null
    private var activeAttempt: AttemptHandle? = null
    private var liveSession: LiveSession? = null
    private var sessionSequence = 0L
    private val forgottenRegistration: AutoCloseable =
        state.addPeerForgottenListener { peerId -> onPeerForgotten(peerId) }

    override suspend fun issueQr(): TvLinkQrPayload? = null

    override suspend fun pairDetailed(invite: PairingInvite): TvLinkPairingOutcome = withContext(ioDispatcher) {
        workMutex.withLock {
            lastPairFailure = TvLinkPairingFailure.OTHER
            val peer = pairLocked(invite)
            if (peer != null) TvLinkPairingOutcome.Success(peer)
            else TvLinkPairingOutcome.Failed(lastPairFailure)
        }
    }

    override suspend fun pair(invite: PairingInvite): String? = when (val outcome = pairDetailed(invite)) {
        is TvLinkPairingOutcome.Success -> outcome.peerId
        is TvLinkPairingOutcome.Failed -> null
    }

    private suspend fun pairLocked(invite: PairingInvite): String? {
        val scheduler: PhoneDeadlineScheduler = sessionSchedulerFactory?.invoke() ?: RealtimePhonePairingScheduler()
        var transferred = false
        var persistedPeerId: String? = null
        return try {
            val result = runInterruptible {
                pairBlocking(invite, scheduler, { transferred = true }, { persistedPeerId = it })
            }
            currentCoroutineContext().ensureActive()
            result
        } catch (cancellation: CancellationException) {
            persistedPeerId?.let { publishPersistedPeerUnavailable(it) }
            throw cancellation
        } catch (_: Exception) {
            persistedPeerId?.let { publishPersistedPeerUnavailable(it) }
            null
        } finally {
            if (!transferred) scheduler.close()
        }
    }

    override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean =
        performReconnect(peerId, endpoint, automatic = false, expectedGeneration = null)

    override suspend fun reconnectSaved(peerId: String): Boolean =
        performReconnect(peerId, null, automatic = false, expectedGeneration = null)

    override suspend fun connectManual(peerId: String, address: String): Boolean {
        val endpoint = DefaultManualEndpointParser.parse(address) ?: return false
        if (state.peer(peerId) == null) return false
        return reconnect(peerId, endpoint)
    }

    override suspend fun forgetPeer(peerId: String): Boolean = withContext(ioDispatcher) {
        val forgotten = state.forgetPeer(peerId)
        if (forgotten) onPeerForgotten(peerId)
        forgotten
    }

    override fun setForeground(foreground: Boolean) {
        var job: Job? = null
        var attempt: AttemptHandle? = null
        var session: LiveSession? = null
        val launchLoop: Boolean
        synchronized(lock) {
            if (closed) return
            if (foreground) {
                // Activation must not revoke a valid foreground pairing or reconnect attempt.
                this.foreground = true
                launchLoop = true
            } else if (hold) {
                // Active TV player + lockscreen service: keep the session across backgrounding.
                this.foreground = false
                launchLoop = false
            } else {
                // Actual backgrounding revokes the active connection attempt and session.
                this.foreground = false
                generation++
                job = reconnectJob.also { reconnectJob = null }
                attempt = activeAttempt.also { activeAttempt = null }
                session = liveSession.also { liveSession = null }
                if (session != null) publishTargetLocked(null)
                mutablePhoneState.value = TvLinkPhoneState(
                    TvLinkPhoneStatus.UNAVAILABLE,
                    targetPeerId,
                    null,
                )
                launchLoop = false
            }
        }
        job?.cancel()
        attempt?.close()
        session?.close()
        if (launchLoop) startForegroundLoopIfNeeded()
    }

    /** Hold the link while backgrounded; releasing while backgrounded performs the old teardown. */
    internal fun setBackgroundHold(hold: Boolean) {
        var job: Job? = null
        var attempt: AttemptHandle? = null
        var session: LiveSession? = null
        var launchLoop = false
        synchronized(lock) {
            if (closed || this.hold == hold) return
            this.hold = hold
            if (hold) {
                launchLoop = true
            } else if (!foreground) {
                generation++
                job = reconnectJob.also { reconnectJob = null }
                attempt = activeAttempt.also { activeAttempt = null }
                session = liveSession.also { liveSession = null }
                if (session != null) publishTargetLocked(null)
                mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, targetPeerId, null)
            }
        }
        job?.cancel()
        attempt?.close()
        session?.close()
        if (launchLoop) startForegroundLoopIfNeeded()
    }

    /**
     * Network changed. With [replaceLive] (the default network is a different one) the live socket
     * is stale: drop it and reconnect at once. Otherwise only skip the retry wait when not connected.
     */
    internal fun onNetworkChanged(replaceLive: Boolean) {
        var job: Job? = null
        var attempt: AttemptHandle? = null
        var session: LiveSession? = null
        synchronized(lock) {
            if (closed || !active) return
            if (activeAttempt?.isPairing == true) return
            if (replaceLive) {
                generation++
                attempt = activeAttempt.also { activeAttempt = null }
                session = liveSession.also { liveSession = null }
                if (session != null) {
                    publishTargetLocked(null)
                    mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, targetPeerId, null)
                }
            } else if (liveSession != null || activeAttempt != null) {
                return
            }
            job = reconnectJob.also { reconnectJob = null }
        }
        job?.cancel()
        attempt?.close()
        session?.close()
        startForegroundLoopIfNeeded()
    }

    override fun setPairedPeerCount(count: Int) {
        var job: Job? = null
        var attempt: AttemptHandle? = null
        var session: LiveSession? = null
        val launchLoop: Boolean
        synchronized(lock) {
            notifyCount = count
            if (count > 0) {
                launchLoop = active
            } else {
                val pairingActive = activeAttempt?.isPairing == true
                targetPeerId = null
                job = reconnectJob.also { reconnectJob = null }
                session = liveSession.also { liveSession = null }
                if (session != null) publishTargetLocked(null)
                if (!pairingActive) {
                    generation++
                    attempt = activeAttempt.also { activeAttempt = null }
                }
                mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, null, null)
                launchLoop = false
            }
        }
        job?.cancel()
        attempt?.close()
        session?.close()
        if (launchLoop) startForegroundLoopIfNeeded()
    }

    internal fun onPeerForgotten(peerId: String) {
        var job: Job? = null
        var attempt: AttemptHandle? = null
        var session: LiveSession? = null
        val relevant: Boolean
        synchronized(lock) {
            relevant = targetPeerId == peerId || liveSession?.peerId == peerId ||
                activeAttempt != null && targetPeerId == peerId
            if (!relevant) return
            if (targetPeerId == peerId) targetPeerId = null
            generation++
            job = reconnectJob.also { reconnectJob = null }
            attempt = activeAttempt.also { activeAttempt = null }
            session = liveSession?.takeIf { it.peerId == peerId }?.also { liveSession = null }
            if (session != null) publishTargetLocked(null)
            mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, null, null)
        }
        job?.cancel()
        attempt?.close()
        session?.close()
    }

    override fun close() {
        var job: Job? = null
        var attempt: AttemptHandle? = null
        var session: LiveSession? = null
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            job = reconnectJob.also { reconnectJob = null }
            attempt = activeAttempt.also { activeAttempt = null }
            session = liveSession.also { liveSession = null }
            if (session != null) publishTargetLocked(null)
            mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, null, null)
        }
        job?.cancel()
        attempt?.close()
        session?.close()
        closeQuietly(forgottenRegistration)
        scope.cancel()
    }

    override suspend fun sendHandoff(
        handoff: Handoff,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        sendHandoffBlocking(handoff, expectedSessionToken, expectedSessionGeneration)
    }

    override suspend fun sendOffer(
        offer: ProfileBindingOffer,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        sendOfferBlocking(offer, expectedSessionToken, expectedSessionGeneration)
    }

    override suspend fun sendQuote(
        quote: ProfileBindingQuote,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        sendQuoteBlocking(quote, expectedSessionToken, expectedSessionGeneration)
    }

    override suspend fun sendDecision(
        decision: ProfileBindingDecision,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        sendDecisionBlocking(decision, expectedSessionToken, expectedSessionGeneration)
    }

    override suspend fun sendStatus(
        status: HandoffStatus,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        sendStatusBlocking(status, expectedSessionToken, expectedSessionGeneration)
    }

    internal fun sendHandoffBlocking(
        handoff: Handoff,
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = sendEnvelopeBlocking(expectedPeerId, expectedLocalDeviceId, expectedSessionToken, expectedSessionGeneration) { sequence ->
        WireCodec.handoffEnvelope(handoff, sequence)
    }

    // Gateway convenience overloads use the current target snapshot, still atomically verified.
    internal fun sendHandoffBlocking(handoff: Handoff, token: String, generation: Long): Boolean {
        val target = targets.value.firstOrNull() ?: return false
        val localId = localDeviceId() ?: return false
        return sendHandoffBlocking(handoff, target.peerId, localId, token, generation)
    }

    internal fun sendOfferBlocking(
        offer: ProfileBindingOffer,
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = sendEnvelopeBlocking(expectedPeerId, expectedLocalDeviceId, expectedSessionToken, expectedSessionGeneration) { sequence ->
        WireCodec.profileBindingOfferEnvelope(offer, sequence)
    }

    internal fun sendOfferBlocking(offer: ProfileBindingOffer, token: String, generation: Long): Boolean {
        val target = targets.value.firstOrNull() ?: return false
        val localId = localDeviceId() ?: return false
        return sendOfferBlocking(offer, target.peerId, localId, token, generation)
    }

    internal fun sendQuoteBlocking(
        quote: ProfileBindingQuote,
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = sendEnvelopeBlocking(expectedPeerId, expectedLocalDeviceId, expectedSessionToken, expectedSessionGeneration) { sequence ->
        WireCodec.profileBindingQuoteEnvelope(quote, sequence)
    }

    internal fun sendQuoteBlocking(quote: ProfileBindingQuote, token: String, generation: Long): Boolean {
        val target = targets.value.firstOrNull() ?: return false
        val localId = localDeviceId() ?: return false
        return sendQuoteBlocking(quote, target.peerId, localId, token, generation)
    }

    internal fun sendDecisionBlocking(
        decision: ProfileBindingDecision,
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = sendEnvelopeBlocking(expectedPeerId, expectedLocalDeviceId, expectedSessionToken, expectedSessionGeneration) { sequence ->
        WireCodec.profileBindingDecisionEnvelope(decision, sequence)
    }

    internal fun sendDecisionBlocking(decision: ProfileBindingDecision, token: String, generation: Long): Boolean {
        val target = targets.value.firstOrNull() ?: return false
        val localId = localDeviceId() ?: return false
        return sendDecisionBlocking(decision, target.peerId, localId, token, generation)
    }

    internal fun sendStatusBlocking(
        status: HandoffStatus,
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = sendEnvelopeBlocking(expectedPeerId, expectedLocalDeviceId, expectedSessionToken, expectedSessionGeneration) { sequence ->
        WireCodec.handoffStatusEnvelope(status, sequence)
    }

    override suspend fun sendPlayerCommand(
        command: PlayerCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        val localId = localDeviceId() ?: return@withContext false
        sendPlayerCommandBlocking(
            command,
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        )
    }

    internal fun sendPlayerCommandBlocking(
        command: PlayerCommand,
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = sendEnvelopeBlocking(
        expectedPeerId,
        expectedLocalDeviceId,
        expectedSessionToken,
        expectedSessionGeneration,
    ) { sequence ->
        WireCodec.playerCommandEnvelope(command, sequence)
    }

    override suspend fun sendPlayerOptionCommand(
        command: PlayerOptionCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        val localId = localDeviceId() ?: return@withContext false
        sendEnvelopeBlocking(
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        ) { sequence ->
            WireCodec.playerOptionCommandEnvelope(command, sequence)
        }
    }

    override suspend fun sendPlayerVolumeCommand(
        command: PlayerVolumeCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        val localId = localDeviceId() ?: return@withContext false
        sendEnvelopeBlocking(
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        ) { sequence ->
            WireCodec.playerVolumeCommandEnvelope(command, sequence)
        }
    }

    override suspend fun sendPlayerEpisodeCommand(
        command: PlayerEpisodeCommand,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        val localId = localDeviceId() ?: return@withContext false
        sendEnvelopeBlocking(
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        ) { sequence ->
            WireCodec.playerEpisodeCommandEnvelope(command, sequence)
        }
    }

    /** Remote keys/text for the exact live session; dropped (never queued) when it is not current. */
    internal suspend fun sendRemote(
        payload: Any,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        val localId = localDeviceId() ?: return@withContext false
        sendEnvelopeBlocking(
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        ) { sequence ->
            when (payload) {
                is com.lagradost.cloudstream3.lanlink.wire.RemoteKey -> WireCodec.remoteKeyEnvelope(payload, sequence)
                is com.lagradost.cloudstream3.lanlink.wire.RemoteText -> WireCodec.remoteTextEnvelope(payload, sequence)
                is com.lagradost.cloudstream3.lanlink.wire.RemoteSubmit -> WireCodec.remoteSubmitEnvelope(payload, sequence)
                else -> throw IllegalArgumentException("unsupported remote payload")
            }
        }
    }

    /** Every TV -> phone payload of a live session (remote status included), for the remote screen. */
    @Volatile
    internal var remoteInboundListener: ((TvLinkPhoneTarget, Any) -> Unit)? = null

    override suspend fun sendContinueWatchingResult(
        result: ContinueWatchingResult,
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
    ): Boolean = withContext(ioDispatcher) {
        val localId = localDeviceId() ?: return@withContext false
        sendEnvelopeBlocking(
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        ) { sequence ->
            WireCodec.continueWatchingResultEnvelope(result, sequence)
        }
    }

    internal fun sendStatusBlocking(status: HandoffStatus, token: String, generation: Long): Boolean {
        val target = targets.value.firstOrNull() ?: return false
        val localId = localDeviceId() ?: return false
        return sendStatusBlocking(status, target.peerId, localId, token, generation)
    }

    override fun disconnect() {
        setForeground(false)
    }

    private fun localDeviceId(): String? = try {
        val keyId = state.localKeyId()
        try {
            keyId.joinToString("") { byte -> "%02x".format(byte) }
        } finally {
            keyId.fill(0)
        }
    } catch (_: Throwable) {
        null
    }

    private fun sendEnvelopeBlocking(
        expectedPeerId: String,
        expectedLocalDeviceId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
        build: (Long) -> WireEnvelope,
    ): Boolean {
        val session = synchronized(lock) {
            val current = liveSession ?: return false
            val localId = localDeviceId()
            if (current.peerId != expectedPeerId ||
                localId != expectedLocalDeviceId ||
                current.sessionToken != expectedSessionToken ||
                current.sessionGeneration != expectedSessionGeneration
            ) {
                return false
            }
            current
        }
        return session.sendEnvelope(build)
    }

    internal fun sendProgressPayloadBlocking(
        expectedPeerId: String,
        expectedSessionToken: String,
        expectedSessionGeneration: Long,
        payload: Any,
    ): Boolean {
        val localId = localDeviceId() ?: return false
        return sendEnvelopeBlocking(
            expectedPeerId,
            localId,
            expectedSessionToken,
            expectedSessionGeneration,
        ) { sequence ->
            when (payload) {
                is com.lagradost.cloudstream3.lanlink.wire.ProgressClock ->
                    WireCodec.progressClockEnvelope(payload, sequence)
                is com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage ->
                    WireCodec.progressSummaryPageEnvelope(payload, sequence)
                is com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage ->
                    WireCodec.progressRequestPageEnvelope(payload, sequence)
                is com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage ->
                    WireCodec.progressEntryPageEnvelope(payload, sequence)
                else -> throw IllegalArgumentException("not progress")
            }
        }
    }

    private fun publishTargetLocked(session: LiveSession?) {
        mutableTargets.value = if (session == null) {
            emptyList()
        } else {
            listOf(
                TvLinkPhoneTarget(
                    peerId = session.peerId,
                    displayName = state.peer(session.peerId)?.name,
                    sessionToken = session.sessionToken,
                    sessionGeneration = session.sessionGeneration,
                ),
            )
        }
    }

    private fun pairBlocking(
        invite: PairingInvite,
        scheduler: PhoneDeadlineScheduler,
        onSchedulerTransferred: () -> Unit,
        onTrustPersisted: (String) -> Unit,
    ): String? {
        fun fail(stageName: String, code: String, failure: TvLinkPairingFailure = TvLinkPairingFailure.OTHER): String? {
            lastPairFailure = failure
            TvLinkPairingLog.phone(stageName, code)
            return null
        }
        val numericEndpoint = validateNumericEndpoint(ManualEndpoint(invite.host, invite.port))
            ?: return fail("endpoint", "invalid")
        val handle = AttemptHandle(synchronized(lock) { generation }, isPairing = true)
        if (!registerAttempt(handle)) return fail("connect", "cancelled")
        var stage = "connect"
        var socket: TvLinkSocket? = null
        var exchange: PhonePairingExchange? = null
        var transport: NoiseTransport? = null
        var receiverThread: Thread? = null
        var keepLive = false
        try {
            stage = "connect"
            val address = InetAddress.getByName(numericEndpoint.host)
            val connected = connectTvLinkSocket(address, numericEndpoint.port, scheduler, socketFactory = {
                Socket().also { raw ->
                    if (!handle.attachRaw(raw)) throw IOException("TV Link pairing cancelled")
                }
            })
            socket = connected
            if (!handle.attachSocket(connected)) return fail("connect", "cancelled")

            val reader = Thread({
                try {
                    connected.runReceiver()
                } catch (_: Exception) {
                    closeQuietly(connected)
                }
            }, "tvlink-phone-pair-receiver").apply {
                isDaemon = true
                start()
            }
            receiverThread = reader

            stage = "first_send"
            val pairingExchange = createPhoneExchange(invite)
            exchange = pairingExchange
            connected.send(pairingExchange.firstMessage())

            stage = "no_response"
            val response = connected.take() ?: return fail("no_response", "eof")
            stage = "handshake"
            val step = pairingExchange.finish(response)
            transport = step.transport

            stage = "ack"
            connected.send(step.finalMessage)
            val acknowledgementFrame = connected.take() ?: return fail("ack", "no_response")
            stage = "hello_invalid"
            val hello = decodeHelloAcknowledgement(step.transport.readMessage(acknowledgementFrame))
                ?: return fail("hello_invalid", "decode")
            if (!isValidHello(hello)) return fail("hello_invalid", "invalid")

            stage = "key_mismatch"
            if (!matchesInviteKeyId(step.tvStaticKey, invite)) return fail("key_mismatch", "mismatch")
            stage = "generation_changed"
            if (!stillValid(handle, null)) return fail("generation_changed", "stale")
            connected.completeHandshake()
            if (Thread.currentThread().isInterrupted) return fail("generation_changed", "interrupted")

            val endpoint = numericEndpoint
            val peer = TvLinkPeer(
                deviceId = hello.deviceId,
                name = hello.name,
                staticPublicKey = step.tvStaticKey.copyOf(),
                endpoint = endpointOf(endpoint.host, endpoint.port),
                grants = TvLinkPeer.DEFAULT_GRANTS,
            )
            stage = "trust_rejected"
            val accepted = try {
                state.trustPairingPeerIfCompatible(peer)
            } catch (_: IOException) {
                lastPairFailure = TvLinkPairingFailure.OTHER
                TvLinkPairingLog.phone("trust_rejected", "io")
                false
            }
            if (!accepted) return fail("trust_rejected", "rejected")
            onTrustPersisted(peer.deviceId)
            publishPersistedPeerAvailableId(peer.deviceId, handle.generation)
            stage = "generation_changed"
            if (Thread.currentThread().isInterrupted) {
                lastPairFailure = TvLinkPairingFailure.OTHER
                TvLinkPairingLog.phone("generation_changed", "interrupted")
                publishPersistedPeerUnavailable(peer.deviceId)
                return if (trustStillPersisted(peer)) peer.deviceId else null
            }
            if (!stillValid(handle, peer.deviceId, peer.staticPublicKey)) {
                lastPairFailure = TvLinkPairingFailure.OTHER
                TvLinkPairingLog.phone("generation_changed", "stale")
                publishPersistedPeerUnavailable(peer.deviceId)
                return if (trustStillPersisted(peer)) peer.deviceId else null
            }
            val session = createLiveSession(
                peer.deviceId,
                endpoint,
                connected,
                step.transport,
                reader,
                scheduler,
                handle,
                handle.generation,
            )
            if (session == null) {
                lastPairFailure = TvLinkPairingFailure.OTHER
                TvLinkPairingLog.phone("generation_changed", "session_failed")
                publishPersistedPeerUnavailable(peer.deviceId)
                return if (trustStillPersisted(peer)) peer.deviceId else null
            }
            session.sendDisplayName(localDeviceName())
            onSchedulerTransferred()
            keepLive = true
            return session.peerId
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: NoiseException) {
            return fail(stage, error.javaClass.simpleName, if (stage == "connect" || stage == "first_send") TvLinkPairingFailure.CANNOT_REACH else TvLinkPairingFailure.OTHER)
        } catch (error: WireFormatException) {
            return fail(stage, error.javaClass.simpleName, if (stage == "connect" || stage == "first_send") TvLinkPairingFailure.CANNOT_REACH else TvLinkPairingFailure.OTHER)
        } catch (error: IOException) {
            return fail(stage, error.javaClass.simpleName, if (stage == "connect" || stage == "first_send") TvLinkPairingFailure.CANNOT_REACH else TvLinkPairingFailure.OTHER)
        } catch (error: IllegalArgumentException) {
            return fail(stage, error.javaClass.simpleName, if (stage == "connect" || stage == "first_send") TvLinkPairingFailure.CANNOT_REACH else TvLinkPairingFailure.OTHER)
        } catch (error: RuntimeException) {
            return fail(stage, error.javaClass.simpleName, if (stage == "connect" || stage == "first_send") TvLinkPairingFailure.CANNOT_REACH else TvLinkPairingFailure.OTHER)
        } finally {
            closeQuietly(exchange)
            if (!keepLive) {
                closeQuietly(transport)
                closeQuietly(socket)
                joinQuietly(receiverThread)
                handle.close()
                unregisterAttempt(handle)
            }
        }
    }

    private suspend fun performReconnect(
        peerId: String,
        primary: ManualEndpoint?,
        automatic: Boolean,
        expectedGeneration: Long?,
    ): Boolean = withContext(ioDispatcher) {
        workMutex.withLock {
            val peer = state.peer(peerId) ?: run {
                publishUnavailableIfCurrent(peerId, expectedGeneration)
                return@withLock false
            }
            val token: Long
            synchronized(lock) {
                if (closed) return@withLock false
                if (automatic) {
                    if (!active || (expectedGeneration != null && generation != expectedGeneration)) {
                        return@withLock false
                    }
                    if (targetPeerId != null && targetPeerId != peerId) return@withLock false
                    if (liveSession?.peerId == peerId) return@withLock true
                }
                targetPeerId = peerId
                token = generation
                mutablePhoneState.value = TvLinkPhoneState(
                    TvLinkPhoneStatus.CONNECTING,
                    peerId,
                    null,
                )
            }
            val cached = peer.endpoint?.let { DefaultManualEndpointParser.parse(it) }
            val candidates = LinkedHashSet<ManualEndpoint>()
            validateNumericEndpoint(primary)?.let { candidates += it }
            cached?.let(::validateNumericEndpoint)?.let { candidates += it }
            discoveryHints.orderedCandidates(cached)
                .mapNotNull(::validateNumericEndpoint)
                .forEach { candidates += it }
            var connected = false
            for (candidate in candidates) {
                if (!stillValid(token, peerId, peer.staticPublicKey)) break
                if (attemptSingle(peer, candidate, token)) {
                    connected = true
                    break
                }
            }
            if (!connected) publishUnavailableIfCurrent(peerId, token)
            connected
        }
    }

    private suspend fun attemptSingle(
        peer: TvLinkPeer,
        candidate: ManualEndpoint,
        token: Long,
    ): Boolean = try {
        runInterruptible { attemptSingleBlocking(peer, candidate, token) }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        false
    }

    private fun attemptSingleBlocking(
        peer: TvLinkPeer,
        candidate: ManualEndpoint,
        token: Long,
    ): Boolean {
        val endpoint = validateNumericEndpoint(candidate) ?: return false
        val handle = AttemptHandle(token, isPairing = false)
        if (!registerAttempt(handle)) return false
        var scheduler: PhoneDeadlineScheduler? = sessionSchedulerFactory?.invoke() ?: RealtimePhonePairingScheduler()
        var transferredScheduler = false
        var keepLive = false
        var socket: TvLinkSocket? = null
        var transport: NoiseTransport? = null
        var handshake: NoiseHandshake? = null
        var readerThread: Thread? = null
        try {
            val address = InetAddress.getByName(endpoint.host)
            val connected = connectTvLinkSocket(address, endpoint.port, scheduler!!, socketFactory = {
                Socket().also { raw ->
                    if (!handle.attachRaw(raw)) throw IOException("TV Link reconnect cancelled")
                }
            })
            socket = connected
            if (!handle.attachSocket(connected)) return false
            val reader = Thread({
                try {
                    connected.runReceiver()
                } catch (_: Exception) {
                    closeQuietly(connected)
                }
            }, "tvlink-phone-reconnect-receiver").apply {
                isDaemon = true
                start()
            }
            readerThread = reader

            val pinned = state.createPinnedReconnectHandshake(peer.staticPublicKey, RECONNECT_PROLOGUE)
                ?: return false
            handshake = pinned
            connected.send(pinned.writeMessage(ByteArray(0)))
            val response = connected.take() ?: return false
            if (pinned.readMessage(response).isNotEmpty()) return false
            pinned.requireRemoteStaticPublicKey(peer.staticPublicKey)
            val negotiated = pinned.toTransport()
            transport = negotiated

            val acknowledgementFrame = connected.take() ?: return false
            val hello = decodeHelloAcknowledgement(negotiated.readMessage(acknowledgementFrame))
                ?: return false
            if (!isValidHello(hello) || hello.deviceId != peer.deviceId) return false
            if (!stillValid(token, peer.deviceId, peer.staticPublicKey) || handle.isClosed()) {
                return false
            }
            connected.completeHandshake()
            if (Thread.currentThread().isInterrupted) return false
            if (!state.updatePeerEndpointIfPinned(
                    peer.deviceId,
                    peer.staticPublicKey,
                    endpointOf(endpoint.host, endpoint.port),
                )
            ) return false
            if (!stillValid(token, peer.deviceId, peer.staticPublicKey) || handle.isClosed()) {
                return false
            }
            val session = createLiveSession(
                peer.deviceId,
                endpoint,
                connected,
                negotiated,
                reader,
                scheduler,
                handle,
                token,
            ) ?: return false
            session.sendDisplayName(localDeviceName())
            transferredScheduler = true
            keepLive = true
            return true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: NoiseException) {
            return false
        } catch (_: WireFormatException) {
            return false
        } catch (_: IOException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            closeQuietly(handshake)
            if (!keepLive) {
                closeQuietly(transport)
                closeQuietly(socket)
                joinQuietly(readerThread)
                if (!transferredScheduler) scheduler?.close()
                handle.close()
                unregisterAttempt(handle)
            }
        }
    }

    private fun createLiveSession(
        peerId: String,
        endpoint: ManualEndpoint,
        socket: TvLinkSocket,
        transport: NoiseTransport,
        readerThread: Thread,
        scheduler: PhoneDeadlineScheduler,
        handle: AttemptHandle,
        token: Long,
    ): LiveSession? {
        val sessionGeneration = synchronized(lock) { ++sessionSequence }
        val session = LiveSession(
            peerId,
            endpoint,
            socket,
            transport,
            readerThread,
            scheduler,
            "session-${sessionGeneration}-${UUID.randomUUID()}",
            sessionGeneration,
        )
        var previous: LiveSession? = null
        synchronized(lock) {
            if (closed || generation != token || activeAttempt !== handle) return null
            if (state.peer(peerId) == null) return null
            handle.detach()
            activeAttempt = null
            previous = liveSession
            liveSession = session
            targetPeerId = peerId
            mutablePhoneState.value = TvLinkPhoneState(
                TvLinkPhoneStatus.READY,
                peerId,
                endpoint,
            )
            publishTargetLocked(session)
        }
        previous?.close()
        session.startMonitor()
        try {
            progressSyncHook?.onProgressSessionOpened(peerId, session.sessionToken, session.sessionGeneration)
        } catch (_: Throwable) {
        }
        return session
    }

    private fun startForegroundLoopIfNeeded() {
        val job: Job
        val loopGeneration: Long
        val peerId: String
        synchronized(lock) {
            if (closed || !active) return
            val selected = targetPeerId ?: state.peers().firstOrNull()?.deviceId
            if (selected == null || state.peer(selected) == null) {
                targetPeerId = null
                mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, null, null)
                return
            }
            targetPeerId = selected
            if (liveSession?.peerId == selected) return
            if (reconnectJob?.isActive == true) return
            loopGeneration = generation
            peerId = selected
            if (mutablePhoneState.value.peerId != selected) {
                mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, selected, null)
            }
            job = scope.launch(start = CoroutineStart.LAZY) {
                runForegroundLoop(loopGeneration, peerId)
            }
            reconnectJob = job
        }
        job.start()
    }

    private suspend fun runForegroundLoop(loopGeneration: Long, peerId: String) {
        var attemptIndex = 0
        while (currentCoroutineContext().isActive) {
            val shouldRun = synchronized(lock) {
                !closed && active && generation == loopGeneration && targetPeerId == peerId &&
                    liveSession?.peerId != peerId && state.peer(peerId) != null
            }
            if (!shouldRun) return
            val connected = performReconnect(peerId, null, automatic = true, expectedGeneration = loopGeneration)
            if (connected) return
            val stillRunning = synchronized(lock) {
                !closed && active && generation == loopGeneration && targetPeerId == peerId
            }
            if (!stillRunning) return
            val waitMillis = tvLinkRetryDelayMillis(attemptIndex++, initialRetryMillis, maxRetryMillis)
            delay(waitMillis)
        }
    }

    private fun onSessionEnded(session: LiveSession) {
        var restart = false
        synchronized(lock) {
            if (closed || liveSession !== session) return
            liveSession = null
            publishTargetLocked(null)
            val peerId = targetPeerId
            if (peerId != null && state.peer(peerId) != null) {
                mutablePhoneState.value = TvLinkPhoneState(
                    TvLinkPhoneStatus.UNAVAILABLE,
                    peerId,
                    null,
                )
            } else {
                mutablePhoneState.value = TvLinkPhoneState(TvLinkPhoneStatus.UNAVAILABLE, null, null)
            }
            restart = active && peerId != null && state.peer(peerId) != null
        }
        if (restart) startForegroundLoopIfNeeded()
    }

    private fun registerAttempt(handle: AttemptHandle): Boolean = synchronized(lock) {
        if (closed) return false
        activeAttempt = handle
        true
    }

    private fun unregisterAttempt(handle: AttemptHandle) {
        synchronized(lock) {
            if (activeAttempt === handle) activeAttempt = null
        }
    }

    private fun trustStillPersisted(peer: TvLinkPeer): Boolean {
        val persisted = state.peer(peer.deviceId) ?: return false
        return MessageDigest.isEqual(persisted.staticPublicKey, peer.staticPublicKey)
    }

    private fun stillValid(
        token: Long,
        peerId: String?,
        staticKey: ByteArray? = null,
    ): Boolean {
        val generationValid = synchronized(lock) { !closed && generation == token }
        if (!generationValid) return false
        if (peerId == null) return true
        val peer = state.peer(peerId) ?: return false
        return staticKey == null || MessageDigest.isEqual(peer.staticPublicKey, staticKey)
    }

    private fun stillValid(handle: AttemptHandle, peerId: String?, staticKey: ByteArray? = null): Boolean =
        !handle.isClosed() && stillValid(handle.generation, peerId, staticKey)

    private fun publishUnavailableIfCurrent(peerId: String, token: Long?) {
        synchronized(lock) {
            if (closed) return
            if (token != null && generation != token) return
            if (targetPeerId != peerId && targetPeerId != null) return
            mutablePhoneState.value = TvLinkPhoneState(
                TvLinkPhoneStatus.UNAVAILABLE,
                if (state.peer(peerId) != null) peerId else null,
                null,
            )
        }
    }

    private fun publishPersistedPeerUnavailable(peerId: String) {
        var oldSession: LiveSession? = null
        synchronized(lock) {
            if (closed) return
            targetPeerId = peerId
            if (liveSession?.peerId == peerId) {
                oldSession = liveSession
                liveSession = null
                publishTargetLocked(null)
            }
            mutablePhoneState.value = TvLinkPhoneState(
                TvLinkPhoneStatus.UNAVAILABLE,
                peerId,
                null,
            )
        }
        oldSession?.close()
    }

    private fun publishPersistedPeerAvailableId(peerId: String, token: Long) {
        synchronized(lock) {
            if (closed || generation != token) return
            targetPeerId = peerId
            if (mutablePhoneState.value.status == TvLinkPhoneStatus.READY) return
            mutablePhoneState.value = TvLinkPhoneState(
                TvLinkPhoneStatus.UNAVAILABLE,
                peerId,
                null,
            )
        }
    }

    private fun validateNumericEndpoint(endpoint: ManualEndpoint?): ManualEndpoint? {
        if (endpoint == null) return null
        if (endpoint.port !in 1..65535) return null
        val text = endpointOf(endpoint.host, endpoint.port)
        val parsed = DefaultManualEndpointParser.parse(text) ?: return null
        if (parsed.port != endpoint.port) return null
        return parsed
    }

    private fun isValidHello(hello: Hello): Boolean =
        hello.deviceId.isNotBlank() &&
            hello.name.isNotBlank() &&
            hello.appVersion.isNotBlank() &&
            hello.proto == WireCodec.SUPPORTED_PROTOCOL_MAJOR

    private fun createPhoneExchange(invite: PairingInvite): PhonePairingExchange {
        val secret = invite.secret
        val keyId = invite.keyId
        try {
            val source = PairingHandshakeSource { role, preSharedKey ->
                noise.createHandshake(PAIRING_PROTOCOL, role, PAIRING_PROLOGUE, listOf(preSharedKey))
            }
            return DefaultPhonePairingExchange(source, secret, keyId)
        } finally {
            secret.fill(0)
            keyId.fill(0)
        }
    }

    private fun decodeHelloAcknowledgement(plaintext: ByteArray): Hello? {
        val encoded = String(plaintext, Charsets.UTF_8)
        return when (val message = WireCodec.decode(encoded)) {
            is WireMessage.Known -> message.payload as? Hello
            else -> null
        }
    }

    private fun matchesInviteKeyId(staticKey: ByteArray, invite: PairingInvite): Boolean {
        val expected = invite.keyId
        val digest = try {
            MessageDigest.getInstance("SHA-256").digest(staticKey)
        } catch (_: Exception) {
            expected.fill(0)
            return false
        }
        return try {
            staticKey.size == 32 &&
                expected.size == KEY_ID_SIZE &&
                MessageDigest.isEqual(expected, digest.copyOf(KEY_ID_SIZE))
        } finally {
            expected.fill(0)
            digest.fill(0)
        }
    }

    private fun endpointOf(host: String, port: Int): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private inner class AttemptHandle(
        val generation: Long,
        val isPairing: Boolean = false,
    ) : AutoCloseable {
        private val handleLock = Any()
        private var closedHandle = false
        private var transferred = false
        private var rawSocket: Socket? = null
        private var linkSocket: TvLinkSocket? = null

        fun attachRaw(socket: Socket): Boolean {
            val accepted = synchronized(handleLock) {
                if (closedHandle || transferred) {
                    false
                } else {
                    rawSocket = socket
                    true
                }
            }
            if (!accepted) closeQuietly(socket)
            return accepted
        }

        fun attachSocket(socket: TvLinkSocket): Boolean {
            val accepted = synchronized(handleLock) {
                if (closedHandle || transferred) {
                    false
                } else {
                    linkSocket = socket
                    true
                }
            }
            if (!accepted) closeQuietly(socket)
            return accepted
        }

        fun isClosed(): Boolean = synchronized(handleLock) { closedHandle }

        fun detach() {
            synchronized(handleLock) {
                transferred = true
                rawSocket = null
                linkSocket = null
            }
        }

        override fun close() {
            val raw: Socket?
            val link: TvLinkSocket?
            synchronized(handleLock) {
                closedHandle = true
                if (transferred) return
                raw = rawSocket
                link = linkSocket
                rawSocket = null
                linkSocket = null
            }
            closeQuietly(link)
            closeQuietly(raw)
        }
    }

    private inner class LiveSession(
        val peerId: String,
        val endpoint: ManualEndpoint,
        private val socket: TvLinkSocket,
        private val transport: NoiseTransport,
        private val readerThread: Thread,
        private val scheduler: PhoneDeadlineScheduler,
        val sessionToken: String,
        val sessionGeneration: Long,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val resourcesClosed = AtomicBoolean(false)
        private val transportLock = Any()
        private val monitorLock = Any()
        private val closer = TvLinkSessionCloser(
            lock = transportLock,
            closeSocket = { closeQuietly(socket) },
            closeTransport = { closeQuietly(transport) },
        )
        private val outbox = TvLinkEnvelopeOutbox(
            lock = transportLock,
            isClosed = { closed.get() },
            write = { bytes ->
                val ciphertext = transport.writeMessage(bytes)
                socket.send(ciphertext)
                true
            },
            onFatalWriteError = { failFatalSession() },
        )

        private fun failFatalSession() {
            val alreadyClosed = closed.get()
            close()
            if (!alreadyClosed) onSessionEnded(this)
        }
        private var monitorThread: Thread? = null
        private val keepAlive: TvLinkSessionKeepAlive? = if (sessionKeepAliveEnabled) {
            TvLinkSessionKeepAlive(scheduler) {
                sendEnvelope { sequence -> WireCodec.keepAliveEnvelope(sequence) }
            }
        } else {
            null
        }

        fun sendDisplayName(rawName: String) {
            sendEnvelope { sequence ->
                WireCodec.displayNameEnvelope(
                    DisplayName(TvLinkDeviceName.clean(rawName)),
                    sequence,
                )
            }
        }

        fun sendEnvelope(build: (Long) -> WireEnvelope): Boolean = outbox.send(build)

        fun startMonitor() {
            synchronized(monitorLock) {
                if (closed.get() || monitorThread != null) return
                keepAlive?.start()
                val thread = Thread(::runMonitor, "tvlink-phone-session-monitor").apply {
                    isDaemon = true
                }
                monitorThread = thread
                thread.start()
            }
        }

        private fun runMonitor() {
            try {
                while (!closed.get()) {
                    val frame = socket.take() ?: break
                    val plaintext = synchronized(transportLock) {
                        if (closed.get()) {
                            null
                        } else {
                            try {
                                transport.readMessage(frame)
                            } catch (error: Throwable) {
                                TvLinkFailureLog.log("phone-session-read", error)
                                null
                            }
                        }
                    } ?: break
                    val message = try {
                        WireCodec.decode(String(plaintext, Charsets.UTF_8))
                    } catch (error: Throwable) {
                        TvLinkFailureLog.log("phone-session-decode", error)
                        break
                    }
                    when (message) {
                        is WireMessage.Known -> {
                            val payload = message.payload
                            if (payload is Bye) break
                            deliverInbound(payload)
                        }
                        is WireMessage.VersionMismatch -> break
                        WireMessage.Ignore -> Unit
                    }
                }
            } finally {
                val wasClosed = closed.getAndSet(true)
                closeResources()
                joinQuietly(readerThread)
                if (!wasClosed) onSessionEnded(this)
            }
        }

        private fun deliverInbound(payload: Any) {
            remoteInboundListener?.invoke(
                TvLinkPhoneTarget(
                    peerId = peerId,
                    displayName = state.peer(peerId)?.name,
                    sessionToken = sessionToken,
                    sessionGeneration = sessionGeneration,
                ),
                payload,
            )
            if (payload is com.lagradost.cloudstream3.lanlink.wire.RemoteStatus) return
            if (payload is com.lagradost.cloudstream3.lanlink.wire.ProgressClock ||
                payload is com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage ||
                payload is com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage ||
                payload is com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage
            ) {
                try {
                    progressSyncHook?.onProgressPayload(peerId, sessionToken, sessionGeneration, payload)
                } catch (_: Throwable) {
                }
                return
            }
            val inbound = when (payload) {
                is HandoffStatus -> TvLinkPhoneInbound.Status(payload)
                is ProfileBindingQuote -> TvLinkPhoneInbound.Quote(payload)
                is ProfileBindingDecision -> TvLinkPhoneInbound.Decision(payload)
                is ProfileBindingOffer -> TvLinkPhoneInbound.Offer(payload)
                is PlayerSnapshot -> TvLinkPhoneInbound.PlayerSnapshot(payload)
                is ContinueWatchingRequest -> TvLinkPhoneInbound.ContinueWatchingRequest(payload)
                is ContinueWatchingCancel -> TvLinkPhoneInbound.ContinueWatchingCancel(payload)
                else -> null
            } ?: return
            val target = TvLinkPhoneTarget(
                peerId = peerId,
                displayName = state.peer(peerId)?.name,
                sessionToken = sessionToken,
                sessionGeneration = sessionGeneration,
            )
            if (mutableIncoming.subscriptionCount.value == 0) {
                TvLinkFailureLog.log("phone-inbound-no-subscriber", IllegalStateException())
                close()
                onSessionEnded(this)
                return
            }
            if (!mutableIncoming.tryEmit(TvLinkPhoneSessionInbound(target, inbound))) {
                TvLinkFailureLog.log("phone-inbound-overflow", IllegalStateException())
                close()
                onSessionEnded(this)
            }
        }

        private fun closeResources() {
            if (!resourcesClosed.compareAndSet(false, true)) return
            // Every way a phone-side session ends (background, replace, forget, link loss) lands here once.
            try {
                progressSyncHook?.onProgressSessionClosed(peerId, sessionToken, sessionGeneration)
            } catch (_: Throwable) {
            }
            keepAlive?.close()
            // Never wait for a writer: the socket first (aborts a blocked write), the transport on a worker.
            closer.release()
            scheduler.close()
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            closeResources()
            val monitor = synchronized(monitorLock) { monitorThread }
            val pending = listOfNotNull(monitor, readerThread)
                .filter { it !== Thread.currentThread() }
            if (pending.isEmpty()) return
            // Join off the lifecycle/main caller; the socket is already closed synchronously.
            Thread({
                pending.forEach(::joinQuietly)
            }, "tvlink-phone-session-cleanup").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun closeQuietly(exchange: PhonePairingExchange?) {
        try {
            exchange?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the pairing result is already fixed.
        }
    }

    private fun closeQuietly(transport: NoiseTransport?) {
        try {
            transport?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the session result is already fixed.
        }
    }

    private fun closeQuietly(handshake: NoiseHandshake?) {
        try {
            handshake?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the session result is already fixed.
        }
    }

    private fun closeQuietly(socket: TvLinkSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the session result is already fixed.
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the session result is already fixed.
        }
    }

    private fun closeQuietly(resource: AutoCloseable?) {
        try {
            resource?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the session result is already fixed.
        }
    }

    private fun joinQuietly(thread: Thread?) {
        if (thread == null || thread === Thread.currentThread()) return
        val interrupted = Thread.interrupted()
        try {
            thread.join(READER_JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (interrupted && !Thread.currentThread().isInterrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private companion object {
        const val KEY_ID_SIZE = 16
        const val PAIRING_PROTOCOL = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        val PAIRING_PROLOGUE = "TV Link pairing".encodeToByteArray()
        val RECONNECT_PROLOGUE = "TV Link reconnect".encodeToByteArray()
        const val READER_JOIN_TIMEOUT_MILLIS = 1_000L
    }
}

/** Bounded reconnect delay: 1s, 2s, 4s, 8s, 16s, 30s, 30s... by default. */
internal fun tvLinkRetryDelayMillis(
    attempt: Int,
    initialMillis: Long = 1_000L,
    maxMillis: Long = 30_000L,
): Long {
    val ceiling = maxMillis.coerceAtLeast(1L)
    var delay = initialMillis.coerceAtLeast(1L).coerceAtMost(ceiling)
    repeat(attempt.coerceAtLeast(0)) {
        delay = if (delay >= ceiling - delay) ceiling else delay * 2L
        if (delay > ceiling) delay = ceiling
    }
    return delay
}

/** Production factory for the later phone runtime and Settings wiring. */
internal fun productionTvLinkPairingActions(
    state: ObservedTvLinkState,
    noise: TvLinkReceiverNoise,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    discoveryHints: DiscoveryEndpointHints = discoveryEndpointHints(),
): TvLinkPairingActions = TvLinkPhoneRuntime(state, noise, ioDispatcher, discoveryHints)

/** Production factory exposing observable phone state and actions for the task 3 UI. */
internal fun productionTvLinkPhoneRuntime(
    state: ObservedTvLinkState,
    noise: TvLinkReceiverNoise,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    discoveryHints: DiscoveryEndpointHints = discoveryEndpointHints(),
    phoneStateSink: MutableStateFlow<TvLinkPhoneState> = MutableStateFlow(TvLinkPhoneState()),
    initialRetryMillis: Long = 1_000L,
    maxRetryMillis: Long = 30_000L,
    localDeviceName: () -> String = { TvLinkDeviceName.FALLBACK },
    sessionSchedulerFactory: (() -> PhoneDeadlineScheduler)? = null,
    sessionKeepAliveEnabled: Boolean = true,
    progressSyncHook: com.lagradost.cloudstream3.tvlink.progress.ProgressSyncPhoneHook? = null,
): TvLinkPhoneRuntime = TvLinkPhoneRuntime(
    state,
    noise,
    ioDispatcher,
    discoveryHints,
    phoneStateSink,
    initialRetryMillis,
    maxRetryMillis,
    localDeviceName,
    sessionSchedulerFactory,
    sessionKeepAliveEnabled,
    progressSyncHook,
)

private class RealtimePhonePairingScheduler : PhoneDeadlineScheduler {
    private val timer = Timer("tvlink-phone-deadlines", true)

    override fun nowNanos(): Long = System.nanoTime()

    override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm {
        val remaining = deadlineNanos - System.nanoTime()
        val delayMillis = ((remaining.coerceAtLeast(0L) + 999_999L) / 1_000_000L)
        val task = object : TimerTask() {
            override fun run() = action()
        }
        timer.schedule(task, delayMillis)
        return TransportAlarm { task.cancel() }
    }

    override fun close() {
        timer.cancel()
    }
}
