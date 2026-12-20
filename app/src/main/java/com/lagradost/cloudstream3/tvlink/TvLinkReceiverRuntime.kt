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
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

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
) : AutoCloseable {
    private val lock = Any()
    private var active = false
    private var acceptor: ExecutorService? = null
    private var workers: ExecutorService? = null
    private var alarms: Timer? = null
    private var listener: TvLinkReceiverListener? = null
    private var currentOffer: ByteArray? = null
    private var pairingScreenVisible = false
    private val transports = HashSet<NoiseTransport>()
    private val sockets = HashSet<TvLinkSocket>()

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
        try {
            val workerPool = synchronized(lock) { workers } ?: return
            reader = workerPool.submit<InboundEnd> { socket.runReceiver() }
            val first = socket.take() ?: return
            val offer = synchronized(lock) { currentOffer?.copyOf() }
            try {
                transport = when {
                    first.size == XX_FIRST_MESSAGE_SIZE && offer != null ->
                        acceptPairing(socket, first, offer, attempt)
                    first.size == IK_FIRST_MESSAGE_SIZE -> acceptReconnect(socket, first, attempt)
                    else -> null
                }
            } finally {
                offer?.fill(0)
            }
            val negotiated = transport ?: return
            val keep = synchronized(lock) {
                if (active && authorization.current() === attempt) {
                    transports += negotiated
                    true
                } else {
                    false
                }
            }
            if (!keep) return
            reader.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // Rejected, malformed or closed sessions are cleaned up below.
        } finally {
            reader?.cancel(true)
            transport?.let { live ->
                synchronized(lock) { transports.remove(live) }
                closeQuietly(live)
            }
            synchronized(lock) { sockets.remove(socket) }
            closeQuietly(socket)
        }
    }

    private fun acceptPairing(
        socket: TvLinkSocket,
        first: ByteArray,
        token: ByteArray,
        attempt: Any,
    ): NoiseTransport? {
        val source = PairingHandshakeSource { role, secret ->
            noise.createHandshake(PAIRING_PROTOCOL, role, PAIRING_PROLOGUE, listOf(secret))
        }
        val exchange = try {
            DefaultTvPairingExchange(source, token, pairingWindow)
        } catch (_: Exception) {
            return null
        }
        val accepted = try {
            acceptTvLinkPairing(socket, exchange, first) { admitPairing(attempt, it) }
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
    ): NoiseTransport? {
        val handshake = try {
            noise.createHandshake(RECONNECT_PROTOCOL, NoiseRole.RESPONDER, RECONNECT_PROLOGUE)
        } catch (_: Exception) {
            return null
        }
        return acceptTvLinkReconnect(socket, handshake, first) { admitReconnect(attempt, it) }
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

    private fun admitPairing(attempt: Any, static: ByteArray): Hello? = admit(attempt) {
        val existing = state.peers().firstOrNull {
            MessageDigest.isEqual(it.staticPublicKey, static)
        }
        if (existing == null) {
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
        }
        localHello()
    }

    private fun admitReconnect(attempt: Any, static: ByteArray): Hello? = admit(attempt) {
        val peer = state.peers().firstOrNull {
            MessageDigest.isEqual(it.staticPublicKey, static)
        }
        check(peer != null) { "Unknown TV Link peer" }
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

    fun forgetPeer(peerId: String): Boolean = state.forgetPeer(peerId)

    fun fenceDispatchAuthorization() = Unit

    fun invalidateOffer() {
        synchronized(lock) { invalidateOfferLocked() }
        pairingWindow.close()
    }

    private fun invalidateOfferLocked() {
        currentOffer?.fill(0)
        currentOffer = null
    }

    fun stop() {
        val ownedListener: TvLinkReceiverListener?
        val ownedSockets: List<TvLinkSocket>
        val ownedTransports: List<NoiseTransport>
        val ownedAcceptor: ExecutorService?
        val ownedWorkers: ExecutorService?
        val ownedAlarms: Timer?
        synchronized(lock) {
            active = false
            pairingScreenVisible = false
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
        ownedListener?.close()
        ownedSockets.forEach(::closeQuietly)
        ownedTransports.forEach(::closeQuietly)
        pairingWindow.close()
        ownedAlarms?.cancel()
        ownedAcceptor?.shutdownNow()
        ownedWorkers?.shutdownNow()
    }

    override fun close() = stop()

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
