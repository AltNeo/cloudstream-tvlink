package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilities
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilityLookup
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.handoff.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Production-wired end-to-end loopback: the same app factories build the phone runtime/backend/
 * session port and the TV receiver port/handler. Only Android player/cache/UI pieces are fake.
 */
class ProductionHandoffLoopbackTest {
    @get:Rule val timeout = Timeout.seconds(20)
    @get:Rule val folder = TemporaryFolder()

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private class FakeCache : HeaderCachePort {
        val entries = LinkedHashMap<String, DownloadObjects.DownloadHeaderCached>()
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            entries[id] = header
        }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private class FakeTvHost : TvLaunchHostPort {
        val navigations = java.util.concurrent.atomic.AtomicInteger()
        private val snapshot = TvLaunchHostSnapshot(
            kind = TvLaunchHostKind.MAIN,
            instance = Any(),
            profile = ProfileSnapshot(4, "Living Room Profile"),
            authorization = Any(),
            caller = TvLaunchCaller("", hasPlayGrant = true),
        )

        fun snapshotFor(peerId: String) = snapshot.copy(
            caller = TvLaunchCaller(peerId, hasPlayGrant = true),
        )

        override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot =
            snapshotFor(authenticatedPeerId)

        override suspend fun transitionSettingsToMain(
            settingsSnapshot: TvLaunchHostSnapshot,
            authenticatedPeerId: String,
        ): TvLaunchHostSnapshot = snapshotFor(authenticatedPeerId)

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

    @Test
    fun production_wired_e2e_send_quote_approve_launch_and_playing() = runBlocking {
        val phoneDir = File(folder.root, "phone-state").apply { mkdirs() }
        val tvDir = File(folder.root, "tv-state").apply { mkdirs() }
        val phoneStateStore = TvLinkStateStore(phoneDir)
        val tvStateStore = TvLinkStateStore(tvDir)
        val phoneObserved = observeTvLinkState(phoneStateStore)
        val tvObserved = observeTvLinkState(tvStateStore)
        val phoneDeviceId = hex(phoneStateStore.localKeyId())
        val tvDeviceId = hex(tvStateStore.localKeyId())
        tvObserved.trustPeer(TvLinkPeer(phoneDeviceId, "Pixel 9", phoneStateStore.localPublicKey()))
        phoneObserved.trustPeer(TvLinkPeer(tvDeviceId, "Living Room TV", tvStateStore.localPublicKey()))

        val noise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = requireNotNull(
                tvStateStore.createReceiverHandshake(protocolName, role, prologue, preSharedKeys),
            )
        }
        val tvBindingStore = ProfileBindingStore(File(folder.root, "tv-bindings"))
        val phoneBindingStore = ProfileBindingStore(File(folder.root, "phone-bindings"))
        val tvCache = FakeCache()
        val tvHost = FakeTvHost()
        val tvLauncher = createProductionTvLauncher(
            bindingStore = tvBindingStore,
            hostPort = tvHost,
            headerCacheWriter = HeaderCacheWriter(
                cachePort = tvCache,
                ioDispatcher = Dispatchers.IO,
                nowMillis = { 1L },
            ),
            mainDispatcher = Dispatchers.Unconfined,
        )
        val receiverPort = createProductionReceiverSessionPort(
            bindingStore = tvBindingStore,
            launcher = tvLauncher,
            contextProvider = { session ->
                ProfileBindingSessionContext(
                    authenticatedPeerId = session.authenticatedPeerId,
                    localDeviceId = tvDeviceId,
                    sessionToken = session.sessionToken,
                    sessionGeneration = session.sessionGeneration,
                    pinned = true,
                    authenticated = session.isLive(),
                    playGranted = session.authorizePlay(),
                    eligibleLocalHost = true,
                    localAuthorized = true,
                    localProfile = ProfileSnapshot(4, "Living Room Profile"),
                    localDeviceName = "Living Room TV",
                )
            },
            onConsentState = { _, _ -> },
        )
        val tvAuthorization = receiverLiveAuthorization()
        tvAuthorization.authorizeMain()
        val clock = SocketTestScheduler(clock = System::nanoTime)
        val listenerPort = CompletableFuture<Int>()
        val bindExecutor = Executors.newFixedThreadPool(2)
        val tvRuntime = TvLinkReceiverRuntime(
            state = tvObserved,
            noise = noise,
            pairingWindow = PairingWindow(),
            authorization = tvAuthorization,
            stopReceiver = {},
            publishError = { listenerPort.completeExceptionally(it) },
            connectionListenerForTest = { handle ->
                bindTvLinkReceiver(
                    { InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) },
                    0,
                    scheduler = clock,
                    executor = bindExecutor,
                    allowLoopbackForTest = true,
                    onConnection = handle,
                ).also { listenerPort.complete(it.localPort) }
            },
            sessionPort = receiverPort,
        )
        val phoneRuntime = productionTvLinkPhoneRuntime(
            state = phoneObserved,
            noise = noise,
            ioDispatcher = Dispatchers.IO,
            discoveryHints = discoveryEndpointHints(),
            phoneStateSink = MutableStateFlow(TvLinkPhoneState()),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val phoneCache = FakeCache()
            val header = WireHeader(
                apiName = "PlaceholderProvider",
                url = "https://media.example/watch",
                type = WireMediaType.Movie,
                name = "Placeholder Show",
                poster = "https://media.example/poster.jpg",
                id = 2001,
            )
            phoneCache.entries["2001"] = HeaderCacheWriter.toDownloadHeaderCached(header, 1L)
            val wiring = createProductionPhoneHandoff(
                runtime = phoneRuntime,
                state = phoneObserved,
                bindingStore = phoneBindingStore,
                headerCache = phoneCache,
                capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
                scope = scope,
                contextForTarget = { target ->
                    ProfileBindingSessionContext(
                        authenticatedPeerId = target.peerId,
                        localDeviceId = phoneDeviceId,
                        sessionToken = target.sessionToken,
                        sessionGeneration = target.sessionGeneration,
                        pinned = true,
                        authenticated = true,
                        playGranted = true,
                        eligibleLocalHost = true,
                        localAuthorized = true,
                        localProfile = ProfileSnapshot(2, "Phone Profile"),
                        localDeviceName = "Pixel 9",
                    )
                },
                clockMillis = { System.nanoTime() / 1_000_000L },
                ioDispatcher = Dispatchers.IO,
            )

        try {
            tvRuntime.start()
            val port = listenerPort.get(5, TimeUnit.SECONDS)
            val endpoint = ManualEndpoint("127.0.0.1", port)
            assertTrue(phoneRuntime.reconnect(tvDeviceId, endpoint))

            var sendable = false
            val setupDeadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < setupDeadline) {
                if (phoneRuntime.targets.value.isNotEmpty() && wiring.backend.isSendable(tvDeviceId)) {
                    sendable = true
                    break
                }
                delay(20)
            }
            assertTrue("phone production wiring must become sendable", sendable)
            delay(100)

            @Suppress("DEPRECATION")
            val link = ExtractorLink(
                source = "PlaceholderProvider",
                name = "Direct",
                url = "https://media.example/video.mp4",
                referer = "https://media.example/page",
                quality = 720,
                headers = mapOf("X-Keep" to "value"),
                type = ExtractorLinkType.VIDEO,
            )
            val episode = ResultEpisode(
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
                score = null,
                description = null,
                isFiller = null,
                tvType = TvType.Movie,
                parentId = 2001,
                videoWatchState = VideoWatchState.None,
            )
            val request = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-1")
            val sendJob = scope.launch { wiring.backend.send(tvDeviceId, request) }

            // TV receives the Offer and publishes its prompt; if this fails the setup is wrong.
            var tvPrompt = receiverPort.prompt.value
            val promptDeadline = System.nanoTime() + 5_000_000_000L
            while (tvPrompt == null && System.nanoTime() < promptDeadline) {
                delay(20)
                tvPrompt = receiverPort.prompt.value
            }
            assertNotNull("TV prompt must appear after Offer", tvPrompt)
            assertEquals(phoneDeviceId, tvPrompt?.authenticatedPeerId)

            // Phone must receive TV Quote through the production inbound wiring; on the red
            // commit the sealed TvLinkPhoneInbound wrapper is dropped by deliverMessage.
            var phonePrompt = wiring.backend.bindingConsentPrompt()
            val inboundDeadline = System.nanoTime() + 5_000_000_000L
            while (phonePrompt == null && System.nanoTime() < inboundDeadline) {
                delay(20)
                phonePrompt = wiring.backend.bindingConsentPrompt()
            }
            assertNotNull(
                "phone prompt must appear after TV quote; production inbound wrapper was dropped",
                phonePrompt,
            )

            val requestId = requireNotNull(phonePrompt).requestId
            assertTrue(withContext(Dispatchers.IO) {
                requireNotNull(wiring.backend.promptOwner(requestId)).allow()
            })
            assertTrue(receiverPort.queuePromptRendered(requestId, resumed = true))
            assertTrue(receiverPort.queueApprove(requestId))

            var playing = false
            val playDeadline = System.nanoTime() + 8_000_000_000L
            while (System.nanoTime() < playDeadline) {
                if (wiring.backend.status.value.status is TvHandoffStatus.Playing) {
                    playing = true
                    break
                }
                delay(25)
            }
            assertTrue("phone must reach Playing after launch", playing)
            assertTrue("TV must launch player", tvHost.navigations.get() >= 1)
            sendJob.join()
        } finally {
            scope.cancel()
            phoneRuntime.close()
            tvRuntime.stop()
            receiverPort.close()
            bindExecutor.shutdownNow()
            tvAuthorization.fence()
        }
    }
}
