package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPhonePairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.session.PinnedIkReconnect
import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.wire.Bye
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Integration regressions composing the agreed receiver contracts over the
 * current injected runtime interfaces:
 * Main -> Settings retains the receiver (and any live session),
 * cold-restored Settings needs a fresh authorized Main in this process,
 * backgrounding (last eligible stop) closes the receiver,
 * and account fence / forget already revoke live sessions (see
 * ReceiverDispatchRuntimeTest).
 */
class ReceiverRuntimeIntegrationTest {
    @get:Rule val timeout = Timeout.seconds(15)
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun receiver_rejects_pinned_peer_without_main_authorization_then_accepts_after_fresh_main() {
        Harness(folder.newFolder()).use { harness ->
            // Start the runtime directly to exercise its admission guard in a
            // process where Settings has not seen a fresh authorized Main.
            harness.runtime.start()
            assertNull(harness.authorization.current())
            assertFalse(
                "TVLINK-RED:receiver_rejects_pinned_peer_without_main_authorization_then_accepts_after_fresh_main",
                harness.attemptPinnedIk(),
            )
            // Rejection must not authorize admissions or mutate trust.
            assertNull(harness.authorization.current())
            assertNotNull(harness.state.peer("phone-1"))
            assertEquals(0, harness.dispatches.get())

            harness.startMain(Any())
            assertNotNull(harness.authorization.current())
            harness.establishPinned().use { established ->
                established.sendBye()
                established.assertClosed(
                    "TVLINK-RED:receiver_rejects_pinned_peer_without_main_authorization_then_accepts_after_fresh_main",
                )
                assertEquals(1, harness.dispatches.get())
            }
        }
    }

    @Test
    fun main_to_settings_retains_live_session_until_last_host_stops() {
        Harness(folder.newFolder()).use { harness ->
            val main = Any()
            val settings = Any()
            harness.startMain(main)
            harness.establishPinned().use { established ->
                harness.gate.started(settings, ReceiverHost.SETTINGS, authorized = true)
                harness.gate.stopped(main)
                // Settings retained the receiver: the live session still dispatches.
                assertFalse(established.reader.isDone)
                established.sendBye()
                established.assertClosed(
                    "TVLINK-RED:main_to_settings_retains_live_session_until_last_host_stops",
                )
                assertEquals(1, harness.dispatches.get())
                assertEquals(0, harness.stops.get())
            }
            harness.gate.stopped(settings)
            assertEquals(1, harness.stops.get())
            assertNull(harness.authorization.current())
            harness.assertListenerClosed(
                "TVLINK-RED:main_to_settings_retains_live_session_until_last_host_stops",
            )
        }
    }

    @Test
    fun receiver_background_stop_closes_live_session_and_listener() {
        Harness(folder.newFolder()).use { harness ->
            val main = Any()
            harness.startMain(main)
            harness.establishPinned().use { established ->
                harness.gate.stopped(main)
                assertEquals(1, harness.stops.get())
                established.assertClosed(
                    "TVLINK-RED:receiver_background_stop_closes_live_session_and_listener",
                )
            }
            assertNull(harness.authorization.current())
            // Listener is gone too: a new connection to the old port is refused.
            harness.assertListenerClosed(
                "TVLINK-RED:receiver_background_stop_closes_live_session_and_listener",
            )
        }
    }

    @Test
    fun same_trusted_phone_re_pair_emits_pairing_success_without_count_change() {
        Harness(folder.newFolder()).use { harness ->
            val events = CopyOnWriteArrayList<Pair<String, String>>()
            val paired = CountDownLatch(1)
            val listener = harness.state.addPairingSuccessListener { peerId, name ->
                events += peerId to name
                paired.countDown()
            }
            try {
                harness.startMain(Any())
                harness.pairTrustedPhone()
                assertTrue("Pairing success event missing", paired.await(3, TimeUnit.SECONDS))
                assertEquals(listOf("phone-1" to "Phone"), events)
                assertEquals(1, harness.state.peers().size)
                assertEquals("phone-1", harness.state.peers().single().deviceId)
            } finally {
                listener.close()
            }
        }
    }

    @Test
    fun receiver_runtime_wiring_reaches_foreground_gate_and_stop() {
        // TvLink itself is Android-bound; assert the injected seams it uses
        // are the ones exercised above (gate callbacks + bridge stop/fence).
        val dir = File("src/main/java/com/lagradost/cloudstream3/tvlink")
        val app = File(dir, "TvLink.kt").readText()
        val service = File(dir, "TvLinkService.kt").readText()
        val marker = "TVLINK-RED:receiver_runtime_wiring_reaches_foreground_gate_and_stop"
        val stopReceiverService = Regex("""fun stopReceiverService\(\)\s*\{([^}]*)\}""")
            .find(app)?.groupValues?.get(1)
        assertNotNull(marker, stopReceiverService)
        val requestStop = Regex("""fun requestStop\([^)]*\)\s*\{([^}]*)\}""")
            .find(service)?.groupValues?.get(1)
        assertNotNull(marker, requestStop)
        val stopBody = requireNotNull(stopReceiverService)
        val requestStopBody = requireNotNull(requestStop)
        val fenceIndex = stopBody.indexOf("receiverAuthorization.fence()")
        val requestStopIndex = stopBody.indexOf("TvLinkReceiverBridge.requestStop(")
        assertTrue(
            marker,
            app.contains("receiverAuthorization.authorizeMain()") &&
                app.contains("receiverGate.started(activity, host, receiverAuthorized(host))") &&
                app.contains("receiverGate.stopped(activity)") &&
                app.contains("receiverGate.fenceAuthorization()") &&
                app.contains("receiverAuthorization.current() != null") &&
                app.contains("startReceiver = { startReceiverService() }") &&
                app.contains("stopReceiver = { stopReceiverService() }") &&
                app.contains("TvLinkReceiverBridge.requestStart(context)") &&
                service.contains("startReceiverServiceRuntime(") &&
                service.contains("current?.stop()") &&
                fenceIndex >= 0 &&
                requestStopIndex > fenceIndex &&
                requestStopBody.indexOf("runtime?.stop()") >= 0,
        )
    }

    private class Harness(directory: File) : AutoCloseable {
        val state = observeTvLinkState(TvLinkStateStore(directory))
        val authorization = receiverLiveAuthorization()
        val dispatches = AtomicInteger()
        val stops = AtomicInteger()
        private val clock = SocketTestScheduler(clock = System::nanoTime)
        private val listenerPort = CompletableFuture<Int>()
        private val executor: ExecutorService = Executors.newFixedThreadPool(2)
        private val phoneExecutor: ExecutorService = Executors.newCachedThreadPool()
        private var runtimeRef: TvLinkReceiverRuntime? = null

        // Same composition TvLink uses: gate stop fences live authorization,
        // then stops the receiver runtime. Gate start starts the runtime.
        val gate = receiverForeground(
            isMainThread = { true },
            startReceiver = { runtimeRef?.start() },
            invalidatePairingOffer = { runtimeRef?.invalidateOffer() },
            stopReceiver = {
                stops.incrementAndGet()
                authorization.fence()
                runtimeRef?.stop()
            },
        )

        val runtime: TvLinkReceiverRuntime = TvLinkReceiverRuntime(
            state, noise, PairingWindow(), authorization, stopReceiver = {},
            publishError = { listenerPort.completeExceptionally(it) },
            connectionListenerForTest = { handle ->
                bindTvLinkReceiver({ loopback }, 0, scheduler = clock, executor = executor, allowLoopbackForTest = true, onConnection = handle)
                    .also { listenerPort.complete(it.localPort) }
            },
            dispatchAuthorizationForTest = { isPinned ->
                val gate = receiverDispatchAuthorization(isPinned)
                object : ReceiverDispatchAuthorization by gate {
                    override fun dispatch(session: Any, action: () -> Unit): Boolean {
                        dispatches.incrementAndGet()
                        return gate.dispatch(session, action)
                    }
                }
            },
        ).also { runtimeRef = it }

        init {
            state.trustPeer(TvLinkPeer("phone-1", "Phone", QualifiedIdentityPublicKey.publicKey(phoneKey)))
        }

        fun startMain(main: Any) {
            authorization.authorizeMain()
            gate.started(main, ReceiverHost.MAIN, authorized = true)
        }

        fun port(): Int = listenerPort.get(3, TimeUnit.SECONDS)

        /** Runs an authenticated XXpsk3 pairing for the already-trusted phone static key. */
        fun pairTrustedPhone() {
            runtime.setPairingScreenVisible(true)
            val offer = requireNotNull(runtime.issuePairingOffer())
            val psk = offer.token
            val kid = MessageDigest.getInstance("SHA-256")
                .digest(QualifiedIdentityPublicKey.publicKey(tvKey))
                .copyOf(16)
            val phone = connectTvLinkSocket(loopback, port(), clock)
            val reader = phoneExecutor.submit<InboundEnd> { phone.runReceiver() }
            var exchange: DefaultPhonePairingExchange? = null
            var transport: NoiseTransport? = null
            try {
                val client = DefaultPhonePairingExchange(pairingSource(phoneKey), psk, kid)
                exchange = client
                phone.send(client.firstMessage())
                val step = client.finish(requireNotNull(phone.take()))
                transport = step.transport
                phone.send(step.finalMessage)
                transport.readMessage(requireNotNull(phone.take()))
                phone.completeHandshake()
            } finally {
                transport?.close()
                exchange?.close()
                phone.close()
                reader.get(3, TimeUnit.SECONDS)
            }
        }

        /** One pinned-IK attempt; true only if an authenticated Hello arrives. */
        fun attemptPinnedIk(): Boolean {
            val established = try {
                establishPinned()
            } catch (_: Exception) {
                return false
            }
            established.use { return true }
        }

        fun assertListenerClosed(marker: String) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(loopback, port()), 1_000)
                }
                fail(marker)
            } catch (_: ConnectException) {
                // Expected once the receiver has stopped its listener.
            }
        }

        fun establishPinned(): Established {
            val phone = connectTvLinkSocket(loopback, port(), clock)
            val reader = phoneExecutor.submit<InboundEnd> { phone.runReceiver() }
            var reconnect: PinnedIkReconnect? = null
            var handshake: NoiseHandshake? = null
            try {
                val activeReconnect = PinnedIkReconnect(phoneKey, QualifiedIdentityPublicKey.publicKey(tvKey))
                reconnect = activeReconnect
                val activeHandshake = activeReconnect.newPhoneHandshake(FIXTURE_PROLOGUE)
                handshake = activeHandshake
                phone.send(activeHandshake.writeMessage(ByteArray(0)))
                activeHandshake.readMessage(requireNotNull(phone.take()))
                val transport = activeHandshake.toTransport()
                try {
                    transport.readMessage(requireNotNull(phone.take()))
                    phone.completeHandshake()
                } catch (failure: Throwable) {
                    transport.close()
                    throw failure
                }
                return Established(phone, transport, reader, activeHandshake, activeReconnect)
            } catch (failure: Throwable) {
                try {
                    reconnect?.close()
                } catch (_: Exception) {
                    // Preserve the establishment failure.
                }
                try {
                    handshake?.close()
                } catch (_: Exception) {
                    // Preserve the establishment failure.
                }
                phone.close()
                try {
                    reader.get(3, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    // Cleanup wait is bounded and must not mask the failure.
                }
                throw failure
            }
        }

        override fun close() {
            try {
                runtime.stop()
            } finally {
                executor.shutdownNow()
                phoneExecutor.shutdownNow()
            }
        }
    }

    private class Established(
        val phone: TvLinkSocket,
        val transport: NoiseTransport,
        val reader: Future<InboundEnd>,
        private val handshake: NoiseHandshake,
        private val reconnect: PinnedIkReconnect,
    ) : AutoCloseable {
        fun sendBye() {
            val bye = WireCodec.encode(WireCodec.byeEnvelope(Bye("closed"), 1)).encodeToByteArray()
            phone.send(transport.writeMessage(bye))
        }

        fun assertClosed(marker: String) {
            try {
                assertEquals(marker, InboundEnd.PEER_EOF, reader.get(3, TimeUnit.SECONDS))
            } catch (timeout: TimeoutException) {
                throw AssertionError(marker, timeout)
            }
        }

        override fun close() {
            transport.close()
            handshake.close()
            reconnect.close()
            phone.close()
            reader.get(3, TimeUnit.SECONDS)
        }
    }

    private companion object {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val phoneKey = ByteArray(32) { (it + 1).toByte() }
        val tvKey = ByteArray(32) { (it + 33).toByte() }
        val FIXTURE_PROLOGUE = "TV Link dispatch fixture".encodeToByteArray()
        fun pairingSource(key: ByteArray) = PairingHandshakeSource { role, psk ->
            requireNotNull(NoiseEngineFactory.create("Noise_XXpsk3_25519_ChaChaPoly_SHA256"))
                .newHandshake(role, FIXTURE_PROLOGUE, key, preSharedKeys = listOf(psk))
        }

        val noise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = requireNotNull(NoiseEngineFactory.create(protocolName))
                .newHandshake(role, FIXTURE_PROLOGUE, tvKey, preSharedKeys = preSharedKeys)
        }
    }
}
