package com.lagradost.cloudstream3.tvlink

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Everything the controller needs from the runtime. Production wiring is [TvLinkRuntimeBackend]. */
internal interface TvLinkUiBackend : TvLinkPairingActions {
    suspend fun reconnectSaved(peerId: String): Boolean
    suspend fun forgetPeer(peerId: String): Boolean
    suspend fun loadPeers(): List<TvLinkUiPeer>

    /** Suspends, emitting each time persisted peers may have changed. Throws if the runtime failed. */
    suspend fun collectPeerChanges(onChange: () -> Unit)

    /** Suspends, emitting each authenticated TV pairing success. Throws if the runtime failed. */
    suspend fun collectPairingSuccess(onSuccess: (peerId: String, name: String) -> Unit)

    /** TV role only: emits current authenticated live peer ids; no-op default for fake/backends. */
    suspend fun collectConnectedPeers(onChange: (Set<String>) -> Unit) {
        kotlinx.coroutines.awaitCancellation()
    }

    /** Suspends, emitting live phone state. */
    suspend fun collectPhoneState(onState: (TvLinkPhoneStatus, String?) -> Unit)

    /** Invalidate the outstanding TV offer. Idempotent. */
    fun invalidateOffer()
}

internal const val TV_LINK_QR_TTL_MILLIS = 5L * 60L * 1000L

/** Holds scanner results until the owning screen is RESUMED; accepts one pending result. */
internal class ScanResultGate {
    private var pending: String? = null
    private var dropped = false

    fun onResult(uri: String, resumed: Boolean, deliver: (String) -> Unit): Boolean {
        if (dropped) return false
        if (resumed) {
            pending = null
            deliver(uri)
            return true
        }
        if (pending == null) pending = uri
        return false
    }

    fun flush(deliver: (String) -> Unit): Boolean {
        if (dropped) return false
        val uri = pending ?: return false
        pending = null
        deliver(uri)
        return true
    }

    fun drop() {
        pending = null
        dropped = true
    }
}

/**
 * Single-threaded (main) MVI loop: [dispatch] reduces synchronously, then runs the effect as a
 * cancellable coroutine whose result or failure re-enters as an event. Never blocks the caller.
 */
internal class TvLinkUiController(
    role: TvLinkUiRole,
    private val backend: TvLinkUiBackend,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val reducer: TvLinkUiReducer = DefaultTvLinkUiReducer,
    private val qrTtlMillis: Long = TV_LINK_QR_TTL_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val mutableState = MutableStateFlow(TvLinkUiState(role))
    val state: StateFlow<TvLinkUiState> = mutableState

    private var peerCollectorJob: Job? = null
    private var pairingJob: Job? = null
    private var connectionJob: Job? = null
    private var phoneStateJob: Job? = null
    private var qrJob: Job? = null
    private var expiryJob: Job? = null
    private var pairJob: Job? = null
    private var reconnectJob: Job? = null
    private var forgetJob: Job? = null

    /** Starts observing persisted peers and live phone state. Call once on the main thread. */
    fun start() {
        peerCollectorJob = scope.launch {
            try {
                refreshPeers()
                backend.collectPeerChanges { scope.launch { safely { refreshPeers() } } }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                dispatch(TvLinkUiEvent.RuntimeFailed)
            }
        }
        if (mutableState.value.role != TvLinkUiRole.PHONE) {
            pairingJob = scope.launch {
                try {
                    backend.collectPairingSuccess { peerId, name ->
                        dispatch(TvLinkUiEvent.PairingSucceeded(peerId, name))
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    dispatch(TvLinkUiEvent.RuntimeFailed)
                }
            }
            connectionJob = scope.launch {
                try {
                    backend.collectConnectedPeers { peerIds ->
                        dispatch(TvLinkUiEvent.ConnectedPeersChanged(peerIds))
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    dispatch(TvLinkUiEvent.RuntimeFailed)
                }
            }
            return
        }
        phoneStateJob = scope.launch {
            try {
                backend.collectPhoneState { status, peer ->
                    dispatch(TvLinkUiEvent.PhoneStateChanged(status, peer))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                dispatch(TvLinkUiEvent.RuntimeFailed)
            }
        }
    }

    fun dispatch(event: TvLinkUiEvent) {
        val update = reducer.reduce(mutableState.value, event)
        mutableState.value = update.state
        update.effect?.let(::run)
    }

    /** Cancels all work and invalidates the offer. */
    fun close() {
        peerCollectorJob?.cancel()
        pairingJob?.cancel()
        connectionJob?.cancel()
        phoneStateJob?.cancel()
        qrJob?.cancel()
        expiryJob?.cancel()
        pairJob?.cancel()
        reconnectJob?.cancel()
        forgetJob?.cancel()
        if (mutableState.value.role == TvLinkUiRole.TV) backend.invalidateOffer()
    }

    private suspend fun refreshPeers() {
        val peers = try {
            backend.loadPeers()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            dispatch(TvLinkUiEvent.RuntimeFailed)
            return
        }
        dispatch(TvLinkUiEvent.PeersLoaded(peers))
    }

    private inline fun safely(block: () -> Unit) {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
        }
    }

    private fun run(effect: TvLinkUiEffect) {
        when (effect) {
            is TvLinkUiEffect.RequestQr -> {
                qrJob?.cancel()
                expiryJob?.cancel()
                qrJob = scope.launch {
                    val event = guarded(TvLinkUiEvent.QrIssueFailed(effect.generation)) {
                        dispatchTvLinkEffect(effect, backend, ioDispatcher)
                    }
                    dispatch(event)
                    val current = mutableState.value
                    if (event is TvLinkUiEvent.QrIssued &&
                        current.role == TvLinkUiRole.TV &&
                        current.qrGeneration == effect.generation &&
                        current.qr != null
                    ) {
                        armExpiry(effect.generation)
                    }
                }
            }

            is TvLinkUiEffect.PairUri -> {
                pairJob?.cancel()
                pairJob = scope.launch {
                    val event = guarded(TvLinkUiEvent.PairingFinished(null)) {
                        dispatchTvLinkEffect(effect, backend, ioDispatcher, nowMillis = nowMillis)
                    }
                    dispatch(event)
                    refreshPeersQuietly()
                }
            }

            is TvLinkUiEffect.Reconnect -> {
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    val event = guarded(TvLinkUiEvent.ReconnectFinished(false)) {
                        dispatchTvLinkEffect(effect, backend, ioDispatcher)
                    }
                    dispatch(event)
                }
            }

            is TvLinkUiEffect.ReconnectSaved -> {
                reconnectJob?.cancel()
                reconnectJob = scope.launch {
                    val ready = try {
                        backend.reconnectSaved(effect.peerId)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Throwable) {
                        false
                    }
                    dispatch(TvLinkUiEvent.ReconnectFinished(ready))
                }
            }

            is TvLinkUiEffect.ForgetPeer -> {
                forgetJob?.cancel()
                forgetJob = scope.launch {
                    val ok = try {
                        backend.forgetPeer(effect.peerId)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Throwable) {
                        false
                    }
                    dispatch(TvLinkUiEvent.ForgetFinished(effect.peerId, ok))
                    refreshPeersQuietly()
                }
            }

            TvLinkUiEffect.InvalidateOffer -> {
                qrJob?.cancel()
                expiryJob?.cancel()
                backend.invalidateOffer()
            }
        }
    }

    private fun armExpiry(generation: Int) {
        expiryJob?.cancel()
        expiryJob = scope.launch {
            delay(qrTtlMillis)
            dispatch(TvLinkUiEvent.QrExpired(generation))
        }
    }

    private suspend fun refreshPeersQuietly() {
        if (mutableState.value.role != TvLinkUiRole.PHONE) return
        try {
            dispatch(TvLinkUiEvent.PeersLoaded(backend.loadPeers()))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
        }
    }

    /** Maps non-cancellation failures to [fallback]; cancellation propagates and emits nothing. */
    private suspend fun guarded(
        fallback: TvLinkUiEvent,
        block: suspend () -> TvLinkUiEvent?,
    ): TvLinkUiEvent = try {
        block() ?: fallback
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Throwable) {
        fallback
    }
}
