package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPhonePairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.DefaultTvPairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.session.PinnedIkReconnect
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverWireAcceptanceTest {
    @Test
    fun receiver_accepts_authorized_xxpsk3_peer_over_tcp() {
        val window = PairingWindow()
        val psk = window.issue().token
        val accepted = CompletableFuture<ByteArray>()
        try {
            withReceiver({ socket ->
                val exchange = DefaultTvPairingExchange(pairingSource(tvKey), psk, window)
                val transport = acceptTvLinkPairing(socket, exchange) { phoneStatic ->
                    assertArrayEquals(phonePublic, phoneStatic)
                    accepted.complete(phoneStatic)
                    hello
                }
                requireNotNull(transport).close()
            }) { phone ->
                val kid = MessageDigest.getInstance("SHA-256").digest(tvPublic).copyOf(16)
                DefaultPhonePairingExchange(pairingSource(phoneKey), psk, kid).use { client ->
                    phone.send(client.firstMessage())
                    val step = client.finish(requireNotNull(phone.take()))
                    try {
                        phone.send(step.finalMessage)
                        val authenticated = step.transport.readMessage(requireNotNull(phone.take()))
                        assertEquals(hello, decodeHello(authenticated))
                        assertArrayEquals(phonePublic, accepted.get(3, TimeUnit.SECONDS))
                    } finally {
                        step.transport.close()
                    }
                }
            }
        } finally {
            window.close()
            psk.fill(0)
        }
    }

    @Test
    fun receiver_accepts_pinned_ik_peer_over_tcp() {
        withReceiver({ socket ->
            val transport = acceptTvLinkReconnect(socket, responder()) { static ->
                if (static.contentEquals(phonePublic)) hello else null
            }
            requireNotNull(transport).close()
        }) { phone ->
            PinnedIkReconnect(phoneKey, tvPublic).use { reconnect ->
                val handshake = reconnect.newPhoneHandshake(prologue)
                try {
                    phone.send(handshake.writeMessage(ByteArray(0)))
                    handshake.readMessage(requireNotNull(phone.take()))
                    val transport = handshake.toTransport()
                    try {
                        assertEquals(hello, decodeHello(transport.readMessage(requireNotNull(phone.take()))))
                    } finally {
                        transport.close()
                    }
                } finally {
                    handshake.close()
                }
            }
        }
    }

    @Test
    fun receiver_rejects_ik_peer_without_a_trust_entry() {
        withReceiver({ socket ->
            assertNull(acceptTvLinkReconnect(socket, responder()) { null })
        }) { phone ->
            PinnedIkReconnect(phoneKey, tvPublic).use { reconnect ->
                val handshake = reconnect.newPhoneHandshake(prologue)
                try {
                    phone.send(handshake.writeMessage(ByteArray(0)))
                    assertNull(phone.take())
                } finally {
                    handshake.close()
                }
            }
        }
    }

    private fun withReceiver(accept: (TvLinkSocket) -> Unit, runPhone: (TvLinkSocket) -> Unit) {
        val acceptor = Executors.newSingleThreadExecutor()
        val sessions = Executors.newSingleThreadExecutor()
        val readers = Executors.newFixedThreadPool(2)
        val phoneWorker = Executors.newSingleThreadExecutor()
        val result = CompletableFuture<Unit>()
        val clock = SocketTestScheduler(clock = System::nanoTime)
        try {
            bindTvLinkReceiver({ loopback }, 0, scheduler = clock, executor = sessions, allowLoopbackForTest = true) { socket ->
                val reader = readers.submit { socket.runReceiver() }
                try {
                    accept(socket)
                    result.complete(Unit)
                } catch (failure: Throwable) {
                    result.completeExceptionally(failure)
                } finally {
                    socket.close()
                    reader.get(3, TimeUnit.SECONDS)
                }
            }.use { listener ->
                val serving = acceptor.submit { listener.runListener() }
                connectTvLinkSocket(loopback, listener.localPort, clock).use { phone ->
                    val reader = readers.submit { phone.runReceiver() }
                    val action = phoneWorker.submit { runPhone(phone) }
                    try {
                        result.get(6, TimeUnit.SECONDS)
                        action.get(3, TimeUnit.SECONDS)
                    } finally {
                        phone.close()
                        reader.get(3, TimeUnit.SECONDS)
                    }
                }
                listener.close()
                serving.get(3, TimeUnit.SECONDS)
            }
        } finally {
            acceptor.shutdownNow()
            sessions.shutdownNow()
            readers.shutdownNow()
            phoneWorker.shutdownNow()
        }
    }

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val phoneKey = ByteArray(32) { (it + 1).toByte() }
        val tvKey = ByteArray(32) { (it + 33).toByte() }
        val phonePublic = QualifiedIdentityPublicKey.publicKey(phoneKey)
        val tvPublic = QualifiedIdentityPublicKey.publicKey(tvKey)
        val prologue = "TV Link wire fixture".encodeToByteArray()
        val hello = Hello("tv-1", "Living Room TV", "1", WireCodec.SUPPORTED_PROTOCOL_MAJOR, emptyList())

        fun pairingSource(key: ByteArray) = PairingHandshakeSource { role, psk ->
            requireNotNull(NoiseEngineFactory.create("Noise_XXpsk3_25519_ChaChaPoly_SHA256"))
                .newHandshake(role, prologue, key, preSharedKeys = listOf(psk))
        }

        fun responder() = requireNotNull(NoiseEngineFactory.create("Noise_IK_25519_ChaChaPoly_SHA256"))
            .newHandshake(NoiseRole.RESPONDER, prologue, tvKey)

        fun decodeHello(bytes: ByteArray): Hello =
            (WireCodec.decode(bytes.decodeToString()) as WireMessage.Known).payload as Hello
    }
}
