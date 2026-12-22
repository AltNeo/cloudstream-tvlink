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
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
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
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun receiver_rejects_pinned_peer_without_main_authorization_then_accepts_after_fresh_main() {
        Harness(folder.newFolder()).use { harness ->
            // Cold-restored Settings in a fresh process: receiver may run,
            // but no Main has authorized admissions in this process yet.
            harness.runtime.start()
            assertNull(harness.authorization.current())
            assertFalse(
                "TVLINK-RED:receiver_rejects_pinned_peer_without_main_authorization_then_accepts_after_fresh_main",
                harness.attemptPinnedIk(),
            )
            // Rejection must not mutate trust.
            assertNotNull(harness.state.peer("phone-1"))

            harness.authorization.authorizeMain()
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
            // Listener is gone too: a new connection to the old port is refused.
            try {
                Socket(loopback, harness.port()).close()
                fail("TVLINK-RED:receiver_background_stop_closes_live_session_and_listener")
            } catch (_: ConnectException) {
                // Expected once the background stop has closed the listener.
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
        assertTrue(
            "TVLINK-RED:receiver_runtime_wiring_reaches_foreground_gate_and_stop",
            app.contains("receiverAuthorization.authorizeMain()") &&
                app.contains("receiverGate.started(activity, host, receiverAuthorized(host))") &&
                app.contains("receiverAuthorization.current() != null") &&
                Regex("""fun stopReceiverService\(\)[\s\S]*?receiverAuthorization\.fence\(\)[\s\S]*?requestStop""")
                    .containsMatchIn(app) &&
                service.contains("runtime?.stop()"),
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

        /** One pinned-IK attempt; true only if an authenticated Hello arrives. */
        fun attemptPinnedIk(): Boolean = try {
            establishPinned().use { it.transport.readMessage(requireNotNull(it.phone.take())).isNotEmpty() }
        } catch (_: Exception) {
            false
        }

        fun establishPinned(): Established {
            val phone = connectTvLinkSocket(loopback, port(), clock)
            val reader = phoneExecutor.submit<InboundEnd> { phone.runReceiver() }
            val reconnect = PinnedIkReconnect(phoneKey, QualifiedIdentityPublicKey.publicKey(tvKey))
            val handshake = reconnect.newPhoneHandshake(FIXTURE_PROLOGUE)
            try {
                phone.send(handshake.writeMessage(ByteArray(0)))
                handshake.readMessage(requireNotNull(phone.take()))
                val transport = handshake.toTransport()
                try {
                    transport.readMessage(requireNotNull(phone.take()))
                    phone.completeHandshake()
                } catch (failure: Throwable) {
                    transport.close()
                    throw failure
                }
                return Established(phone, transport, reader, handshake, reconnect)
            } catch (failure: Throwable) {
                reconnect.close()
                handshake.close()
                phone.close()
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
