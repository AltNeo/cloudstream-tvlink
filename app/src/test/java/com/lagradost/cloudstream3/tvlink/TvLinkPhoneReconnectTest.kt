package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.DefaultTvPairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import com.lagradost.cloudstream3.lanlink.transport.FrameSink
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TvLinkPhoneReconnectTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun pinned_ik_reconnect_authenticates_hello_and_retains_live_session(): Unit = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val server = ReconnectServer()
        val runtime = runtime(state)
        try {
            val endpoint = server.endpoint()
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = endpoint.text(), grants = setOf("play")))
            assertTrue(withTimeout(4_000) { runtime.reconnectSaved("tv-1") })
            assertEquals(TvLinkPhoneStatus.READY, runtime.phoneState.value.status)
            assertEquals("tv-1", runtime.phoneState.value.peerId)
            assertEquals(endpoint, runtime.phoneState.value.endpoint)
            assertEquals(1, server.accepted.get())
            val persisted = requireNotNull(TvLinkStateStore(directory).peer("tv-1"))
            assertArrayEquals(tvPublic, persisted.staticPublicKey)
            assertEquals(endpoint.text(), persisted.endpoint)
            assertEquals(setOf("play"), persisted.grants)
            assertEquals(1, state.pairedPeerCount.value)
            runtime.close()
            waitUntil { server.closedCount.get() >= 1 }
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun reconnect_falls_back_from_bad_endpoint_to_nsd_hint(): Unit = runBlocking {
        val store = TvLinkStateStore(folder.newFolder())
        val state = observeTvLinkState(store)
        val hints = discoveryEndpointHints().also { it.setActive(true) }
        val server = ReconnectServer()
        val runtime = runtime(state, hints = hints)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, grants = setOf("play")))
            hints.resolved("Living Room TV", listOf(server.endpoint()))
            val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
            assertTrue(withTimeout(5_000) {
                runtime.reconnect("tv-1", ManualEndpoint("127.0.0.1", closedPort))
            })
            assertEquals(TvLinkPhoneStatus.READY, runtime.phoneState.value.status)
            assertEquals(server.endpoint(), requireNotNull(state.peer("tv-1")).endpoint?.let {
                com.lagradost.cloudstream3.lanlink.discovery.DefaultManualEndpointParser.parse(it)
            })
            assertEquals(1, server.accepted.get())
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun reconnect_rejects_bad_hello_without_ready_or_endpoint_persist_and_never_adds_trust(): Unit = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val hints = discoveryEndpointHints().also { it.setActive(true) }
        val server = ReconnectServer(helloDeviceId = "other-tv")
        val runtime = runtime(state, hints = hints)
        try {
            val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
            val previousEndpoint = "127.0.0.1:$closedPort"
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = previousEndpoint))
            hints.resolved("Den TV", listOf(server.endpoint()))
            assertFalse(withTimeout(5_000) { runtime.reconnectSaved("tv-1") })
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
            assertEquals(previousEndpoint, requireNotNull(state.peer("tv-1")).endpoint)
            assertFalse(withTimeout(3_000) { runtime.reconnect("missing-tv", server.endpoint()) })
            assertNull(state.peer("missing-tv"))
            assertEquals(1, state.peers().size)
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun background_hold_keeps_session_and_release_while_backgrounded_drops_it(): Unit = runBlocking {
        val state = observeTvLinkState(TvLinkStateStore(folder.newFolder()))
        val server = ReconnectServer()
        val runtime = runtime(state, initialRetryMillis = 25, maxRetryMillis = 80)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = server.endpoint().text()))
            runtime.setForeground(true)
            waitUntil { runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
            runtime.setBackgroundHold(true)
            runtime.setForeground(false)
            Thread.sleep(300)
            assertEquals(TvLinkPhoneStatus.READY, runtime.phoneState.value.status)
            assertEquals(0, server.closedCount.get())
            runtime.setBackgroundHold(false)
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
            waitUntil { server.closedCount.get() >= 1 }
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun background_hold_reconnects_after_link_loss_while_backgrounded(): Unit = runBlocking {
        val state = observeTvLinkState(TvLinkStateStore(folder.newFolder()))
        val server = ReconnectServer()
        val runtime = runtime(state, initialRetryMillis = 25, maxRetryMillis = 80)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = server.endpoint().text()))
            runtime.setForeground(true)
            waitUntil { runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
            runtime.setBackgroundHold(true)
            runtime.setForeground(false)
            server.dropConnection()
            waitUntil { server.accepted.get() >= 2 && runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun network_change_replaces_a_stale_live_session_at_once(): Unit = runBlocking {
        val state = observeTvLinkState(TvLinkStateStore(folder.newFolder()))
        val server = ReconnectServer()
        val runtime = runtime(state, initialRetryMillis = 25, maxRetryMillis = 80)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = server.endpoint().text()))
            runtime.setForeground(true)
            waitUntil { runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
            assertEquals(1, server.accepted.get())
            runtime.onNetworkChanged(replaceLive = false) // same network: live session is kept
            Thread.sleep(150)
            assertEquals(1, server.accepted.get())
            runtime.onNetworkChanged(replaceLive = true)
            waitUntil { server.accepted.get() >= 2 && runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun foreground_lifecycle_disconnects_unavailable_and_reconnects_saved_peer(): Unit = runBlocking {
        val store = TvLinkStateStore(folder.newFolder())
        val state = observeTvLinkState(store)
        val server = ReconnectServer()
        val runtime = runtime(state, initialRetryMillis = 25, maxRetryMillis = 80)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = server.endpoint().text()))
            runtime.setForeground(true)
            waitUntil { runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
            assertEquals(1, server.accepted.get())
            runtime.setForeground(false)
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
            waitUntil { server.closedCount.get() >= 1 }
            runtime.setForeground(true)
            waitUntil { runtime.phoneState.value.status == TvLinkPhoneStatus.READY }
            assertTrue(server.accepted.get() >= 2)
        } finally {
            runtime.close()
            server.close()
        }
    }

    @Test
    fun forget_during_reconnect_cancels_and_prevents_stale_readiness(): Unit = runBlocking {
        val store = TvLinkStateStore(folder.newFolder())
        val state = observeTvLinkState(store)
        val server = ReconnectServer()
        server.responseGate = CountDownLatch(1)
        val runtime = runtime(state)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = server.endpoint().text()))
            val pending = async(Dispatchers.IO) { runtime.reconnectSaved("tv-1") }
            assertTrue(server.firstMessage.await(3, TimeUnit.SECONDS))
            assertTrue(withTimeout(3_000) { runtime.forgetPeer("tv-1") })
            assertNull(state.peer("tv-1"))
            server.responseGate?.countDown()
            assertFalse(withTimeout(4_000) { pending.await() })
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
            assertNull(runtime.phoneState.value.peerId)
            assertNull(state.peer("tv-1"))
        } finally {
            server.responseGate?.countDown()
            runtime.close()
            server.close()
        }
    }

    @Test
    fun close_during_reconnect_and_live_session_close_cancel_cleanly(): Unit = runBlocking {
        val store = TvLinkStateStore(folder.newFolder())
        val state = observeTvLinkState(store)
        val server = ReconnectServer()
        server.responseGate = CountDownLatch(1)
        val runtime = runtime(state)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = server.endpoint().text()))
            val pending = async(Dispatchers.IO) { runtime.reconnectSaved("tv-1") }
            assertTrue(server.firstMessage.await(3, TimeUnit.SECONDS))
            runtime.close()
            server.responseGate?.countDown()
            assertFalse(withTimeout(4_000) { pending.await() })
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
        } finally {
            server.responseGate?.countDown()
            runtime.close()
            server.close()
        }

        val liveServer = ReconnectServer()
        val liveRuntime = runtime(state)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = liveServer.endpoint().text()))
            assertTrue(withTimeout(4_000) { liveRuntime.reconnectSaved("tv-1") })
            liveRuntime.close()
            waitUntil { liveServer.closedCount.get() >= 1 }
            assertEquals(TvLinkPhoneStatus.UNAVAILABLE, liveRuntime.phoneState.value.status)
        } finally {
            liveRuntime.close()
            liveServer.close()
        }
    }

    @Test
    fun replacing_a_live_session_ignores_the_stale_session_close_callback(): Unit = runBlocking {
        val store = TvLinkStateStore(folder.newFolder())
        val state = observeTvLinkState(store)
        val first = ReconnectServer()
        val second = ReconnectServer()
        val runtime = runtime(state)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic, endpoint = first.endpoint().text()))
            assertTrue(withTimeout(4_000) { runtime.reconnectSaved("tv-1") })
            assertTrue(withTimeout(4_000) { runtime.reconnect("tv-1", second.endpoint()) })
            waitUntil { first.closedCount.get() >= 1 }
            assertEquals(TvLinkPhoneStatus.READY, runtime.phoneState.value.status)
            assertEquals(second.endpoint(), runtime.phoneState.value.endpoint)
            second.dropConnection()
            waitUntil { runtime.phoneState.value.status == TvLinkPhoneStatus.UNAVAILABLE }
            assertEquals("tv-1", runtime.phoneState.value.peerId)
        } finally {
            runtime.close()
            first.close()
            second.close()
        }
    }

    @Test
    fun pairing_rejects_device_id_static_key_collision_without_overwriting_trust(): Unit = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val existingKey = ByteArray(32) { (it + 1).toByte() }
        val existingPublic = QualifiedIdentityPublicKey.publicKey(existingKey)
        val existing = TvLinkPeer(
            deviceId = "tv-1",
            name = "Old TV",
            staticPublicKey = existingPublic,
            endpoint = "192.0.2.10:46910",
            grants = setOf("play"),
        )
        state.trustPeer(existing)
        val serverKey = ByteArray(32) { (it + 33).toByte() }
        val serverPublic = QualifiedIdentityPublicKey.publicKey(serverKey)
        val window = PairingWindow(nowMillis = { 1_000L }, monotonicMillis = { 1_000L })
        val psk = window.issue().token
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, loopback).use { serverSocket ->
                serverSocket.soTimeout = 3_000
                val invite = inviteFor(serverSocket.localPort, psk, serverPublic)
                val serverTask = worker.submit {
                    serverSocket.accept().use { socket ->
                        socket.soTimeout = 3_000
                        DefaultTvPairingExchange(pairingSource(serverKey), psk, window).use { exchange ->
                            val first = requireNotNull(socket.readFrame())
                            socket.writeFrame(exchange.respond(first))
                            val final = requireNotNull(socket.readFrame())
                            val step = exchange.finish(final)
                            try {
                                val hello = Hello(
                                    "tv-1",
                                    "Colliding TV",
                                    "1",
                                    WireCodec.SUPPORTED_PROTOCOL_MAJOR,
                                    emptyList(),
                                )
                                socket.writeFrame(step.transport.writeMessage(
                                    WireCodec.encode(WireCodec.helloEnvelope(hello, 0L)).encodeToByteArray(),
                                ))
                                readUntilEof(socket)
                            } finally {
                                step.transport.close()
                            }
                        }
                    }
                }
                val runtime = runtime(state, store = store)
                try {
                    assertNull(withTimeout(4_000) { runtime.pair(invite) })
                    assertEquals(TvLinkPhoneStatus.UNAVAILABLE, runtime.phoneState.value.status)
                    val preserved = requireNotNull(state.peer("tv-1"))
                    assertArrayEquals(existingPublic, preserved.staticPublicKey)
                    assertEquals("Old TV", preserved.name)
                    assertEquals("192.0.2.10:46910", preserved.endpoint)
                    assertEquals(setOf("play"), preserved.grants)
                    assertEquals(1, state.pairedPeerCount.value)
                    val persisted = requireNotNull(TvLinkStateStore(directory).peer("tv-1"))
                    assertArrayEquals(existingPublic, persisted.staticPublicKey)
                    runtime.close()
                    serverTask.get(4, TimeUnit.SECONDS)
                } finally {
                    runtime.close()
                    invite.close()
                }
            }
        } finally {
            worker.shutdownNow()
            window.close()
            psk.fill(0)
        }
    }

    @Test
    fun reconnect_retry_is_bounded_from_one_to_thirty_seconds_and_rejects_non_numeric_endpoints(): Unit = runBlocking {
        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L),
            (0..7).map { tvLinkRetryDelayMillis(it) },
        )
        val store = TvLinkStateStore(folder.newFolder())
        val state = observeTvLinkState(store)
        val runtime = runtime(state)
        try {
            state.trustPeer(TvLinkPeer("tv-1", "Den TV", tvPublic))
            assertFalse(runtime.connectManual("tv-1", "tv.example:46910"))
            assertFalse(runtime.reconnect("tv-1", ManualEndpoint("192.0.2.20", 0)))
            var closed = false
            val badInvite = object : PairingInvite {
                override val host = "tv.example"
                override val port = 46910
                override val keyId = ByteArray(16)
                override val secret = ByteArray(32)
                override val expiresAtMillis = 2_000L
                override val name = "TV"
                override fun close() {
                    closed = true
                    secret.fill(0)
                    keyId.fill(0)
                }
            }
            assertNull(withTimeout(2_000) { runtime.pair(badInvite) })
        } finally {
            runtime.close()
        }
    }

    private fun runtime(
        state: ObservedTvLinkState,
        store: TvLinkStateStore? = null,
        hints: DiscoveryEndpointHints = discoveryEndpointHints(),
        initialRetryMillis: Long = 1_000L,
        maxRetryMillis: Long = 30_000L,
    ): TvLinkPhoneRuntime = productionTvLinkPhoneRuntime(
        state = state,
        noise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = if (store != null) {
                store.createReceiverHandshake(protocolName, role, prologue, preSharedKeys)
            } else {
                error("Pairing is not expected in reconnect fixtures")
            }
        },
        discoveryHints = hints,
        initialRetryMillis = initialRetryMillis,
        maxRetryMillis = maxRetryMillis,
    )

    private fun waitUntil(timeoutMillis: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!condition()) {
            if (System.nanoTime() >= deadline) {
                throw AssertionError("Timed out waiting for condition")
            }
            Thread.sleep(10)
        }
    }

    private fun inviteFor(port: Int, psk: ByteArray, tvPublic: ByteArray): PairingInvite = requireNotNull(
        DefaultPairingUriCodec.parse(
            "cstvlink://pair?h=127.0.0.1&p=$port&kid=${keyIdOf(tvPublic).toHex()}" +
                "&psk=${psk.toHex()}&exp=2000&n=Colliding%20TV",
            nowMillis = 1_000,
        ),
    )

    private fun pairingSource(key: ByteArray) = PairingHandshakeSource { role, psk ->
        requireNotNull(NoiseEngineFactory.create("Noise_XXpsk3_25519_ChaChaPoly_SHA256"))
            .newHandshake(role, PAIRING_PROLOGUE, key, preSharedKeys = listOf(psk))
    }

    private fun keyIdOf(publicKey: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(publicKey).copyOf(16)

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private inner class ReconnectServer(
        private val helloDeviceId: String = "tv-1",
    ) : AutoCloseable {
        private val server = ServerSocket(0, 10, loopback)
        private val executor = Executors.newCachedThreadPool()
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val accepted = AtomicInteger()
        val closedCount = AtomicInteger()
        val firstMessage = CountDownLatch(1)
        @Volatile var responseGate: CountDownLatch? = null

        init {
            executor.submit { acceptLoop() }
        }

        fun endpoint() = ManualEndpoint("127.0.0.1", server.localPort)

        fun dropConnection() {
            sockets.forEach { runCatching { it.close() } }
        }

        private fun acceptLoop() {
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    return
                }
                accepted.incrementAndGet()
                sockets += socket
                executor.submit { handle(socket) }
            }
        }

        private fun handle(socket: Socket) {
            var handshake: NoiseHandshake? = null
            var transport: NoiseTransport? = null
            try {
                socket.soTimeout = 5_000
                val first = socket.readFrame() ?: return
                firstMessage.countDown()
                responseGate?.await(5, TimeUnit.SECONDS)
                val hs = requireNotNull(NoiseEngineFactory.create(RECONNECT_PROTOCOL))
                    .newHandshake(NoiseRole.RESPONDER, RECONNECT_PROLOGUE, tvKey)
                handshake = hs
                hs.readMessage(first)
                val phoneStatic = hs.authenticatedInitiatorStaticPublicKeyForLookup() ?: return
                hs.requireRemoteStaticPublicKey(phoneStatic)
                socket.writeFrame(hs.writeMessage(ByteArray(0)))
                val negotiated = hs.toTransport()
                transport = negotiated
                val hello = Hello(
                    helloDeviceId,
                    "Den TV",
                    "1",
                    WireCodec.SUPPORTED_PROTOCOL_MAJOR,
                    emptyList(),
                )
                socket.writeFrame(negotiated.writeMessage(
                    WireCodec.encode(WireCodec.helloEnvelope(hello, 0L)).encodeToByteArray(),
                ))
                readUntilEof(socket)
                closedCount.incrementAndGet()
            } catch (_: Exception) {
                // The phone may cancel or close a provisional session at any point.
            } finally {
                try { handshake?.close() } catch (_: Exception) {}
                try { transport?.close() } catch (_: Exception) {}
                runCatching { socket.close() }
                sockets.remove(socket)
            }
        }

        override fun close() {
            running.set(false)
            dropConnection()
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    private companion object {
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val tvKey = ByteArray(32) { (it + 33).toByte() }
        val tvPublic = QualifiedIdentityPublicKey.publicKey(tvKey)
        const val RECONNECT_PROTOCOL = "Noise_IK_25519_ChaChaPoly_SHA256"
        const val PAIRING_PROTOCOL = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        val RECONNECT_PROLOGUE = "TV Link reconnect".encodeToByteArray()
        val PAIRING_PROLOGUE = "TV Link pairing".encodeToByteArray()
    }
}

private fun Socket.readFrame(): ByteArray? = FrameCodec.read(inputStream::read)

private fun Socket.writeFrame(bytes: ByteArray) {
    val output = outputStream
    FrameCodec.write(FrameSink { source, offset, length ->
        output.write(source, offset, length)
        length
    }, bytes)
}

private fun readUntilEof(socket: Socket) {
    val input = socket.getInputStream()
    val buffer = ByteArray(64)
    while (input.read(buffer) != -1) {
        // Drain until the phone closes the socket.
    }
}

private fun ManualEndpoint.text(): String =
    if (host.contains(':')) "[$host]:$port" else "$host:$port"
