package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.HandoffTransportBinding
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
import com.lagradost.cloudstream3.tvlink.handoff.TvLauncher
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import com.lagradost.cloudstream3.tvlink.handoff.WireMapper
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class PhoneHandoffLoopbackTest {
    @get:Rule val timeout = Timeout.seconds(25)
    @get:Rule val folder = TemporaryFolder()

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private class FakePhoneCache : HeaderCachePort {
        val entries = LinkedHashMap<String, DownloadObjects.DownloadHeaderCached>()
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            entries[id] = header
        }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private class FakeTvCache : HeaderCachePort {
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
    fun real_phone_gateway_and_backend_round_trip_then_disconnect_and_replace_session() = runBlocking {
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

        val tvNoise = object : TvLinkReceiverNoise {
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
        val tvCache = FakeTvCache()
        val tvHost = FakeTvHost()
        val tvLauncher = TvLauncher(
            hostPort = tvHost,
            bindingLookup = { peer -> tvBindingStore.bindingFor(peer) },
            headerCacheWriter = HeaderCacheWriter(
                cachePort = tvCache,
                ioDispatcher = Dispatchers.IO,
                nowMillis = { 1L },
            ),
            mainDispatcher = Dispatchers.Unconfined,
        )
        val receiverPort = TvLinkReceiverSessionPort(
            store = tvBindingStore,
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
            clockMillis = { System.nanoTime() / 1_000_000L },
        )
        val tvAuthorization = receiverLiveAuthorization()
        tvAuthorization.authorizeMain()
        val clock = SocketTestScheduler(clock = System::nanoTime)
        val listenerPort = CompletableFuture<Int>()
        val bindExecutor = Executors.newFixedThreadPool(2)
        val tvRuntime = TvLinkReceiverRuntime(
            state = tvObserved,
            noise = tvNoise,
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
        val phoneRuntime = TvLinkPhoneRuntime(
            state = phoneObserved,
            noise = tvNoise,
            ioDispatcher = Dispatchers.IO,
            discoveryHints = discoveryEndpointHints(),
            phoneStateSink = kotlinx.coroutines.flow.MutableStateFlow(TvLinkPhoneState()),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            tvRuntime.start()
            val port = listenerPort.get(5, TimeUnit.SECONDS)
            val endpoint = ManualEndpoint("127.0.0.1", port)
            assertTrue(phoneRuntime.reconnect(tvDeviceId, endpoint))
            val target = phoneRuntime.targets.value.firstOrNull()
            assertNotNull(target)
            assertEquals(tvDeviceId, target!!.peerId)
            val adapter = PhoneLiveHandoffAdapter(phoneRuntime) { current ->
                ProfileBindingSessionContext(
                    authenticatedPeerId = current.peerId,
                    localDeviceId = phoneDeviceId,
                    sessionToken = current.sessionToken,
                    sessionGeneration = current.sessionGeneration,
                    pinned = true,
                    authenticated = true,
                    playGranted = true,
                    eligibleLocalHost = true,
                    localAuthorized = true,
                    localProfile = ProfileSnapshot(2, "Phone Profile"),
                    localDeviceName = "Pixel 9",
                )
            }
            val phoneCache = FakePhoneCache()
            val header = com.lagradost.cloudstream3.lanlink.wire.WireHeader(
                apiName = "PlaceholderProvider",
                url = "https://media.example/watch",
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.Movie,
                name = "Placeholder Show",
                poster = "https://media.example/poster.jpg",
                id = 2001,
            )
            phoneCache.entries["2001"] = HeaderCacheWriter.toDownloadHeaderCached(header, 1L)
            val backend = TvLinkPhoneHandoff(
                sessionPort = adapter,
                transport = adapter,
                headerCache = phoneCache,
                capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
                bindingStore = phoneBindingStore,
                clockMillis = { System.nanoTime() / 1_000_000L },
                ioDispatcher = Dispatchers.IO,
            )
            backend.updateTargets(listOf(TvTarget(tvDeviceId, "Living Room TV", ready = true, playGranted = true)))
            backend.onSessionChanged(adapter.currentSession())
            scope.launch {
                phoneRuntime.incoming.collect { event ->
                    val origin = ProfileBindingSessionContext(
                        authenticatedPeerId = event.target.peerId,
                        localDeviceId = phoneDeviceId,
                        sessionToken = event.target.sessionToken,
                        sessionGeneration = event.target.sessionGeneration,
                        pinned = true,
                        authenticated = true,
                        playGranted = true,
                        eligibleLocalHost = true,
                        localAuthorized = true,
                        localProfile = ProfileSnapshot(2, "Phone Profile"),
                        localDeviceName = "Pixel 9",
                    )
                    try {
                        backend.deliverMessage(event.message, origin)
                    } catch (_: Throwable) {
                    }
                }
            }
            scope.launch {
                phoneRuntime.targets.collect { targets ->
                    val mapped = targets.map { t ->
                        TvTarget(t.peerId, "Living Room TV", ready = true, playGranted = true)
                    }
                    backend.updateTargets(mapped)
                    if (targets.isEmpty()) backend.onSessionDisconnected()
                    else backend.onSessionChanged(adapter.currentSession())
                }
            }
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
            val request = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-1")
            delay(100)
            val sendJob = scope.launch { backend.send(tvDeviceId, request) }

            // Phone receives TV quote and must get explicit phone Allow on IO.
            var phonePrompt = backend.bindingConsentPrompt()
            withTimeout(8_000L) {
                while (phonePrompt == null) {
                    delay(25)
                    phonePrompt = backend.bindingConsentPrompt()
                }
            }
            val requestId = requireNotNull(phonePrompt).requestId
            assertTrue(withContextIo { requireNotNull(backend.promptOwner(requestId)).allow() })

            // TV prompt must exist; render + explicit TV OK are separate sources.
            var tvPrompt = receiverPort.prompt.value
            withTimeout(8_000L) {
                while (tvPrompt == null) {
                    delay(25)
                    tvPrompt = receiverPort.prompt.value
                }
            }
            assertEquals(phoneDeviceId, tvPrompt!!.authenticatedPeerId)
            assertTrue(receiverPort.queuePromptRendered(requestId, resumed = true))
            assertTrue(receiverPort.queueApprove(requestId))

            withTimeout(10_000L) {
                while (backend.status.value.status !is TvHandoffStatus.Playing) {
                    delay(25)
                }
            }
            val phoneBinding = phoneBindingStore.bindingFor(tvDeviceId)
            val tvBinding = tvBindingStore.bindingFor(phoneDeviceId)
            assertNotNull(phoneBinding)
            assertNotNull(tvBinding)
            assertEquals(phoneBinding!!.bindingId, tvBinding!!.bindingId)
            assertEquals(1, tvHost.navigations.get())
            sendJob.join()

            // Disconnect clears gateway target; replacement live session gets a new token/generation.
            phoneRuntime.disconnect()
            withTimeout(5_000L) {
                while (phoneRuntime.targets.value.isNotEmpty()) delay(25)
            }
            assertFalse(backend.isSendable(tvDeviceId))
            assertTrue(phoneRuntime.reconnect(tvDeviceId, endpoint))
            val replaced = requireNotNull(phoneRuntime.targets.value.firstOrNull())
            assertNotEquals(target.sessionToken, replaced.sessionToken)
            assertTrue(replaced.sessionGeneration > target.sessionGeneration)
            withTimeout(5_000L) {
                while (phoneRuntime.targets.value.isEmpty()) delay(25)
            }
            backend.updateTargets(listOf(TvTarget(tvDeviceId, "Living Room TV", ready = true, playGranted = true)))
            backend.onSessionChanged(adapter.currentSession())
            assertTrue(backend.isSendable(tvDeviceId))

            // All five outgoing kinds reject the replaced session's captured binding.
            val oldBinding = HandoffTransportBinding(
                operationToken = 1L,
                operationId = "op-old",
                session = ProfileBindingSessionContext(
                    authenticatedPeerId = tvDeviceId,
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
                ),
            )
            val oldProbeHandoff = Handoff(
                id = "old-probe",
                leaseGen = 0L,
                profile = ProfileBindingRef(phoneDeviceId, 2, 4, "0123456789abcdef0123456789abcdef"),
                header = WireHeader("P", "https://media.example/watch", WireMediaType.Movie, "Show", null, 1),
                episode = WireEpisode(
                    headerName = "Show", name = null, poster = null, episode = 1,
                    seasonIndex = null, season = null, data = "data", apiName = "P", id = 1,
                    index = 0, position = 0L, duration = 0L, isFiller = null,
                    tvType = WireMediaType.Movie, parentId = 1,
                    videoWatchState = WireWatchState.None,
                ),
                links = emptyList(),
                subs = emptyList(),
            )
            assertFalse(adapter.sendOffer(ProfileBindingOffer("r1", 2, "Phone Profile", "Pixel 9"), oldBinding))
            assertFalse(adapter.sendQuote(ProfileBindingQuote("r1", 4, "Living Room Profile", "Living Room TV", "Pixel 9", "0123456789abcdef0123456789abcdef"), oldBinding))
            assertFalse(adapter.sendDecision(ProfileBindingDecision("r1", approved = false), oldBinding))
            assertFalse(adapter.sendStatus(HandoffStatus("h1", HandoffState.STARTED), oldBinding))
            assertFalse(adapter.sendHandoff(oldProbeHandoff, oldBinding))
        } finally {
            scope.cancel()
            phoneRuntime.close()
            tvRuntime.stop()
            receiverPort.close()
            bindExecutor.shutdownNow()
            tvAuthorization.fence()
        }
    }

    private suspend fun withContextIo(block: () -> Boolean): Boolean =
        kotlinx.coroutines.withContext(Dispatchers.IO) { block() }
}
