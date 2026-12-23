package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.handoff.HandoffActorCore
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.PhoneActorState
import com.lagradost.cloudstream3.tvlink.handoff.PhoneConnecting
import com.lagradost.cloudstream3.tvlink.handoff.PhoneResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.HandoffFailure
import com.lagradost.cloudstream3.tvlink.handoff.HandoffText
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionWriter
import com.lagradost.cloudstream3.tvlink.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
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
import org.junit.Assert.assertNull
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

    private fun siteLocalAddress(): InetAddress {
        val candidates = ArrayList<InetAddress>()
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces?.hasMoreElements() == true) {
            val network = interfaces.nextElement()
            if (!network.isUp || network.isLoopback) continue
            val addresses = network.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (!address.isLoopbackAddress && address.isSiteLocalAddress) candidates += address
            }
        }
        return candidates.firstOrNull { it is Inet4Address }
            ?: candidates.firstOrNull()
            ?: error("TV Link loopback fixture requires a site-local LAN address")
    }

    private class FakeCache : HeaderCachePort {
        val entries = LinkedHashMap<String, DownloadObjects.DownloadHeaderCached>()
        var onRead: (() -> Unit)? = null
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            entries[id] = header
        }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? {
            onRead?.invoke()
            return entries[id]
        }
    }

    private class FakePhoneResumeStore(var position: Long?, var duration: Long?) : PhoneResumePositionStore {
        override fun read(episodeId: Int): PosDur? {
            val p = position ?: return null
            val d = duration ?: return null
            return PosDur(p, d)
        }
    }

    private class FakeTvResumeStore(var position: Long, var duration: Long) : TvResumePositionStore {
        data class Write(val account: Int, val episodeId: Int, val position: Long, val duration: Long)
        val writes = mutableListOf<Write>()
        override fun read(accountKeyIndex: Int, episodeId: Int): PosDur? =
            if (position >= 0L) PosDur(position, duration) else null
        override fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
            writes += Write(accountKeyIndex, episodeId, position, duration)
            this.position = position
            this.duration = duration
        }
    }

    private class FakeTvHost : TvLaunchHostPort {
        val navigations = java.util.concurrent.atomic.AtomicInteger()
        var forcedOutcome: TvNavigationOutcome? = null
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

        override fun navigateToPlayer(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): Boolean = session.withLive {
            navigations.incrementAndGet()
            onAccepted()
            true
        } ?: false

        override fun navigateOutcome(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): TvNavigationOutcome = when (forcedOutcome) {
            // Proven NOT_RUN before dispatch: no navigation callback/counter increment.
            TvNavigationOutcome.NOT_RUN -> TvNavigationOutcome.NOT_RUN
            TvNavigationOutcome.UNKNOWN -> TvNavigationOutcome.UNKNOWN
            TvNavigationOutcome.ACCEPTED -> {
                if (navigateToPlayer(mainSnapshot, generator, session, onAccepted)) {
                    TvNavigationOutcome.ACCEPTED
                } else {
                    TvNavigationOutcome.NOT_RUN
                }
            }
            null -> super.navigateOutcome(mainSnapshot, generator, session, onAccepted)
        }
    }

    private suspend fun awaitPhonePrompt(backend: TvLinkPhoneHandoff): com.lagradost.cloudstream3.tvlink.BindingConsentPrompt {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            backend.bindingConsentPrompt()?.let { return it }
            delay(20)
        }
        throw AssertionError("phone prompt must appear through production inbound wiring")
    }

    private suspend fun awaitTvPrompt(port: TvLinkReceiverSessionPort): TvLinkOwnedPrompt {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            port.prompt.value?.let { return it }
            delay(20)
        }
        throw AssertionError("TV prompt must appear")
    }

    private suspend fun awaitStatus(
        backend: TvLinkPhoneHandoff,
        operationId: String,
        timeoutMillis: Long = 8_000L,
        predicate: (TvHandoffStatus) -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (System.nanoTime() < deadline) {
            val update = backend.status.value
            if (update.operationId == operationId && predicate(update.status)) return
            delay(20)
        }
        val last = backend.status.value
        throw AssertionError(
            "expected phone status for op=$operationId not reached; lastOp=${last.operationId} last=${last.status::class.simpleName}",
        )
    }

    private fun assertConnectedChoiceTarget(wiring: ProductionPhoneHandoffWiring, tvDeviceId: String) {
        val connected = tvLinkConnectedPlayTargets(wiring.backend.targets.value)
        assertEquals(
            "production wiring must expose the connected TV to Play choice",
            listOf(tvDeviceId),
            connected.map { it.peerId },
        )
        val target = connected.single()
        assertTrue("connected chooser target must be paired", target.paired)
        assertTrue("connected chooser target must be ready", target.ready)
        assertTrue("connected chooser target must have play grant", target.playGranted)
    }

    private fun assertProductionChooserShows(
        wiring: ProductionPhoneHandoffWiring,
        tvDeviceId: String,
        episode: ResultEpisode,
    ) {
        assertConnectedChoiceTarget(wiring, tvDeviceId)
        var shown: List<com.lagradost.cloudstream3.tvlink.handoff.TvTarget>? = null
        var exit = ""
        val coordinator = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { true },
            connectedTargets = { wiring.backend.targets.value },
            sendToPeer = { _, _ -> false },
            phoneAction = { error("phone fallback must not run when chooser is shown") },
            log = { op, error -> error("unexpected chooser error op=$op class=${error.javaClass.simpleName}") },
            exitLog = { reason, paired, ready, granted ->
                exit = tvLinkPlayChoiceExitLog(reason, paired, ready, granted)
            },
        )
        val intercepted = coordinator.intercept(
            episode, {}, { _, _ -> error("no resolve") },
        ) { targets, _ -> shown = targets }
        assertTrue("production wiring must show Play chooser", intercepted)
        assertEquals(listOf(tvDeviceId), shown?.map { it.peerId })
        assertEquals("playchoice step=exit reason=shown paired=1 ready=1 granted=1", exit)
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
        val reconnectHandshakeEntered = java.util.concurrent.CountDownLatch(1)
        val releaseReconnectHandshake = java.util.concurrent.CountDownLatch(1)
        val reconnectHandshakeArmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val reconnectHandshakeUsed = java.util.concurrent.atomic.AtomicBoolean(false)
        val tvNoise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake {
                if (reconnectHandshakeArmed.get() && role == NoiseRole.RESPONDER &&
                    protocolName == "Noise_IK_25519_ChaChaPoly_SHA256" &&
                    reconnectHandshakeUsed.compareAndSet(false, true)
                ) {
                    reconnectHandshakeEntered.countDown()
                    releaseReconnectHandshake.await(5, TimeUnit.SECONDS)
                }
                return requireNotNull(
                    tvStateStore.createReceiverHandshake(protocolName, role, prologue, preSharedKeys),
                )
            }
        }
        val phoneNoise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = requireNotNull(
                phoneStateStore.createReceiverHandshake(protocolName, role, prologue, preSharedKeys),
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
        val phoneResumeStore = FakePhoneResumeStore(62_056L, 310_656L)
        val tvResumeStore = FakeTvResumeStore(38_068L, 310_656L)
        var phoneDeviceName = "Pixel 9"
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
            resumePositionWriter = TvResumePositionWriter(tvResumeStore, Dispatchers.IO),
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
                    { siteLocalAddress() },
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
            noise = phoneNoise,
            ioDispatcher = Dispatchers.IO,
            discoveryHints = discoveryEndpointHints(),
            phoneStateSink = MutableStateFlow(TvLinkPhoneState()),
            localDeviceName = { phoneDeviceName },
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
                capabilities = productionProviderCapabilityLookup(),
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
                        localDeviceName = phoneDeviceName,
                    )
                },
                clockMillis = { System.nanoTime() / 1_000_000L },
                ioDispatcher = Dispatchers.IO,
                phoneResumePositionStore = phoneResumeStore,
            )

        try {
            tvRuntime.start()
            listenerPort.get(5, TimeUnit.SECONDS)
            tvRuntime.setPairingScreenVisible(true)
            val qrUri = requireNotNull(tvRuntime.issuePairingUri())
            val invite = requireNotNull(DefaultPairingUriCodec.parse(qrUri, System.currentTimeMillis()))
            val endpoint = ManualEndpoint(invite.host, invite.port)
            val pairedTvId = try {
                withContext(Dispatchers.IO) { phoneRuntime.pair(invite) }
            } finally {
                invite.close()
            }
            assertEquals(tvDeviceId, pairedTvId)
            val pairedPhoneId = tvStateStore.peers().single().deviceId
            assertTrue("TV pairing must preserve current-build peer-* store id", pairedPhoneId.startsWith("peer-"))
            val nameDeadline = System.nanoTime() + 5_000_000_000L
            while (tvStateStore.peer(pairedPhoneId)?.name != phoneDeviceName && System.nanoTime() < nameDeadline) {
                delay(20)
            }
            assertEquals("TV pairing must store authenticated phone display name", phoneDeviceName, tvStateStore.peer(pairedPhoneId)?.name)
            assertEquals(phoneDeviceName, TvLinkStateStore(tvDir).peer(pairedPhoneId)?.name)
            val alreadyPairedTvStore = TvLinkStateStore(tvDir)
            assertEquals(pairedPhoneId, alreadyPairedTvStore.peers().single().deviceId)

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
            assertConnectedChoiceTarget(wiring, tvDeviceId)
            delay(100)

            @Suppress("DEPRECATION")
            val link = ExtractorLink(
                source = "FixtureExtension",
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
            assertProductionChooserShows(wiring, tvDeviceId, episode)
            val request = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-1")
            val sendJob = scope.launch { wiring.backend.send(tvDeviceId, request) }

            val tvPrompt = awaitTvPrompt(receiverPort)
            assertEquals(pairedPhoneId, tvPrompt.authenticatedPeerId)
            assertEquals("TV approval prompt must use the phone display name", phoneDeviceName, tvPrompt.prompt.phoneName)
            val phonePrompt = awaitPhonePrompt(wiring.backend)
            assertEquals("phone approval prompt must carry the same display name", phoneDeviceName, phonePrompt.phoneName)
            val requestId = phonePrompt.requestId
            val phoneOperation = requireNotNull(wiring.backend.promptOwner(requestId))

            // Second active send (different id and same id) emits explicit notice, preserving first op.
            val second = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-2")
            withContext(Dispatchers.IO) { wiring.backend.send(tvDeviceId, second) }
            val noticeDeadline = System.nanoTime() + 2_000_000_000L
            while (wiring.backend.notice.value != HandoffText.ALREADY_SENDING && System.nanoTime() < noticeDeadline) delay(20)
            assertEquals(HandoffText.ALREADY_SENDING, wiring.backend.notice.value)
            val sameId = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-1")
            withContext(Dispatchers.IO) { wiring.backend.send(tvDeviceId, sameId) }
            delay(50)
            assertEquals("op-e2e-1", wiring.backend.status.value.operationId)
            assertEquals(requestId, wiring.backend.bindingConsentPrompt()?.requestId)
            assertTrue(phoneOperation === wiring.backend.promptOwner(requestId))
            assertEquals(tvPrompt.handle, receiverPort.prompt.value?.handle)

            // Approvals in TV-first order; both are independent.
            assertTrue(receiverPort.promptRendered(tvPrompt.handle, resumed = true))
            assertTrue(receiverPort.tvOk(tvPrompt.handle))
            assertTrue(withContext(Dispatchers.IO) { phoneOperation.allow() })

            awaitStatus(wiring.backend, "op-e2e-1") { it is TvHandoffStatus.Playing }
            assertTrue("TV must launch player", tvHost.navigations.get() >= 1)
            sendJob.join()
            assertEquals(
                "fresh active-profile phone position must advance older TV position",
                listOf(FakeTvResumeStore.Write(4, 1001, 62_056L, 310_656L)),
                tvResumeStore.writes.toList(),
            )
            assertEquals(62_056L, tvResumeStore.read(4, 1001)?.position)
            assertProductionChooserShows(wiring, tvDeviceId, episode)

            // Second send AFTER SUCCESS: terminal Playing must not block a fresh operation.
            val afterSuccessReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-after-success")
            val afterSuccessJob = scope.launch { wiring.backend.send(tvDeviceId, afterSuccessReq) }
            awaitStatus(wiring.backend, "op-after-success") { it is TvHandoffStatus.Playing }
            assertTrue("second send after success must launch a new handoff", tvHost.navigations.get() >= 2)
            afterSuccessJob.join()

            // Disconnect after Playing ends the phone target; reconnect replaces the session.
            phoneDeviceName = "Pixel 9 Pro"
            phoneRuntime.disconnect()
            val goneDeadline = System.nanoTime() + 5_000_000_000L
            while (phoneRuntime.targets.value.isNotEmpty() && System.nanoTime() < goneDeadline) {
                delay(20)
            }
            assertTrue(phoneRuntime.targets.value.isEmpty())
            // Disconnected paired target: send begins Connecting and auto-reconnects with backoff within 10s.
            val directReadEntered = java.util.concurrent.CountDownLatch(1)
            val releaseDirectRead = java.util.concurrent.CountDownLatch(1)
            phoneCache.onRead = {
                directReadEntered.countDown()
                releaseDirectRead.await(5, TimeUnit.SECONDS)
            }
            reconnectHandshakeArmed.set(true)
            val direct = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-direct")
            val directJob = scope.launch { wiring.backend.send(tvDeviceId, direct) }
            try {
                assertTrue(
                    "direct send preflight cache read entered",
                    directReadEntered.await(5, TimeUnit.SECONDS),
                )
                // Initial Sending is published before preflight cache.read; barrier makes this deterministic.
                val initial = wiring.backend.status.value
                assertEquals("op-e2e-direct", initial.operationId)
                assertTrue(initial.status is TvHandoffStatus.Sending)
            } finally {
                releaseDirectRead.countDown()
                phoneCache.onRead = null
            }
            // Reconnect is gated BEFORE the Noise handshake publishes a fresh live target.
            try {
                assertTrue(
                    "reconnect handshake reached deterministic gate",
                    reconnectHandshakeEntered.await(5, TimeUnit.SECONDS),
                )
                assertTrue("fresh live session not published while handshake gated", phoneRuntime.targets.value.isEmpty())
                val stateField = TvLinkPhoneHandoff::class.java.getDeclaredField("state").apply { isAccessible = true }
                val coreField = TvLinkPhoneHandoff::class.java.getDeclaredField("core").apply { isAccessible = true }
                val connectingState = stateField.get(wiring.backend) as PhoneActorState
                assertTrue(
                    "before old close phase=${connectingState.phase.javaClass.simpleName} failure=${(connectingState.status as? TvHandoffStatus.CantPlay)?.failure}",
                    connectingState.phase is PhoneConnecting,
                )
                val connecting = connectingState.phase as PhoneConnecting
                assertEquals("op-e2e-direct", connecting.op.uiOperationId)
                val connectingOpId = connecting.op.actorOpId
                val connectingDeadline = connecting.connectDeadlineMs
                // Old session-close queued after actual actor Connecting, while live session is still absent.
                wiring.backend.onSessionDisconnected()
                val oldCloseProcessed = java.util.concurrent.CountDownLatch(1)
                val core = coreField.get(wiring.backend) as HandoffActorCore
                assertTrue(core.post { oldCloseProcessed.countDown() })
                assertTrue(
                    "old close processed before fresh session",
                    oldCloseProcessed.await(5, TimeUnit.SECONDS),
                )
                val afterClose = stateField.get(wiring.backend) as PhoneActorState
                assertTrue(
                    "after old close phase=${afterClose.phase.javaClass.simpleName} failure=${(afterClose.status as? TvHandoffStatus.CantPlay)?.failure}",
                    afterClose.phase is PhoneConnecting,
                )
                val preserved = afterClose.phase as PhoneConnecting
                assertEquals(connectingOpId, preserved.op.actorOpId)
                assertEquals("op-e2e-direct", preserved.op.uiOperationId)
                assertEquals(connectingDeadline, preserved.connectDeadlineMs)
                assertEquals(connectingState.inFlight, afterClose.inFlight)
                assertTrue(afterClose.status is TvHandoffStatus.Sending)
                assertEquals("op-e2e-direct", wiring.backend.status.value.operationId)
                assertTrue(wiring.backend.status.value.status is TvHandoffStatus.Sending)
                assertTrue("fresh live session still absent before release", phoneRuntime.targets.value.isEmpty())
            } finally {
                releaseReconnectHandshake.countDown()
            }
            awaitStatus(wiring.backend, "op-e2e-direct") { it is TvHandoffStatus.Playing }
            assertEquals("op-e2e-direct", wiring.backend.status.value.operationId)
            val renameDeadline = System.nanoTime() + 5_000_000_000L
            while (tvStateStore.peer(pairedPhoneId)?.name != "Pixel 9 Pro" && System.nanoTime() < renameDeadline) {
                delay(20)
            }
            assertEquals("reconnect rename must update only the authenticated peer", "Pixel 9 Pro", tvStateStore.peer(pairedPhoneId)?.name)
            assertEquals("reconnect rename must stay durable", "Pixel 9 Pro", TvLinkStateStore(tvDir).peer(pairedPhoneId)?.name)
            assertEquals(1, tvStateStore.peers().size)
            assertTrue("TV must launch direct Handoff after automatic reconnect", tvHost.navigations.get() >= 3)
            directJob.join()
            assertProductionChooserShows(wiring, tvDeviceId, episode)

            // Second send AFTER RECONNECT: the fresh session must accept another operation.
            val afterReconnectReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-after-reconnect")
            val afterReconnectJob = scope.launch { wiring.backend.send(tvDeviceId, afterReconnectReq) }
            awaitStatus(wiring.backend, "op-after-reconnect") { it is TvHandoffStatus.Playing }
            assertTrue("second send after reconnect must launch", tvHost.navigations.get() >= 4)
            afterReconnectJob.join()

            // Fresh explicit consent with phone-first approval order still launches once.
            assertTrue(phoneBindingStore.forgetPeer(tvDeviceId))
            assertTrue(tvBindingStore.forgetPeer(pairedPhoneId))
            val phoneFirstReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-phone-first")
            val phoneFirstJob = scope.launch { wiring.backend.send(tvDeviceId, phoneFirstReq) }
            val pfPhonePrompt = awaitPhonePrompt(wiring.backend)
            val pfTvPrompt = awaitTvPrompt(receiverPort)
            assertEquals("renamed phone name must reach approval prompt", "Pixel 9 Pro", pfTvPrompt.prompt.phoneName)
            assertEquals("Pixel 9 Pro", pfPhonePrompt.phoneName)
            val pfHandle = requireNotNull(wiring.backend.promptOwner(pfPhonePrompt.requestId))
            assertTrue(withContext(Dispatchers.IO) { pfHandle.allow() })
            val beforePhoneFirst = tvHost.navigations.get()
            delay(150)
            assertTrue("phone approval alone must not launch", tvHost.navigations.get() == beforePhoneFirst)
            assertTrue(receiverPort.promptRendered(pfTvPrompt.handle, resumed = true))
            assertTrue(receiverPort.tvOk(pfTvPrompt.handle))
            awaitStatus(wiring.backend, "op-e2e-phone-first") { it is TvHandoffStatus.Playing }
            assertTrue("TV must launch phone-first approved handoff", tvHost.navigations.get() == beforePhoneFirst + 1)
            phoneFirstJob.join()

            // Existing empty-link preflight failure remains covered.
            val preflightFailureReq = SendToTvRequest(episode, emptyList(), emptyList(), operationId = "op-e2e-preflight-failure")
            val preflightFailureJob = scope.launch { wiring.backend.send(tvDeviceId, preflightFailureReq) }
            awaitStatus(wiring.backend, "op-e2e-preflight-failure") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.NO_LINKS
            }
            preflightFailureJob.join()

            // Real TV refusal over the socket: proven NOT_RUN before navigation -> TV REJECTED not_ready.
            val beforeTvRefusal = tvHost.navigations.get()
            tvHost.forcedOutcome = TvNavigationOutcome.NOT_RUN
            val refusalReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-e2e-tv-refusal")
            val refusalJob = scope.launch { wiring.backend.send(tvDeviceId, refusalReq) }
            awaitStatus(wiring.backend, "op-e2e-tv-refusal") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.NOT_READY && it.detail == null
            }
            refusalJob.join()
            assertEquals("TV refusal before navigation must not navigate", beforeTvRefusal, tvHost.navigations.get())

            // Terminal TV-refusal card remains visible, then a second send AFTER FAILURE starts a new op.
            tvHost.forcedOutcome = null
            val beforeAfterFailure = tvHost.navigations.get()
            val afterFailureReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-after-failure")
            val afterFailureJob = scope.launch { wiring.backend.send(tvDeviceId, afterFailureReq) }
            awaitStatus(wiring.backend, "op-after-failure") { it is TvHandoffStatus.Playing }
            assertTrue("second send after TV refusal must launch", tvHost.navigations.get() == beforeAfterFailure + 1)
            afterFailureJob.join()


            // Decline each side on explicit new consent.
            assertTrue(phoneBindingStore.forgetPeer(tvDeviceId))
            assertTrue(tvBindingStore.forgetPeer(pairedPhoneId))
            val declinePhoneReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-decline-phone")
            val declinePhoneJob = scope.launch { wiring.backend.send(tvDeviceId, declinePhoneReq) }
            val declinePhonePrompt = awaitPhonePrompt(wiring.backend)
            awaitTvPrompt(receiverPort)
            val declinePhoneHandle = requireNotNull(wiring.backend.promptOwner(declinePhonePrompt.requestId))
            assertTrue(withContext(Dispatchers.IO) { declinePhoneHandle.cancel() })
            awaitStatus(wiring.backend, "op-decline-phone") { it == TvHandoffStatus.Declined }
            declinePhoneJob.join()
            val tvClearDeadline = System.nanoTime() + 2_000_000_000L
            while (receiverPort.prompt.value != null && System.nanoTime() < tvClearDeadline) delay(20)
            delay(50)

            val declineTvReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-decline-tv")
            val declineTvJob = scope.launch { wiring.backend.send(tvDeviceId, declineTvReq) }
            awaitPhonePrompt(wiring.backend)
            val declineTvPrompt = awaitTvPrompt(receiverPort)
            assertTrue(receiverPort.promptRendered(declineTvPrompt.handle, resumed = true))
            assertTrue(receiverPort.tvCancel(declineTvPrompt.handle))
            awaitStatus(wiring.backend, "op-decline-tv") { it == TvHandoffStatus.Declined }
            declineTvJob.join()
            delay(100)

            // Reconnect during an active prompt ends the old op locally and clears its owner.
            val reconnectReq = SendToTvRequest(episode, listOf(link), emptyList(), operationId = "op-reconnect-prompt")
            val reconnectJob = scope.launch { wiring.backend.send(tvDeviceId, reconnectReq) }
            val reconnectPrompt = awaitPhonePrompt(wiring.backend)
            awaitTvPrompt(receiverPort)
            phoneRuntime.disconnect()
            awaitStatus(wiring.backend, "op-reconnect-prompt") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.DISCONNECTED && it.canPlayHere
            }
            assertNull(wiring.backend.promptOwner(reconnectPrompt.requestId))
            reconnectJob.join()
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
