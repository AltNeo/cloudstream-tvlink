package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.session.PinnedIkReconnect
import com.lagradost.cloudstream3.lanlink.transport.InboundEnd
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireAudio
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import com.lagradost.cloudstream3.lanlink.wire.WireSub
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBinding
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.ReceiverHandoffHandler
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class HandoffSessionRuntimeTest {
    @get:Rule val timeout = Timeout.seconds(20)
    @get:Rule val folder = TemporaryFolder()

    private val peerId = "phone-1"
    private val bindingId = "0123456789abcdef0123456789abcdef"

    private fun handoff(id: String): Handoff = Handoff(
        id = id,
        leaseGen = 0,
        profile = ProfileBindingRef(peerId, 2, 4, bindingId),
        header = WireHeader(
            apiName = "PlaceholderProvider",
            url = "https://media.example/watch",
            type = WireMediaType.Movie,
            name = "Placeholder Show",
            poster = "https://media.example/poster.jpg",
            id = 4242,
        ),
        episode = WireEpisode(
            headerName = "Placeholder Show",
            name = null,
            poster = null,
            episode = 1,
            seasonIndex = null,
            season = null,
            data = "placeholder-episode-data",
            apiName = "PlaceholderProvider",
            id = 1001,
            index = 0,
            position = 0L,
            duration = 0L,
            isFiller = null,
            tvType = WireMediaType.Movie,
            parentId = 2001,
            videoWatchState = WireWatchState.None,
        ),
        links = listOf(
            WireLink.Direct(
                name = "Direct",
                source = "PlaceholderProvider",
                quality = 720,
                headers = mapOf("X-Metadata" to "kept"),
                referer = "https://media.example/page",
                url = "https://media.example/video.mp4",
                type = WireLinkType.VIDEO,
                audio = listOf(WireAudio("https://media.example/audio.mp3", mapOf("X-Audio" to "a"))),
            ),
        ),
        subs = listOf(
            WireSub(
                url = "https://media.example/subs/en.vtt",
                originalName = "English",
                nameSuffix = "",
                mimeType = "text/vtt",
                languageCode = "en",
                headers = mapOf("X-Sub" to "s"),
            ),
        ),
        preferredLink = 0,
    )

    private class FakeCachePort : HeaderCachePort {
        val entries = LinkedHashMap<String, DownloadObjects.DownloadHeaderCached>()
        var onWrite: (() -> Unit)? = null
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            onWrite?.invoke()
            entries[id] = header
        }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private class FakeHostPort(
        var snapshot: TvLaunchHostSnapshot,
    ) : TvLaunchHostPort {
        val navigations = AtomicInteger()
        override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot? = snapshot
        override suspend fun transitionSettingsToMain(
            settingsSnapshot: TvLaunchHostSnapshot,
            authenticatedPeerId: String,
        ): TvLaunchHostSnapshot? = snapshot
        override suspend fun navigateToPlayer(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): Boolean = session.withLive {
            navigations.incrementAndGet()
            onAccepted()
            true
        } ?: false
    }

    private class TestSessionPort(
        private val handler: ReceiverHandoffHandler,
        private val io: java.util.concurrent.ExecutorService,
    ) : ReceiverSessionPort {
        @Volatile var session: ReceiverSessionTransport? = null
        val closed = CountDownLatch(1)
        val handled = CountDownLatch(1)
        override fun onSessionOpened(session: ReceiverSessionTransport) {
            this.session = session
        }
        override fun onSessionClosed(session: ReceiverSessionTransport) {
            closed.countDown()
        }
        override fun onPayload(session: ReceiverSessionTransport, payload: Any): Boolean {
            if (payload !is Handoff) return payload is HandoffStatus
            io.execute {
                try {
                    runBlocking { handler.handle(payload, session) }
                } catch (_: Exception) {
                    // Test observes launch/status outcome.
                } finally {
                    handled.countDown()
                }
            }
            return true
        }
    }

    private class Harness(dir: File) : AutoCloseable {
        val state = observeTvLinkState(TvLinkStateStore(dir))
        val authorization = receiverLiveAuthorization()
        val cache = FakeCachePort()
        val host = FakeHostPort(
            TvLaunchHostSnapshot(
                kind = TvLaunchHostKind.MAIN,
                instance = Any(),
                profile = ProfileSnapshot(4, "Living Room Profile"),
                authorization = Any(),
                caller = TvLaunchCaller("phone-1", hasPlayGrant = true),
            ),
        )
        private val binding = ProfileBinding(
            peerId = "phone-1",
            phoneAccountKeyIndex = 2,
            tvAccountKeyIndex = 4,
            phoneProfileName = "Phone Profile",
            tvProfileName = "Living Room Profile",
            bindingId = "0123456789abcdef0123456789abcdef",
        )
        val launcher = TvLauncher(
            hostPort = host,
            bindingLookup = { requested -> binding.takeIf { it.peerId == requested } },
            headerCacheWriter = HeaderCacheWriter(
                cachePort = cache,
                ioDispatcher = Dispatchers.Unconfined,
                nowMillis = { 1L },
            ),
            mainDispatcher = Dispatchers.Unconfined,
        )
        val handler = ReceiverHandoffHandler(launcher)
        val io = Executors.newCachedThreadPool()
        val port = TestSessionPort(handler, io)
        private val clock = SocketTestScheduler(clock = System::nanoTime)
        private val listenerPort = CompletableFuture<Int>()
        private val executor = Executors.newFixedThreadPool(2)
        private val phoneExecutor = Executors.newCachedThreadPool()
        val runtime: TvLinkReceiverRuntime

        init {
            state.trustPeer(TvLinkPeer("phone-1", "Phone", QualifiedIdentityPublicKey.publicKey(phoneKey)))
            runtime = TvLinkReceiverRuntime(
                state = state,
                noise = noise,
                pairingWindow = PairingWindow(),
                authorization = authorization,
                stopReceiver = {},
                publishError = { listenerPort.completeExceptionally(it) },
                connectionListenerForTest = { handle ->
                    bindTvLinkReceiver(
                        { loopback },
                        0,
                        scheduler = clock,
                        executor = executor,
                        allowLoopbackForTest = true,
                        onConnection = handle,
                    ).also { listenerPort.complete(it.localPort) }
                },
                sessionPort = port,
            )
        }

        fun start() {
            authorization.authorizeMain()
            runtime.start()
        }

        fun port(): Int = listenerPort.get(3, TimeUnit.SECONDS)

        fun establish(): Established {
            val phone = connectTvLinkSocket(loopback, port(), clock)
            val reader = phoneExecutor.submit<InboundEnd> { phone.runReceiver() }
            val reconnect = PinnedIkReconnect(phoneKey, QualifiedIdentityPublicKey.publicKey(tvKey))
            val handshake = reconnect.newPhoneHandshake(FIXTURE_PROLOGUE)
            phone.send(handshake.writeMessage(ByteArray(0)))
            handshake.readMessage(requireNotNull(phone.take()))
            val transport = handshake.toTransport()
            transport.readMessage(requireNotNull(phone.take()))
            phone.completeHandshake()
            return Established(phone, transport, reader, handshake, reconnect, phoneExecutor)
        }

        override fun close() {
            try {
                runtime.stop()
            } finally {
                io.shutdownNow()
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
        private val executor: java.util.concurrent.ExecutorService,
    ) : AutoCloseable {
        fun sendHandoff(handoff: Handoff) {
            val json = WireCodec.encode(WireCodec.handoffEnvelope(handoff, 1))
            phone.send(transport.writeMessage(json.encodeToByteArray()))
        }

        fun receiveStatus(timeoutMillis: Long = 3_000L): HandoffStatus? {
            val frame = try {
                executor.submit<ByteArray?> { phone.take() }.get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                return null
            } catch (_: Exception) {
                return null
            } ?: return null
            val plaintext = try {
                transport.readMessage(frame)
            } catch (_: Exception) {
                return null
            }
            val message = try {
                WireCodec.decode(plaintext.decodeToString()) as? WireMessage.Known
            } catch (_: Exception) {
                null
            } ?: return null
            return message.payload as? HandoffStatus
        }

        override fun close() {
            try {
                transport.close()
            } catch (_: Exception) {
            }
            try {
                handshake.close()
            } catch (_: Exception) {
            }
            try {
                reconnect.close()
            } catch (_: Exception) {
            }
            try {
                phone.close()
            } catch (_: Exception) {
            }
            try {
                reader.get(2, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
        }
    }

    @Test
    fun live_loopback_handoff_emits_received_and_started_after_launch() {
        Harness(folder.newFolder()).use { harness ->
            harness.start()
            harness.establish().use { established ->
                established.sendHandoff(handoff("handoff-1"))
                val received = established.receiveStatus()
                assertEquals(HandoffState.RECEIVED, received?.state)
                val started = established.receiveStatus()
                assertEquals(HandoffState.STARTED, started?.state)
                assertEquals(1, harness.host.navigations.get())
                assertTrue(harness.cache.entries.containsKey("4242"))
            }
        }
    }

    @Test
    fun stale_closed_session_during_cache_blocks_navigation_and_started() {
        Harness(folder.newFolder()).use { harness ->
            harness.start()
            harness.cache.onWrite = { harness.runtime.fenceDispatchAuthorization() }
            harness.establish().use { established ->
                established.sendHandoff(handoff("handoff-closed"))
                val received = established.receiveStatus()
                assertEquals(HandoffState.RECEIVED, received?.state)
                assertTrue(harness.port.closed.await(3, TimeUnit.SECONDS))
                assertNull("no STARTED/REJECTED after session closed", established.receiveStatus(500L))
                assertEquals(0, harness.host.navigations.get())
            }
        }
    }

    @Test
    fun removed_play_grant_denies_handoff_without_launch_or_status() {
        Harness(folder.newFolder()).use { harness ->
            harness.start()
            harness.establish().use { established ->
                val peer = requireNotNull(harness.state.peer("phone-1"))
                harness.state.trustPeer(peer.copy(grants = emptySet()))
                established.sendHandoff(handoff("handoff-no-play"))
                assertTrue(harness.port.handled.await(3, TimeUnit.SECONDS))
                assertNull(established.receiveStatus(500L))
                assertEquals(0, harness.host.navigations.get())
                assertTrue(harness.cache.entries.isEmpty())
            }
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
