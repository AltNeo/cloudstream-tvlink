package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.DefaultTvPairingExchange
import com.lagradost.cloudstream3.lanlink.pairing.PairingHandshakeSource
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Lifecycle
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.transport.FrameCodec
import com.lagradost.cloudstream3.lanlink.transport.FrameSink
import com.lagradost.cloudstream3.lanlink.wire.Bye
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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

class TvLinkPhoneRuntimeTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun phone_pairing_persists_peer_only_after_authenticated_hello_acknowledgement() = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val actions = productionActions(state, store)
        val window = testWindow()
        val psk = window.issue().token
        val finalReceived = CompletableDeferred<Unit>()
        val sendAck = CompletableFuture<Unit>()
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 3_000
                val invite = inviteFor(server.localPort, psk)
                try {
                    val serverTask = worker.submit {
                        server.accept().use { socket ->
                            socket.soTimeout = 3_000
                            DefaultTvPairingExchange(tvSource(), psk, window).use { exchange ->
                                val first = requireNotNull(socket.readFrame())
                                socket.writeFrame(exchange.respond(first))
                                val final = requireNotNull(socket.readFrame())
                                val step = exchange.finish(final)
                                try {
                                    finalReceived.complete(Unit)
                                    sendAck.get(3, TimeUnit.SECONDS)
                                    val acknowledgement = step.transport.writeMessage(
                                        WireCodec.encode(
                                            WireCodec.helloEnvelope(tvHello, 0L),
                                        ).encodeToByteArray(),
                                    )
                                    socket.writeFrame(acknowledgement)
                                    readUntilEof(socket)
                                } finally {
                                    step.transport.close()
                                }
                            }
                        }
                    }

                    val pairing = async(Dispatchers.IO) { actions.pair(invite) }
                    withTimeout(3_000) { finalReceived.await() }
                    assertFalse(pairing.isCompleted)
                    assertTrue(state.peers().isEmpty())
                    assertEquals(0, state.pairedPeerCount.value)
                    assertTrue(TvLinkStateStore(directory).peers().isEmpty())

                    sendAck.complete(Unit)
                    assertEquals(tvHello.deviceId, withTimeout(4_000) { pairing.await() })
                    assertEquals(TvLinkPhoneStatus.READY, actions.phoneState.value.status)
                    assertEquals(tvHello.deviceId, actions.phoneState.value.peerId)

                    val persisted = requireNotNull(TvLinkStateStore(directory).peer(tvHello.deviceId))
                    assertArrayEquals(tvPublic, persisted.staticPublicKey)
                    assertEquals(tvHello.name, persisted.name)
                    assertEquals("127.0.0.1:${server.localPort}", persisted.endpoint)
                    assertEquals(TvLinkPeer.DEFAULT_GRANTS, persisted.grants)
                    assertEquals(1, state.pairedPeerCount.value)
                    assertArrayEquals(tvPublic, requireNotNull(state.peer(tvHello.deviceId)).staticPublicKey)
                    actions.close()
                    serverTask.get(4, TimeUnit.SECONDS)
                    assertEquals(TvLinkPhoneStatus.UNAVAILABLE, actions.phoneState.value.status)
                } finally {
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
    fun phone_pairing_rejects_failed_acknowledgements_without_persisting_trust() = runBlocking {
        for (badAck in BadAck.entries) {
            val directory = folder.newFolder()
            val store = TvLinkStateStore(directory)
            val state = observeTvLinkState(store)
            val actions = productionActions(state, store)
            val window = testWindow()
            val psk = window.issue().token
            val serverClosed = CompletableDeferred<Unit>()
            val worker = Executors.newSingleThreadExecutor()
            try {
                ServerSocket(0, 1, loopback).use { server ->
                    server.soTimeout = 3_000
                    val invite = inviteFor(server.localPort, psk)
                    try {
                        val serverTask = worker.submit {
                            try {
                                server.accept().use { socket ->
                                    socket.soTimeout = 3_000
                                    DefaultTvPairingExchange(tvSource(), psk, window).use { exchange ->
                                        val first = requireNotNull(socket.readFrame())
                                        socket.writeFrame(exchange.respond(first))
                                        val final = requireNotNull(socket.readFrame())
                                        val step = exchange.finish(final)
                                        try {
                                            val plaintext = when (badAck) {
                                                BadAck.BYE -> WireCodec.encode(
                                                    WireCodec.byeEnvelope(Bye("rejected"), 1L),
                                                ).encodeToByteArray()
                                                BadAck.UNAUTHENTICATED -> {
                                                    WireCodec.encode(
                                                        WireCodec.helloEnvelope(tvHello, 0L),
                                                    ).encodeToByteArray()
                                                }
                                            }
                                            val sealed = step.transport.writeMessage(plaintext)
                                            if (badAck == BadAck.UNAUTHENTICATED) {
                                                sealed[0] = (sealed[0].toInt() xor 1).toByte()
                                            }
                                            socket.writeFrame(sealed)
                                            readUntilEof(socket)
                                        } finally {
                                            step.transport.close()
                                        }
                                    }
                                }
                            } finally {
                                serverClosed.complete(Unit)
                            }
                        }

                        assertNull(actions.pair(invite))
                        actions.close()
                        serverTask.get(4, TimeUnit.SECONDS)
                        withTimeout(3_000) { serverClosed.await() }
                        assertTrue(state.peers().isEmpty())
                        assertEquals(0, state.pairedPeerCount.value)
                        assertTrue(TvLinkStateStore(directory).peers().isEmpty())
                    } finally {
                        invite.close()
                    }
                }
            } finally {
                worker.shutdownNow()
                window.close()
                psk.fill(0)
            }
        }
    }

    @Test
    fun phone_pairing_cancellation_closes_provisional_resources_without_trust() = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val actions = productionActions(state, store)
        val window = testWindow()
        val psk = window.issue().token
        val finalReceived = CompletableDeferred<Unit>()
        val serverClosed = CompletableDeferred<Unit>()
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 3_000
                val invite = inviteFor(server.localPort, psk)
                try {
                    val serverTask = worker.submit {
                        try {
                            server.accept().use { socket ->
                                socket.soTimeout = 3_000
                                DefaultTvPairingExchange(tvSource(), psk, window).use { exchange ->
                                    val first = requireNotNull(socket.readFrame())
                                    socket.writeFrame(exchange.respond(first))
                                    val final = requireNotNull(socket.readFrame())
                                    val step = exchange.finish(final)
                                    try {
                                        finalReceived.complete(Unit)
                                        readUntilEof(socket)
                                        serverClosed.complete(Unit)
                                    } finally {
                                        step.transport.close()
                                    }
                                }
                            }
                        } catch (failure: Throwable) {
                            serverClosed.completeExceptionally(failure)
                            throw failure
                        }
                    }

                    val pairing = async(Dispatchers.IO) { actions.pair(invite) }
                    withTimeout(3_000) { finalReceived.await() }
                    assertFalse(pairing.isCompleted)
                    assertTrue(state.peers().isEmpty())
                    assertEquals(0, state.pairedPeerCount.value)

                    withTimeout(3_000) { pairing.cancelAndJoin() }
                    assertTrue(pairing.isCancelled)
                    actions.close()
                    withTimeout(4_000) { serverClosed.await() }
                    serverTask.get(4, TimeUnit.SECONDS)

                    assertTrue(state.peers().isEmpty())
                    assertEquals(0, state.pairedPeerCount.value)
                    assertTrue(TvLinkStateStore(directory).peers().isEmpty())
                } finally {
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
    fun first_pair_succeeds_while_count_and_foreground_notifications_fire(): Unit = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val actions = productionActions(state, store)
        val window = testWindow()
        val psk = window.issue().token
        val finalReceived = CompletableDeferred<Unit>()
        val sendAck = CompletableFuture<Unit>()
        val worker = Executors.newSingleThreadExecutor()
        val notifications = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 3_000
                val invite = inviteFor(server.localPort, psk)
                try {
                    val serverTask = worker.submit {
                        server.accept().use { socket ->
                            socket.soTimeout = 3_000
                            DefaultTvPairingExchange(tvSource(), psk, window).use { exchange ->
                                val first = requireNotNull(socket.readFrame())
                                socket.writeFrame(exchange.respond(first))
                                val final = requireNotNull(socket.readFrame())
                                val step = exchange.finish(final)
                                try {
                                    finalReceived.complete(Unit)
                                    sendAck.get(3, TimeUnit.SECONDS)
                                    socket.writeFrame(step.transport.writeMessage(
                                        WireCodec.encode(WireCodec.helloEnvelope(tvHello, 0L)).encodeToByteArray(),
                                    ))
                                    readUntilEof(socket)
                                } finally {
                                    step.transport.close()
                                }
                            }
                        }
                    }
                    val collector = notifications.launch {
                        state.pairedPeerCount.collect { count ->
                            actions.setPairedPeerCount(count)
                            actions.setForeground(true)
                            if (count == 0) actions.setPairedPeerCount(0)
                        }
                    }
                    val owner = TvLink.ForegroundOwner()
                    val active = PhoneHostActiveController(actions, {}, {})
                    owner.lifecycle.addObserver(LifecycleEventObserver { _, _ ->
                        active.update(0, owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    })
                    val pairing = async(Dispatchers.IO) { actions.pair(invite) }
                    withTimeout(3_000) { finalReceived.await() }
                    // Actual shared chain: scanner starts pairing while CREATED, then STARTED and RESUMED.
                    owner.started("activity")
                    owner.resumed("activity")
                    // Repeated lifecycle-style notifications while pairing is in flight.
                    actions.setPairedPeerCount(0)
                    actions.setForeground(true)
                    actions.setForeground(true)
                    actions.setPairedPeerCount(0)
                    assertFalse(pairing.isCompleted)
                    sendAck.complete(Unit)
                    assertEquals(tvHello.deviceId, withTimeout(4_000) { pairing.await() })
                    assertEquals(TvLinkPhoneStatus.READY, actions.phoneState.value.status)
                    assertEquals(tvHello.deviceId, actions.phoneState.value.peerId)
                    assertEquals(1, state.pairedPeerCount.value)
                    assertArrayEquals(tvPublic, requireNotNull(TvLinkStateStore(directory).peer(tvHello.deviceId)).staticPublicKey)
                    collector.cancel()
                    actions.close()
                    serverTask.get(4, TimeUnit.SECONDS)
                } finally {
                    invite.close()
                }
            }
        } finally {
            notifications.cancel()
            actions.close()
            worker.shutdownNow()
            window.close()
            psk.fill(0)
        }
    }

    @Test
    fun genuine_background_during_pairing_cancels_attempt_without_trust(): Unit = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val actions = productionActions(state, store)
        val window = testWindow()
        val psk = window.issue().token
        val finalReceived = CompletableDeferred<Unit>()
        val sendAck = CompletableFuture<Unit>()
        val worker = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 3_000
                val invite = inviteFor(server.localPort, psk)
                try {
                    val serverTask = worker.submit {
                        server.accept().use { socket ->
                            socket.soTimeout = 3_000
                            DefaultTvPairingExchange(tvSource(), psk, window).use { exchange ->
                                val first = requireNotNull(socket.readFrame())
                                socket.writeFrame(exchange.respond(first))
                                val final = requireNotNull(socket.readFrame())
                                val step = exchange.finish(final)
                                try {
                                    finalReceived.complete(Unit)
                                    sendAck.get(3, TimeUnit.SECONDS)
                                    runCatching {
                                        socket.writeFrame(step.transport.writeMessage(
                                            WireCodec.encode(WireCodec.helloEnvelope(tvHello, 0L)).encodeToByteArray(),
                                        ))
                                    }
                                    runCatching { readUntilEof(socket) }
                                } finally {
                                    step.transport.close()
                                }
                            }
                        }
                    }
                    actions.setForeground(true)
                    val owner = TvLink.ForegroundOwner()
                    val active = PhoneHostActiveController(actions, {}, {})
                    owner.lifecycle.addObserver(LifecycleEventObserver { _, _ ->
                        active.update(0, owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
                    })
                    owner.resumed("activity")
                    val pairing = async(Dispatchers.IO) { actions.pair(invite) }
                    withTimeout(3_000) { finalReceived.await() }
                    owner.paused("activity")
                    sendAck.complete(Unit)
                    assertNull(withTimeout(4_000) { pairing.await() })
                    assertEquals(TvLinkPhoneStatus.UNAVAILABLE, actions.phoneState.value.status)
                    assertTrue(state.peers().isEmpty())
                    assertEquals(0, state.pairedPeerCount.value)
                    assertTrue(TvLinkStateStore(directory).peers().isEmpty())
                    serverTask.get(4, TimeUnit.SECONDS)
                } finally {
                    invite.close()
                }
            }
        } finally {
            actions.close()
            worker.shutdownNow()
            window.close()
            psk.fill(0)
        }
    }

    @Test
    fun background_after_trust_returns_persisted_peer_without_ready(): Unit = runBlocking {
        val directory = folder.newFolder()
        val store = TvLinkStateStore(directory)
        val state = observeTvLinkState(store)
        val actions = productionActions(state, store)
        val window = testWindow()
        val psk = window.issue().token
        val worker = Executors.newSingleThreadExecutor()
        val notifications = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 3_000
                val invite = inviteFor(server.localPort, psk)
                try {
                    val serverTask = worker.submit {
                        server.accept().use { socket ->
                            socket.soTimeout = 3_000
                            DefaultTvPairingExchange(tvSource(), psk, window).use { exchange ->
                                val first = requireNotNull(socket.readFrame())
                                socket.writeFrame(exchange.respond(first))
                                val final = requireNotNull(socket.readFrame())
                                val step = exchange.finish(final)
                                try {
                                    socket.writeFrame(step.transport.writeMessage(
                                        WireCodec.encode(WireCodec.helloEnvelope(tvHello, 0L)).encodeToByteArray(),
                                    ))
                                    runCatching { readUntilEof(socket) }
                                } finally {
                                    step.transport.close()
                                }
                            }
                        }
                    }
                    actions.setForeground(true)
                    val collector = notifications.launch {
                        state.pairedPeerCount.collect { count ->
                            actions.setPairedPeerCount(count)
                            if (count > 0) actions.setForeground(false)
                        }
                    }
                    val result = withTimeout(4_000) { actions.pair(invite) }
                    assertEquals(tvHello.deviceId, result)
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (actions.phoneState.value.status != TvLinkPhoneStatus.UNAVAILABLE &&
                        System.nanoTime() < deadline
                    ) {
                        Thread.sleep(10)
                    }
                    assertEquals(TvLinkPhoneStatus.UNAVAILABLE, actions.phoneState.value.status)
                    assertEquals(1, state.pairedPeerCount.value)
                    assertArrayEquals(tvPublic, requireNotNull(TvLinkStateStore(directory).peer(tvHello.deviceId)).staticPublicKey)
                    collector.cancel()
                    actions.close()
                    serverTask.get(4, TimeUnit.SECONDS)
                } finally {
                    invite.close()
                }
            }
        } finally {
            notifications.cancel()
            actions.close()
            worker.shutdownNow()
            window.close()
            psk.fill(0)
        }
    }

    @Test
    fun utility_stream_helpers_are_unused_in_production() {
        // Guard against replacing the production framing path with ad-hoc socket streams.
        val source = File(
            "src/main/java/com/lagradost/cloudstream3/tvlink/TvLinkPhoneRuntime.kt",
        ).readText()
        assertTrue(source.contains("connectTvLinkSocket("))
        assertTrue(source.contains("DefaultPhonePairingExchange("))
        assertTrue(source.contains("productionTvLinkPairingActions("))
    }

    private fun productionActions(
        state: ObservedTvLinkState,
        store: TvLinkStateStore,
    ): TvLinkPhoneRuntime {
        val noise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = store.createReceiverHandshake(
                protocolName,
                role,
                prologue,
                preSharedKeys,
            )
        }
        return productionTvLinkPhoneRuntime(state, noise)
    }

    private fun inviteFor(port: Int, psk: ByteArray): PairingInvite = requireNotNull(
        DefaultPairingUriCodec.parse(
            "cstvlink://pair?h=127.0.0.1&p=$port&kid=${keyIdOf(tvPublic).toHex()}" +
                "&psk=${psk.toHex()}&exp=2000&n=Living%20Room%20TV",
            nowMillis = 1_000,
        ),
    )

    private fun tvSource() = PairingHandshakeSource { role, psk ->
        requireNotNull(NoiseEngineFactory.create(PAIRING_PROTOCOL))
            .newHandshake(
                role,
                PAIRING_PROLOGUE,
                tvKey,
                preSharedKeys = listOf(psk),
            )
    }

    private fun testWindow() = PairingWindow(nowMillis = { 1_000L }, monotonicMillis = { 1_000L })

    private fun Socket.readFrame(): ByteArray? = FrameCodec.read(getInputStream()::read)

    private fun Socket.writeFrame(bytes: ByteArray) {
        val output = getOutputStream()
        FrameCodec.write(FrameSink { source, offset, length ->
            output.write(source, offset, length)
            length
        }, bytes)
    }

    private fun readUntilEof(socket: Socket) {
        val input = socket.getInputStream()
        val buffer = ByteArray(64)
        while (input.read(buffer) != -1) {
            // Drain until the phone closes the provisional socket.
        }
    }

    private fun keyIdOf(publicKey: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(publicKey).copyOf(16)

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private enum class BadAck { BYE, UNAUTHENTICATED }

    private companion object {
        const val PAIRING_PROTOCOL = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        val PAIRING_PROLOGUE = "TV Link pairing".encodeToByteArray()
        val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val tvKey = ByteArray(32) { (it + 33).toByte() }
        val tvPublic = QualifiedIdentityPublicKey.publicKey(tvKey)
        val tvHello = Hello("tv-1", "Authenticated Den TV", "1", WireCodec.SUPPORTED_PROTOCOL_MAJOR, emptyList())
    }
}
