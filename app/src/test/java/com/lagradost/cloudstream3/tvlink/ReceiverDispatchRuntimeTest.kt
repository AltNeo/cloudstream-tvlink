package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.session.PinnedIkReconnect
import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.wire.Bye
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReceiverDispatchRuntimeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun receiver_live_actions_cross_dispatch_authorization() = withPinnedConnection { fixture ->
        fixture.sendBye()
        fixture.assertClosed("TVLINK-RED:receiver_live_actions_cross_dispatch_authorization")
        assertEquals(1, fixture.dispatches.get())
    }

    @Test
    fun receiver_live_session_closes_when_peer_is_forgotten() = withPinnedConnection { fixture ->
        assertTrue(fixture.runtime.forgetPeer("phone-1"))
        assertNull(fixture.state.peer("phone-1"))
        fixture.assertClosed("TVLINK-RED:receiver_live_session_closes_when_peer_is_forgotten")
    }

    @Test
    fun receiver_live_session_closes_on_dispatch_fence() = withPinnedConnection { fixture ->
        fixture.runtime.fenceDispatchAuthorization()
        fixture.assertClosed("TVLINK-RED:receiver_live_session_closes_on_dispatch_fence")
        assertEquals(1, fixture.fences.get())
    }

    @Test
    fun receiver_account_fence_and_store_revocation_reach_runtime() {
        val directory = File("src/main/java/com/lagradost/cloudstream3/tvlink")
        val app = File(directory, "TvLink.kt").readText()
        val service = File(directory, "TvLinkService.kt").readText()
        val runtime = File(directory, "TvLinkReceiverRuntime.kt").readText()
        val storeWiring = File(directory, "TvLinkStorageWiring.kt").readText() +
            File(directory, "ObserveTvLinkState.kt").readText() + app + service
        assertTrue(
            "TVLINK-RED:receiver_account_fence_and_store_revocation_reach_runtime",
            app.contains("TvLinkReceiverBridge.fenceDispatchAuthorization()") &&
                Regex("""runtime\?\.fenceDispatchAuthorization\(""").containsMatchIn(service) &&
                Regex("""\.dispatch\(""").containsMatchIn(runtime) &&
                Regex("""onSessionClose\s*=|onPeerForgotten\s*=""").containsMatchIn(storeWiring),
        )
    }

    private fun withPinnedConnection(run: (Fixture) -> Unit) {
        val state = observeTvLinkState(TvLinkStateStore(folder.newFolder()))
        state.trustPeer(TvLinkPeer("phone-1", "Phone", QualifiedIdentityPublicKey.publicKey(phoneKey)))
        val authorization = receiverLiveAuthorization().also { it.authorizeMain() }
        val clock = SocketTestScheduler(clock = System::nanoTime)
        val listener = CompletableFuture<Int>()
        val executor: ExecutorService = Executors.newFixedThreadPool(2)
        val phoneExecutor = Executors.newSingleThreadExecutor()
        val dispatches = AtomicInteger()
        val fences = AtomicInteger()
        try {
            TvLinkReceiverRuntime(
                state, noise, PairingWindow(), authorization, stopReceiver = {},
                publishError = { listener.completeExceptionally(it) },
                connectionListenerForTest = { handle ->
                    bindTvLinkReceiver({ loopback }, 0, scheduler = clock, executor = executor, allowLoopbackForTest = true, onConnection = handle)
                        .also { listener.complete(it.localPort) }
                },
                dispatchAuthorizationForTest = { isPinned ->
                    val gate = receiverDispatchAuthorization(isPinned)
                    object : ReceiverDispatchAuthorization by gate {
                        override fun dispatch(session: Any, action: () -> Unit): Boolean {
                            dispatches.incrementAndGet()
                            return gate.dispatch(session, action)
                        }
                        override fun fenceAuthorization() {
                            fences.incrementAndGet()
                            gate.fenceAuthorization()
                        }
                    }
                },
            ).use { runtime ->
                runtime.start()
                connectTvLinkSocket(loopback, listener.get(3, TimeUnit.SECONDS), clock).use { phone ->
                    val reader = phoneExecutor.submit<InboundEnd> { phone.runReceiver() }
                    PinnedIkReconnect(phoneKey, QualifiedIdentityPublicKey.publicKey(tvKey)).use { reconnect ->
                        val handshake = reconnect.newPhoneHandshake(prologue)
                        try {
                            phone.send(handshake.writeMessage(ByteArray(0)))
                            assertTrue(handshake.readMessage(requireNotNull(phone.take())).isEmpty())
                            val transport = handshake.toTransport()
                            try {
                                transport.readMessage(requireNotNull(phone.take()))
                                phone.completeHandshake()
                                run(Fixture(runtime, state, phone, reader, transport, dispatches, fences))
                            } finally {
                                transport.close()
                            }
                        } finally {
                            handshake.close()
                        }
                    }
                    phone.close()
                    reader.get(3, TimeUnit.SECONDS)
                }
            }
        } finally {
            executor.shutdownNow()
            phoneExecutor.shutdownNow()
        }
    }

    private class Fixture(
        val runtime: TvLinkReceiverRuntime,
        val state: ObservedTvLinkState,
        val phone: TvLinkSocket,
        val reader: Future<InboundEnd>,
        val transport: NoiseTransport,
        val dispatches: AtomicInteger,
        val fences: AtomicInteger,
    ) {
        fun sendBye() {
            val bye = WireCodec.encode(WireCodec.byeEnvelope(Bye("closed"), 1)).encodeToByteArray()
            phone.send(transport.writeMessage(bye))
        }

        fun assertClosed(marker: String) {
            try {
                assertEquals(marker, InboundEnd.PEER_EOF, reader.get(2, TimeUnit.SECONDS))
            } catch (timeout: TimeoutException) {
                throw AssertionError(marker, timeout)
            }
        }
    }

    private companion object {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val phoneKey = ByteArray(32) { (it + 1).toByte() }
        val tvKey = ByteArray(32) { (it + 33).toByte() }
        val prologue = "TV Link dispatch fixture".encodeToByteArray()
        val noise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = requireNotNull(NoiseEngineFactory.create(protocolName))
                .newHandshake(role, ReceiverDispatchRuntimeTest.prologue, tvKey, preSharedKeys = preSharedKeys)
        }
    }
}
