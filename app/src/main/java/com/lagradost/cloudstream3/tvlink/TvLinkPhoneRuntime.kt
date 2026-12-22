package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPhonePairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PhonePairingExchange
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireFormatException
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Timer
import java.util.TimerTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Owns phone pairing over a provisional TCP socket. Trust is persisted only after the qualified
 * XXpsk3 exchange and an authenticated receiver Hello acknowledgement. Reconnect is deferred.
 */
internal class TvLinkPhoneRuntime(
    private val state: ObservedTvLinkState,
    private val noise: TvLinkReceiverNoise,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TvLinkPairingActions {
    override suspend fun issueQr(): TvLinkQrPayload? = null

    override suspend fun pair(invite: PairingInvite): String? = withContext(ioDispatcher) {
        val scheduler = RealtimePhonePairingScheduler()
        try {
            val result = runInterruptible { pairBlocking(invite, scheduler) }
            currentCoroutineContext().ensureActive()
            result
        } finally {
            scheduler.close()
        }
    }

    override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean = false

    private fun pairBlocking(invite: PairingInvite, scheduler: TransportDeadlineScheduler): String? {
        var socket: TvLinkSocket? = null
        var exchange: PhonePairingExchange? = null
        var transport: NoiseTransport? = null
        var receiverThread: Thread? = null
        try {
            val address = InetAddress.getByName(invite.host)
            val connected = connectTvLinkSocket(address, invite.port, scheduler)
            socket = connected

            val reader = Thread({
                try {
                    connected.runReceiver()
                } catch (_: Exception) {
                    // The terminal result wakes any waiter; cleanup remains with the owner.
                }
            }, "tvlink-phone-pair-receiver").apply {
                isDaemon = true
                start()
            }
            receiverThread = reader

            val pairingExchange = createPhoneExchange(invite)
            exchange = pairingExchange
            connected.send(pairingExchange.firstMessage())

            val response = connected.take() ?: return null
            val step = pairingExchange.finish(response)
            transport = step.transport

            connected.send(step.finalMessage)
            val acknowledgementFrame = connected.take() ?: return null
            val hello = decodeHelloAcknowledgement(step.transport.readMessage(acknowledgementFrame))
                ?: return null

            if (!matchesInviteKeyId(step.tvStaticKey, invite)) return null
            connected.completeHandshake()
            if (Thread.currentThread().isInterrupted) return null

            val peer = TvLinkPeer(
                deviceId = hello.deviceId,
                name = hello.name,
                staticPublicKey = step.tvStaticKey.copyOf(),
                endpoint = endpointOf(invite.host, invite.port),
                grants = TvLinkPeer.DEFAULT_GRANTS,
            )
            try {
                state.trustPeer(peer)
            } catch (_: IOException) {
                return null
            }
            return peer.deviceId
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: NoiseException) {
            return null
        } catch (_: WireFormatException) {
            return null
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        } finally {
            closeQuietly(exchange)
            closeQuietly(transport)
            closeQuietly(socket)
            joinQuietly(receiverThread)
        }
    }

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
            // Cleanup is best effort; the pairing result is already fixed.
        }
    }

    private fun closeQuietly(socket: TvLinkSocket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
            // Cleanup is best effort; the pairing result is already fixed.
        }
    }

    private fun joinQuietly(thread: Thread?) {
        if (thread == null) return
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
        const val READER_JOIN_TIMEOUT_MILLIS = 1_000L
    }
}

/** Production factory for the later phone runtime and Settings wiring. */
internal fun productionTvLinkPairingActions(
    state: ObservedTvLinkState,
    noise: TvLinkReceiverNoise,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): TvLinkPairingActions = TvLinkPhoneRuntime(state, noise, ioDispatcher)

private class RealtimePhonePairingScheduler : TransportDeadlineScheduler, AutoCloseable {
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
