package com.lagradost.cloudstream3.tvlink

import android.os.Build
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.DefaultTvPairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import com.lagradost.cloudstream3.lanlink.pairing.PairingOffer
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.wire.Bye
import com.lagradost.cloudstream3.lanlink.wire.DisplayName
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.HashMap
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Timer
import java.util.UUID
import java.util.TimerTask
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Serializes live-session presence transitions per session: one connected event on first
 * session for a peer, one disconnected event when its last session closes, and none after that.
 * Mutations only enqueue under the mutation lock; publishPending invokes callbacks outside all
 * presence locks in strict queue order.
 */
internal class ReceiverPeerPresence(
    private val onConnected: (String) -> Unit,
    private val onDisconnected: (String) -> Unit,
) {
    private data class Event(val connected: Boolean, val peerId: String)

    private val lock = Any()
    private val sessions = IdentityHashMap<Any, String>()
    private val counts = HashMap<String, Int>()
    private val pending = java.util.ArrayDeque<Event>()
    private var draining = false

    fun register(session: Any, peerId: String) {
        synchronized(lock) {
            if (sessions.containsKey(session)) return
            sessions[session] = peerId
            val next = (counts[peerId] ?: 0) + 1
            counts[peerId] = next
            if (next == 1) pending.addLast(Event(connected = true, peerId = peerId))
        }
    }

    fun unregister(session: Any) {
        synchronized(lock) {
            val peerId = sessions.remove(session) ?: return
            val next = (counts[peerId] ?: 1) - 1
            if (next <= 0) {
                counts.remove(peerId)
                pending.addLast(Event(connected = false, peerId = peerId))
            } else {
                counts[peerId] = next
            }
        }
    }

    fun publishPending() {
        while (true) {
            synchronized(lock) {
                if (draining || pending.isEmpty()) return
                draining = true
            }
            try {
                while (true) {
                    val event = synchronized(lock) { pending.pollFirst() } ?: break
                    if (event.connected) onConnected(event.peerId) else onDisconnected(event.peerId)
                }
            } finally {
                val more = synchronized(lock) {
                    draining = false
                    pending.isNotEmpty()
                }
                if (!more) return
            }
        }
    }

    fun isRegistered(session: Any): Boolean = synchronized(lock) { sessions.containsKey(session) }
}

internal class TvLinkReceiverRuntime(
    private val state: ObservedTvLinkState,
    private val noise: TvLinkReceiverNoise,
    private val pairingWindow: PairingWindow,
    private val authorization: ReceiverLiveAuthorization,
    private val stopReceiver: () -> Unit,
    private val publishError: (IOException) -> Unit,
    private val listenerForTest: (() -> TvLinkReceiverListener)? = null,
    private val connectionListenerForTest: (((TvLinkSocket) -> Unit) -> TvLinkReceiverListener)? = null,
    private val dispatchAuthorizationForTest: (((String) -> Boolean) -> ReceiverDispatchAuthorization)? = null,
    private val sessionPort: ReceiverSessionPort? = null,
    sessionDeadlineScheduler: TransportDeadlineScheduler? = null,
    private val sessionKeepAliveEnabled: Boolean = true,
) : AutoCloseable {
    private val sessionScheduler: TransportDeadlineScheduler? = sessionDeadlineScheduler
    private val lock = Any()
    private var active = false
    private var acceptor: ExecutorService? = null
    private var workers: ExecutorService? = null
    private var alarms: Timer? = null
    private var listener: TvLinkReceiverListener? = null
    private var currentOffer: ByteArray? = null
    private var currentOfferExpiresAtMillis = 0L
    private var pairingScreenVisible = false
    private val transports = HashSet<NoiseTransport>()
    private val sockets = HashSet<TvLinkSocket>()
    private val dispatchGate: ReceiverDispatchAuthorization =
        dispatchAuthorizationForTest?.invoke(::isPinned) ?: receiverDispatchAuthorization(::isPinned)
    private var dispatchLiveAuthorization: Any? = null
    private var dispatchGateAuthorization: Any? = null
    private var sessionSequence = 0L
    private val liveSessions = IdentityHashMap<Any, LiveSession>()
    private val presence = ReceiverPeerPresence(
        onConnected = { state.onPeerConnected(it) },
        onDisconnected = { state.onPeerDisconnected(it) },
    )

    private val scheduler = object : TransportDeadlineScheduler {
        override fun nowNanos(): Long = System.nanoTime()

        override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm {
            val timer = synchronized(lock) { alarms }
                ?: throw IOException("TV Link receiver is closed")
            val remaining = (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
            val delayMillis = (remaining + 999_999L) / 1_000_000L
            val task = object : TimerTask() {
                override fun run() = action()
            }
            timer.schedule(task, delayMillis)
            return TransportAlarm { task.cancel() }
        }
    }

    fun setPairingScreenVisible(visible: Boolean) {
        val revoke = synchronized(lock) {
            pairingScreenVisible = visible
            if (!visible) {
                invalidateOfferLocked()
                true
            } else {
                false
            }
        }
        if (revoke) pairingWindow.close()
    }

    fun issuePairingOffer(): PairingOffer? {
        synchronized(lock) {
            if (!active || !pairingScreenVisible || authorization.current() == null) {
                invalidateOfferLocked()
                pairingWindow.close()
                return null
            }
        }
        val offer = pairingWindow.issue()
        val keep = synchronized(lock) {
            if (!active || !pairingScreenVisible || authorization.current() == null) {
                false
            } else {
                invalidateOfferLocked()
                currentOffer = offer.token
                currentOfferExpiresAtMillis = offer.expiresAtMillis
                true
            }
        }
        if (!keep) {
            pairingWindow.close()
            return null
        }
        return offer
    }

    fun issuePairingUri(): String? {
        val offer = issuePairingOffer() ?: return null
        val tokenBytes = offer.token
        val keyIdBytes = state.localKeyId()
        val hostValue = try {
            chooseLanAddress().hostAddress
        } catch (_: Exception) {
            null
        }
        val portValue = synchronized(lock) { listener?.localPort } ?: DEFAULT_PORT
        val hostAddressValue = hostValue?.takeIf { it.isNotBlank() }
        if (hostAddressValue == null || portValue !in 1..65535) {
            invalidateOffer()
            tokenBytes.fill(0)
            keyIdBytes.fill(0)
            return null
        }
        val hostAddress: String = hostAddressValue
        val invite = object : PairingInvite {
            override val host = hostAddress
            override val port = portValue
            override val keyId = keyIdBytes
            override val secret = tokenBytes
            override val expiresAtMillis = offer.expiresAtMillis
            override val name = Build.MODEL?.takeIf { it.isNotBlank() } ?: "TV"
            override fun close() {
                tokenBytes.fill(0)
                keyIdBytes.fill(0)
            }
        }
        return try {
            DefaultPairingUriCodec.encode(invite)
        } catch (_: Exception) {
            invalidateOffer()
            null
        } finally {
            invite.close()
        }
    }

    fun start() {
        synchronized(lock) {
            if (active) return
            active = true
            invalidateOfferLocked()
            pairingWindow.close()
            val nextAcceptor = Executors.newSingleThreadExecutor()
            val nextWorkers = Executors.newFixedThreadPool(WORKER_THREADS)
            acceptor = nextAcceptor
            workers = nextWorkers
            alarms = Timer("tvlink-receiver-deadlines", true)
            nextAcceptor.execute { runListener(nextAcceptor, nextWorkers) }
        }
    }

    private fun runListener(owner: ExecutorService, workerPool: ExecutorService) {
        val bound = try {
            connectionListenerForTest?.invoke(::handleConnection) ?: listenerForTest?.invoke() ?: bindTvLinkReceiverForService(
                chooseAddress = ::chooseLanAddress,
                port = DEFAULT_PORT,
                scheduler = scheduler,
                executor = workerPool,
                stopReceiver = stopReceiver,
                publishError = publishError,
                onConnection = ::handleConnection,
            )
        } catch (failure: Throwable) {
            if (synchronized(lock) { active && acceptor === owner }) {
                stopReceiver()
                val error = failure as? IOException
                    ?: IOException("TV Link receiver failed to bind", failure)
                publishError(error)
            }
            return
        }
        val run = synchronized(lock) {
            if (active && acceptor === owner) {
                listener = bound
                true
            } else {
                false
            }
        }
        if (!run) {
            bound.close()
            return
        }
        bound.runListener()
        val exitedCurrentListener = synchronized(lock) {
            active && acceptor === owner && listener === bound
        }
        if (exitedCurrentListener) stopReceiver()
    }

    private fun handleConnection(socket: TvLinkSocket) {
        val attempt = authorization.current()
        if (attempt == null) {
            closeQuietly(socket)
            return
        }
        synchronized(lock) {
            if (!active) {
                closeQuietly(socket)
                return
            }
            sockets += socket
        }
        var transport: NoiseTransport? = null
        var reader: Future<InboundEnd>? = null
        var session: Any? = null
        var liveEntry: LiveSession? = null
        try {
            val workerPool = synchronized(lock) { workers } ?: return
            reader = workerPool.submit<InboundEnd> { socket.runReceiver() }
            val first = socket.take() ?: return
            val offer = synchronized(lock) { currentOffer?.copyOf() }
            var authenticatedPeerId: String? = null
            var authenticatedStaticKey: ByteArray? = null
            var pairedPeerId: String? = null
            val negotiated = try {
                when {
                    first.size == XX_FIRST_MESSAGE_SIZE && offer == null -> {
                        TvLinkPairingLog.tv("no_offer", "rejected")
                        null
                    }
                    first.size == XX_FIRST_MESSAGE_SIZE -> {
                        val expired = System.currentTimeMillis() >= synchronized(lock) { currentOfferExpiresAtMillis }
                        val accepted = if (expired) {
                            TvLinkPairingLog.tv("offer_expired", "expired")
                            null
                        } else acceptPairing(socket, first, offer!!, attempt) { peerId, staticKey ->
                            authenticatedPeerId = peerId
                            authenticatedStaticKey = staticKey
                        }
                        if (accepted != null) {
                            pairedPeerId = authenticatedPeerId
                            TvLinkPairingLog.tv("accepted", "ok")
                        }
                        accepted
                    }
                    first.size == IK_FIRST_MESSAGE_SIZE ->
                        acceptReconnect(socket, first, attempt) { peerId, staticKey ->
                            authenticatedPeerId = peerId
                            authenticatedStaticKey = staticKey
                        }
                    else -> {
                        TvLinkPairingLog.tv("handshake_failed", "unknown_first")
                        null
                    }
                }
            } finally {
                offer?.fill(0)
            }
            val live = negotiated ?: return
            transport = live
            val peerId = authenticatedPeerId ?: return
            val peerStaticKey = authenticatedStaticKey ?: return
            val liveSession = Any()
            val keep = synchronized(lock) {
                if (!active || authorization.current() !== attempt || state.peer(peerId) == null) {
                    false
                } else {
                    val gateAuthorization = if (
                        dispatchLiveAuthorization === attempt && dispatchGateAuthorization != null
                    ) {
                        dispatchGateAuthorization!!
                    } else {
                        dispatchGate.startAuthorization().also {
                            dispatchLiveAuthorization = attempt
                            dispatchGateAuthorization = it
                        }
                    }
                    dispatchGate.registerAuthenticatedSession(gateAuthorization, liveSession, peerId)
                    transports += live
                    val entry = LiveSession(liveSession, peerId, peerStaticKey, live, socket, attempt)
                    liveSessions[liveSession] = entry
                    liveEntry = entry
                    session = liveSession
                    presence.register(entry, peerId)
                    true
                }
            }
            if (!keep) return
            presence.publishPending()
            val entry = liveEntry ?: return
            val generation = synchronized(lock) { ++sessionSequence }
            val adapter = ReceiverSessionTransport(
                canonicalSession = liveSession,
                authenticatedPeerId = peerId,
                sessionToken = UUID.randomUUID().toString(),
                sessionGeneration = generation,
                sendEnvelope = { envelope -> sendEnvelope(entry, envelope) },
                liveCheck = {
                    synchronized(lock) {
                        active && liveSessions[liveSession] === entry && entry.open
                    }
                },
                authorizePlayCheck = {
                    val pinnedPlay = state.peer(peerId)?.grants?.contains("play") == true
                    if (!pinnedPlay) {
                        false
                    } else {
                        var allowed = false
                        val dispatched = dispatchGate.dispatch(liveSession) { allowed = true }
                        dispatched && allowed
                    }
                },
                authorizeControlCheck = {
                    val pinnedControl = state.peer(peerId)?.grants?.contains("control") == true
                    if (!pinnedControl) {
                        false
                    } else {
                        var allowed = false
                        val dispatched = dispatchGate.dispatch(liveSession) { allowed = true }
                        dispatched && allowed
                    }
                },
                closeOnFailure = { closeLiveSession(entry) },
            )
            entry.adapter = adapter
            try {
                sessionPort?.onSessionOpened(adapter)
            } catch (_: Exception) {
                closeLiveSession(entry)
                return
            }
            pairedPeerId?.let { peerId ->
                val name = state.peer(peerId)?.name?.takeIf { it.isNotBlank() } ?: "Phone"
                state.notifyPairingSucceeded(peerId, name)
            }
            runLiveSession(entry)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // Rejected, malformed or closed sessions are cleaned up below.
        } finally {
            liveEntry?.let { closeLiveSession(it) }
            reader?.cancel(true)
            transport?.let { live ->
                synchronized(lock) { transports.remove(live) }
                // Once a LiveSession exists only its closer frees the transport (under the writer lock, after
                // the writer left); touching it here could zero the keys under a writer.
                if (liveEntry == null) closeQuietly(live)
            }
            synchronized(lock) { sockets.remove(socket) }
            closeQuietly(socket)
        }
    }

    private fun sendEnvelope(live: LiveSession, envelope: WireEnvelope): Boolean {
        if (!live.open) return false
        val payload = try {
            WireCodec.encode(envelope).encodeToByteArray()
        } catch (_: Throwable) {
            // Oversize/encode errors happen before encryption and stay non-fatal.
            return false
        }
        var encryptionStarted = false
        return try {
            synchronized(live.transportLock) {
                if (!live.open) return false
                encryptionStarted = true
                val ciphertext = live.transport.writeMessage(payload)
                live.socket.send(ciphertext)
            }
            true
        } catch (_: Throwable) {
            if (encryptionStarted) {
                // A Throwable after writeMessage() started (including main-thread/IO failures)
                // may have advanced the Noise nonce: close this session at once.
                try {
                    closeLiveSession(live)
                } catch (_: Throwable) {
                }
            }
            false
        }
    }

    private fun closeLiveSession(live: LiveSession) {
        val firstClose = synchronized(lock) {
            if (!live.open) {
                false
            } else {
                live.open = false
                presence.unregister(live)
                liveSessions.remove(live.session)
                true
            }
        }
        presence.publishPending()
        if (!firstClose) return
        live.closer.abortIo() // aborts a writer blocked in a socket write before anything else runs
        live.closeKeepAlive()
        val adapter = live.adapter
        if (adapter != null && adapter.markClosed()) {
            try {
                sessionPort?.onSessionClosed(adapter)
            } catch (_: Exception) {
                // Session cleanup must continue.
            }
        }
        dispatchGate.closeSession(live.session)
        live.closer.release() // transport is freed under the writer lock on a worker, never on this thread
    }

    private fun runLiveSession(live: LiveSession) {
        val session = live.session
        val transport = live.transport
        val socket = live.socket
        if (sessionKeepAliveEnabled) {
            val keepAlive = TvLinkSessionKeepAlive(sessionScheduler ?: scheduler) {
                live.adapter?.sendKeepAlive() == true
            }
            live.attachKeepAlive(keepAlive)
        }
        while (true) {
            val frame = socket.take() ?: return
            val plaintext = synchronized(live.transportLock) {
                if (!live.open) return
                try {
                    transport.readMessage(frame)
                } catch (_: Exception) {
                    return
                }
            }
            val message = try {
                WireCodec.decode(plaintext.decodeToString())
            } catch (error: com.lagradost.cloudstream3.lanlink.wire.WireFormatException) {
                val field = error.field?.name ?: "envelope"
                TvLinkLog.log("wire-decode drop field=$field")
                return
            } catch (_: Exception) {
                return
            }
            when (message) {
                is WireMessage.Known -> {
                    val body = message.payload
                    if (body is DisplayName) {
                        val stillAuthorized = synchronized(lock) {
                            active && live.open && liveSessions[live.session] === live &&
                                authorization.current() === live.attempt
                        }
                        if (!stillAuthorized) return
                        if (live.acceptDisplayNameOnce()) {
                            state.updatePeerDisplayNameIfPinned(
                                live.peerId,
                                live.authenticatedStaticKey,
                                body.name,
                            )
                        }
                    } else if (body is Hello || body is Bye) {
                        var close = body is Bye
                        val allowed = dispatchGate.dispatch(session) {
                            if (body is Bye) close = true
                        }
                        if (!allowed || close) return
                    } else {
                        val adapter = live.adapter ?: continue
                        val consumed = try {
                            sessionPort?.onPayload(adapter, body) ?: false
                        } catch (_: Exception) {
                            false
                        }
                        if (!consumed) continue
                    }
                }
                is WireMessage.VersionMismatch -> {
                    var close = false
                    val allowed = dispatchGate.dispatch(session) { close = true }
                    if (!allowed || close) return
                }
                WireMessage.Ignore -> Unit
            }
        }
    }

    private fun acceptPairing(
        socket: TvLinkSocket,
        first: ByteArray,
        token: ByteArray,
        attempt: Any,
        onPeer: (String, ByteArray) -> Unit,
    ): NoiseTransport? {
        val source = PairingHandshakeSource { role, secret ->
            noise.createHandshake(PAIRING_PROTOCOL, role, PAIRING_PROLOGUE, listOf(secret))
        }
        val exchange = try {
            DefaultTvPairingExchange(source, token, pairingWindow)
        } catch (_: Exception) {
            TvLinkPairingLog.tv("handshake_failed", "exchange")
            return null
        }
        val accepted = try {
            acceptTvLinkPairing(socket, exchange, first) { static ->
                admitPairing(attempt, static) { peerId -> onPeer(peerId, static.copyOf()) }
            }
        } finally {
            exchange.close()
        }
        if (accepted != null) {
            synchronized(lock) {
                if (currentOffer?.contentEquals(token) == true) invalidateOfferLocked()
            }
        }
        return accepted
    }

    private fun acceptReconnect(
        socket: TvLinkSocket,
        first: ByteArray,
        attempt: Any,
        onPeer: (String, ByteArray) -> Unit,
    ): NoiseTransport? {
        val handshake = try {
            noise.createHandshake(RECONNECT_PROTOCOL, NoiseRole.RESPONDER, RECONNECT_PROLOGUE)
        } catch (_: Exception) {
            return null
        }
        return acceptTvLinkReconnect(socket, handshake, first) { static ->
            admitReconnect(attempt, static) { peerId -> onPeer(peerId, static.copyOf()) }
        }
    }

    private fun <T : Any> admit(attempt: Any, action: () -> T): T? = try {
        authorization.admit(attempt) {
            synchronized(lock) {
                check(active) { "TV Link receiver is stopped" }
                action()
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun admitPairing(
        attempt: Any,
        static: ByteArray,
        onPeer: (String) -> Unit,
    ): Hello? = admit(attempt) {
        val existing = state.peers().firstOrNull {
            MessageDigest.isEqual(it.staticPublicKey, static)
        }
        val peerId = if (existing == null) {
            val identity = MessageDigest.getInstance("SHA-256").digest(static).copyOf(KEY_ID_SIZE)
            val deviceId = try {
                "peer-" + toHex(identity)
            } finally {
                identity.fill(0)
            }
            state.trustPeer(
                TvLinkPeer(
                    deviceId = deviceId,
                    name = "Phone",
                    staticPublicKey = static.copyOf(),
                ),
            )
            deviceId
        } else {
            existing.deviceId
        }
        onPeer(peerId)
        localHello()
    }

    private fun admitReconnect(
        attempt: Any,
        static: ByteArray,
        onPeer: (String) -> Unit,
    ): Hello? = admit(attempt) {
        val peer = state.peers().firstOrNull {
            MessageDigest.isEqual(it.staticPublicKey, static)
        }
        check(peer != null) { "Unknown TV Link peer" }
        onPeer(peer.deviceId)
        localHello()
    }

    private fun localHello(): Hello {
        val keyId = state.localKeyId()
        val deviceId = try {
            toHex(keyId)
        } finally {
            keyId.fill(0)
        }
        val deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "TV"
        return Hello(
            deviceId = deviceId,
            name = deviceName,
            appVersion = BuildConfig.VERSION_NAME,
            proto = WireCodec.SUPPORTED_PROTOCOL_MAJOR,
            caps = emptyList(),
        )
    }

    private fun isPinned(peerId: String): Boolean = state.peer(peerId) != null

    fun forgetPeer(peerId: String): Boolean {
        val forgotten = state.forgetPeer(peerId)
        if (forgotten) onPeerForgotten(peerId)
        return forgotten
    }

    fun onPeerForgotten(peerId: String) {
        val closing: List<LiveSession>
        synchronized(lock) {
            val matches = ArrayList<LiveSession>()
            val iterator = liveSessions.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.peerId == peerId) {
                    matches += entry.value
                    iterator.remove()
                }
            }
            closing = matches
        }
        closing.forEach { live -> closeLiveSession(live) }
        presence.publishPending()
    }

    fun fenceDispatchAuthorization() {
        val closing: List<LiveSession>
        synchronized(lock) {
            dispatchLiveAuthorization = null
            dispatchGateAuthorization = null
            dispatchGate.fenceAuthorization()
            closing = liveSessions.values.toList()
            liveSessions.clear()
        }
        closing.forEach { live -> closeLiveSession(live) }
        presence.publishPending()
    }

    fun invalidateOffer() {
        synchronized(lock) { invalidateOfferLocked() }
        pairingWindow.close()
    }

    private fun invalidateOfferLocked() {
        currentOffer?.fill(0)
        currentOffer = null
        currentOfferExpiresAtMillis = 0L
    }

    fun stop() {
        val ownedListener: TvLinkReceiverListener?
        val ownedSockets: List<TvLinkSocket>
        val ownedTransports: List<NoiseTransport>
        val ownedAcceptor: ExecutorService?
        val ownedWorkers: ExecutorService?
        val ownedAlarms: Timer?
        val ownedSessions: List<LiveSession>
        synchronized(lock) {
            active = false
            pairingScreenVisible = false
            dispatchLiveAuthorization = null
            dispatchGateAuthorization = null
            ownedSessions = liveSessions.values.toList()
            liveSessions.clear()
            ownedListener = listener
            listener = null
            ownedSockets = sockets.toList()
            sockets.clear()
            ownedTransports = transports.toList()
            transports.clear()
            invalidateOfferLocked()
            ownedAcceptor = acceptor
            acceptor = null
            ownedWorkers = workers
            workers = null
            ownedAlarms = alarms
            alarms = null
        }
        ownedSessions.forEach { live -> closeLiveSession(live) }
        presence.publishPending()
        ownedListener?.close()
        ownedSockets.forEach(::closeQuietly)
        // Transports of live sessions were released by closeLiveSession's closer above; only the rest is freed here.
        val liveTransports = ownedSessions.map { it.transport }.toSet()
        ownedTransports.filterNot { it in liveTransports }.forEach(::closeQuietly)
        pairingWindow.close()
        ownedAlarms?.cancel()
        ownedAcceptor?.shutdownNow()
        ownedWorkers?.shutdownNow()
    }

    override fun close() = stop()

    private class LiveSession(
        val session: Any,
        val peerId: String,
        val authenticatedStaticKey: ByteArray,
        val transport: NoiseTransport,
        val socket: TvLinkSocket,
        val attempt: Any,
    ) {
        val transportLock = Any()
        private val keepAliveLock = Any()
        val closer = TvLinkSessionCloser(
            lock = transportLock,
            closeSocket = { closeQuietly(socket) },
            closeTransport = { closeQuietly(transport) },
        )
        @Volatile
        var open: Boolean = true
        @Volatile
        var adapter: ReceiverSessionTransport? = null
        private val displayNameAccepted = AtomicBoolean(false)
        private var keepAlive: TvLinkSessionKeepAlive? = null

        fun acceptDisplayNameOnce(): Boolean = displayNameAccepted.compareAndSet(false, true)

        fun attachKeepAlive(sessionKeepAlive: TvLinkSessionKeepAlive) {
            synchronized(keepAliveLock) {
                if (!open) {
                    sessionKeepAlive.close()
                } else {
                    keepAlive = sessionKeepAlive
                    sessionKeepAlive.start()
                }
            }
        }

        fun closeKeepAlive() {
            val owned = synchronized(keepAliveLock) {
                val current = keepAlive
                keepAlive = null
                current
            }
            owned?.close()
        }
    }

    private companion object {
        const val DEFAULT_PORT = 46910
        const val WORKER_THREADS = 8
        const val KEY_ID_SIZE = 16
        const val XX_FIRST_MESSAGE_SIZE = 48
        const val IK_FIRST_MESSAGE_SIZE = 96
        const val PAIRING_PROTOCOL = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        const val RECONNECT_PROTOCOL = "Noise_IK_25519_ChaChaPoly_SHA256"
        val PAIRING_PROLOGUE = "TV Link pairing".encodeToByteArray()
        val RECONNECT_PROLOGUE = "TV Link reconnect".encodeToByteArray()

        fun chooseLanAddress(): InetAddress {
            val candidates = ArrayList<InetAddress>()
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces?.hasMoreElements() == true) {
                val network = interfaces.nextElement()
                if (!network.isUp || network.isLoopback) continue
                val addresses = network.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address.isSiteLocalAddress) {
                        candidates += address
                    }
                }
            }
            return candidates.firstOrNull { it is Inet4Address }
                ?: candidates.firstOrNull()
                ?: throw IOException("TV Link receiver has no site-local LAN address")
        }

        fun toHex(bytes: ByteArray): String {
            val digits = "0123456789abcdef"
            val out = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                out.append(digits[value ushr 4]).append(digits[value and 0x0f])
            }
            return out.toString()
        }

        fun closeQuietly(socket: TvLinkSocket) {
            try {
                socket.close()
            } catch (_: Exception) {
                // Cleanup is best effort; the session outcome is reported elsewhere.
            }
        }

        fun closeQuietly(transport: NoiseTransport) {
            try {
                transport.close()
            } catch (_: Exception) {
                // Cleanup is best effort; the session outcome is reported elsewhere.
            }
        }
    }
}
