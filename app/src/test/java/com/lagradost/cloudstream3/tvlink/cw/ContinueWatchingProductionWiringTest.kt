package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.tvlink.TvLinkReceiverSessionPort
import com.lagradost.cloudstream3.tvlink.handoff.HandoffSessionPort
import com.lagradost.cloudstream3.tvlink.handoff.HandoffTransportBinding
import com.lagradost.cloudstream3.tvlink.handoff.HandoffTransportPort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.PhoneResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBinding
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilities
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilityLookup
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionWriter
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import com.lagradost.cloudstream3.tvlink.handoff.WirePlaybackMapper
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingProductionWiringTest {
    private val peerId = "peer-A"
    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")
    private val correlationId = "cw-prod-1"
    private val parentId = 2001
    private val episodeId = 3002
    private val tvSavedPosition = 50_000L
    private val handoffPosition = 100_000L

    private class FakePhoneTransport : HandoffTransportPort {
        val handoffs = CopyOnWriteArrayList<Handoff>()
        var onHandoff: ((Handoff) -> Unit)? = null
        override fun sendOffer(offer: com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer, binding: HandoffTransportBinding) = true
        override fun sendQuote(quote: com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote, binding: HandoffTransportBinding) = true
        override fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding) = true
        override fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding) = true
        override fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean {
            handoffs += handoff
            onHandoff?.invoke(handoff)
            return true
        }
    }

    private class FakePhoneSessionPort(var session: ProfileBindingSessionContext) : HandoffSessionPort {
        override fun currentSession(): ProfileBindingSessionContext? = session
    }

    private class FailingPhoneCache : HeaderCachePort {
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            throw AssertionError("phone CW must not write header cache")
        }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? {
            throw AssertionError("phone CW must use transient header override")
        }
    }

    private class FakeTvCache : HeaderCachePort {
        val entries = HashMap<String, DownloadObjects.DownloadHeaderCached>()
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) { entries[id] = header }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private class FakeTvHost : TvLaunchHostPort {
        val navigations = AtomicInteger()
        val captures = AtomicInteger()
        var onCapture: ((Int) -> Unit)? = null
        private val host = Any()
        private val auth = Any()
        override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot {
            val count = captures.incrementAndGet()
            onCapture?.invoke(count)
            return TvLaunchHostSnapshot(
                kind = TvLaunchHostKind.MAIN,
                instance = host,
                profile = ProfileSnapshot(4, "Living Room Profile"),
                authorization = auth,
                caller = TvLaunchCaller(authenticatedPeerId, hasPlayGrant = true),
            )
        }
        override suspend fun transitionSettingsToMain(
            settingsSnapshot: TvLaunchHostSnapshot,
            authenticatedPeerId: String,
        ): TvLaunchHostSnapshot = captureSnapshot(authenticatedPeerId)
        override fun navigateToPlayer(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): Boolean = session.withLive {
            navigations.incrementAndGet()
            onAccepted()
            true
        } ?: false
    }

    private class FakeTvResumeStore : TvResumePositionStore {
        val writes = CopyOnWriteArrayList<Triple<Int, Int, Long>>()
        var saved: PosDur? = null
        var onRead: (() -> Unit)? = null
        override fun read(accountKeyIndex: Int, episodeId: Int): PosDur? {
            onRead?.invoke()
            return saved
        }
        override fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
            writes += Triple(accountKeyIndex, episodeId, position)
            saved = PosDur(position, duration)
        }
    }

    private class TestCwHook(private val profile: ProfileSnapshot) : ContinueWatchingTvHook {
        val core = ContinueWatchingCore()
        val receiptCalls = CopyOnWriteArrayList<Boolean>()
        val beforeWriteCalls = CopyOnWriteArrayList<Boolean>()
        val claimCalls = CopyOnWriteArrayList<Boolean>()
        val launched = CopyOnWriteArrayList<Int>()

        fun begin(request: ContinueWatchingRequest, phone: CwLivePhone, nowMs: Long) {
            core.begin(request, phone, profile, nowMs)
        }
        override fun onHandoffReceipt(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean {
            val ok = core.acceptHandoffReceipt(
                session.authenticatedPeerId, session.sessionToken, session.sessionGeneration,
                handoff.id, handoff.correlationId ?: "", handoff.header.id, handoff.episode.parentId,
                handoff.episode.id, handoff.episode.episode, handoff.episode.season, profile,
            )
            receiptCalls += ok
            return ok
        }
        override fun onHandoffBeforeWrite(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean {
            val ok = core.checkBeforeWrite(
                session.authenticatedPeerId, session.sessionToken, session.sessionGeneration,
                handoff.id, handoff.correlationId ?: "", handoff.header.id, handoff.episode.parentId,
                handoff.episode.id, handoff.episode.episode, handoff.episode.season, profile,
            )
            beforeWriteCalls += ok
            return ok
        }
        override fun onHandoffClaimNavigation(session: ReceiverSessionTransport, handoff: Handoff, profile: ProfileSnapshot?): Boolean {
            val ok = core.claimNavigation(
                session.authenticatedPeerId, session.sessionToken, session.sessionGeneration,
                handoff.id, handoff.correlationId ?: "", handoff.header.id, handoff.episode.parentId,
                handoff.episode.id, handoff.episode.episode, handoff.episode.season, profile,
            )
            claimCalls += ok
            return ok
        }
        override fun onHandoffLaunched(session: ReceiverSessionTransport, handoff: Handoff) {
            launched += handoff.header.id
            core.noteAcceptedSender(handoff.header.id, session.authenticatedPeerId)
        }
    }

    private inner class Harness {
        val root: File = Files.createTempDirectory("tvlink-cw-prod").toFile()
        val tvStore = ProfileBindingStore(File(root, "tv-bindings"))
        val phoneStore = ProfileBindingStore(File(root, "phone-bindings"))
        val phoneTransport = FakePhoneTransport()
        val phoneCache = FailingPhoneCache()
        val tvCache = FakeTvCache()
        val tvResume = FakeTvResumeStore().apply { saved = PosDur(tvSavedPosition, 300_000L) }
        val host = FakeTvHost()
        val hook = TestCwHook(tvProfile)
        val tvStatuses = CopyOnWriteArrayList<HandoffStatus>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val live = AtomicBoolean(true)
        lateinit var phoneBackend: TvLinkPhoneHandoff
        lateinit var tvPort: TvLinkReceiverSessionPort
        lateinit var tvSession: ReceiverSessionTransport
        lateinit var phoneSessionPort: FakePhoneSessionPort

        init {
            seed(tvStore)
            seed(phoneStore)
            phoneSessionPort = FakePhoneSessionPort(
                ProfileBindingSessionContext(
                    authenticatedPeerId = peerId,
                    localDeviceId = "phone-local",
                    sessionToken = "token-1",
                    sessionGeneration = 1L,
                    pinned = true,
                    authenticated = true,
                    playGranted = true,
                    eligibleLocalHost = true,
                    localAuthorized = true,
                    localProfile = phoneProfile,
                    localDeviceName = "Pixel 9",
                ),
            )
            phoneBackend = TvLinkPhoneHandoff(
                sessionPort = phoneSessionPort,
                transport = phoneTransport,
                headerCache = phoneCache,
                capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
                bindingStore = phoneStore,
                clockMillis = { 1_000L },
                newConsentRequestId = { "req-1" },
                newHandoffId = { "handoff-1" },
                ioDispatcher = Dispatchers.Unconfined,
                effects = java.util.concurrent.Executor { it.run() },
                effectScope = scope,
                phoneResumePositionStore = object : PhoneResumePositionStore {
                    override fun read(episodeId: Int): PosDur? = null
                },
            )
            phoneBackend.updateTargets(listOf(TvTarget(peerId, "Living Room TV", ready = true, playGranted = true, paired = true)))
            val launcher = com.lagradost.cloudstream3.tvlink.handoff.TvLauncher(
                hostPort = host,
                bindingLookup = { peer -> tvStore.bindingFor(peer) },
                headerCacheWriter = HeaderCacheWriter(cachePort = tvCache, ioDispatcher = Dispatchers.Unconfined, nowMillis = { 1L }),
                mainDispatcher = Dispatchers.Unconfined,
            )
            tvPort = TvLinkReceiverSessionPort(
                store = tvStore,
                launcher = launcher,
                contextProvider = { session ->
                    ProfileBindingSessionContext(
                        authenticatedPeerId = session.authenticatedPeerId,
                        localDeviceId = "tv-local",
                        sessionToken = session.sessionToken,
                        sessionGeneration = session.sessionGeneration,
                        pinned = true,
                        authenticated = session.isLive(),
                        playGranted = true,
                        eligibleLocalHost = true,
                        localAuthorized = true,
                        localProfile = tvProfile,
                        localDeviceName = "Living Room TV",
                    )
                },
                clockMillis = { 1_000L },
                playbackMapper = { WirePlaybackMapper.map(it) },
                resumePositionWriter = TvResumePositionWriter(tvResume, Dispatchers.Unconfined),
                continueWatchingHook = hook,
                phoneNameProvider = { "Phone A" },
            )
            tvSession = ReceiverSessionTransport(
                canonicalSession = Any(),
                authenticatedPeerId = peerId,
                sessionToken = "token-1",
                sessionGeneration = 1L,
                sendEnvelope = { env ->
                    val payload = (WireCodec.decode(WireCodec.encode(env)) as? WireMessage.Known)?.payload
                    if (payload is HandoffStatus) tvStatuses += payload
                    live.get()
                },
                liveCheck = { live.get() },
                authorizePlayCheck = { live.get() },
            )
            tvPort.onSessionOpened(tvSession)
            phoneTransport.onHandoff = { handoff -> tvPort.onPayload(tvSession, handoff) }
        }

        fun registerPending(nowMs: Long = 1_000L) {
            hook.begin(
                ContinueWatchingRequest(
                    requestId = correlationId,
                    apiName = "PlaceholderProvider",
                    url = "https://media.example/watch/show",
                    name = "Placeholder Show",
                    type = WireMediaType.TvSeries,
                    parentId = parentId,
                    episodeId = episodeId,
                    episode = 2,
                    season = 1,
                    positionMs = handoffPosition,
                    durationMs = 300_000L,
                ),
                CwLivePhone(peerId, "token-1", 1L, "Phone A", 1L, true),
                nowMs,
            )
        }

        fun sendRequest() {
            val request = SendToTvRequest(
                episode = ResultEpisode(
                    headerName = "Placeholder Show",
                    name = "Episode 2",
                    poster = "https://media.example/poster.jpg",
                    episode = 2,
                    seasonIndex = 1,
                    season = 1,
                    data = "episode-2-data",
                    apiName = "PlaceholderProvider",
                    id = episodeId,
                    index = 1,
                    position = handoffPosition,
                    duration = 300_000L,
                    score = null,
                    description = null,
                    isFiller = null,
                    tvType = TvType.TvSeries,
                    parentId = parentId,
                    videoWatchState = VideoWatchState.None,
                ),
                links = listOf(link()),
                subtitles = emptyList(),
                correlationId = correlationId,
                headerOverride = DownloadObjects.DownloadHeaderCached(
                    apiName = "PlaceholderProvider",
                    url = "https://media.example/watch/show",
                    type = TvType.TvSeries,
                    name = "Placeholder Show",
                    poster = "https://media.example/poster.jpg",
                    cacheTime = 1L,
                    id = parentId,
                ),
            )
            scope.launch { phoneBackend.send(peerId, request) }
        }

        fun close() {
            try { tvPort.close() } catch (_: Throwable) {}
            try { phoneBackend.close() } catch (_: Throwable) {}
            scope.cancel()
        }
    }

    private fun seed(store: ProfileBindingStore): ProfileBinding = run {
        assertTrue(
            store.recordApprovedBinding(
                authenticatedPeerId = peerId,
                requestId = "seed",
                bindingId = bindingId,
                phoneProfile = phoneProfile,
                tvProfile = tvProfile,
                phoneDecision = ProfileBindingDecision("seed", approved = true, bindingId = bindingId),
                tvDecision = ProfileBindingDecision("seed", approved = true, bindingId = bindingId),
            ),
        )
        store.bindingFor(peerId)!!
    }

    @Suppress("DEPRECATION")
    private fun link(): ExtractorLink = ExtractorLink(
        source = "PlaceholderProvider",
        name = "Direct",
        url = "https://media.example/video.mp4",
        referer = "https://media.example/watch/show",
        quality = 720,
        headers = emptyMap(),
        extractorData = null,
        type = ExtractorLinkType.VIDEO,
        audioTracks = emptyList(),
    )

    private suspend fun awaitTrue(timeoutMs: Long = 4_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            delay(10)
        }
        assertTrue("condition not reached", predicate())
    }

    @Test
    fun production_phone_send_reaches_tv_exact_episode_and_farther_position() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.registerPending()
            delay(30)
            h.sendRequest()
            awaitTrue { h.host.navigations.get() == 1 }
            val handoff = h.phoneTransport.handoffs.single()
            assertEquals(correlationId, handoff.correlationId)
            assertEquals(episodeId, handoff.episode.id)
            assertEquals(parentId, handoff.header.id)
            assertEquals(listOf(parentId), h.hook.launched)
            assertEquals(listOf(100_000L), h.tvResume.writes.map { it.third })
            assertEquals(listOf(true), h.hook.claimCalls)
            assertTrue(h.hook.beforeWriteCalls.single())
            assertNull(h.hook.core.pendingForTest())
        } finally { h.close() }
    }

    @Test
    fun production_cancel_before_write_blocks_position_write_and_navigation() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.registerPending()
            h.tvResume.onRead = { h.hook.core.cancelUser(correlationId) }
            delay(30)
            h.sendRequest()
            awaitTrue { h.phoneTransport.handoffs.size == 1 }
            awaitTrue { h.hook.beforeWriteCalls.isNotEmpty() }
            delay(80)
            assertEquals(0, h.host.navigations.get())
            assertTrue(h.tvResume.writes.isEmpty())
            assertFalse(h.hook.beforeWriteCalls.single())
            assertTrue(h.hook.claimCalls.none { it })
        } finally { h.close() }
    }

    @Test
    fun production_cancel_at_final_navigation_claim_blocks_launch() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.registerPending()
            h.host.onCapture = { count -> if (count == 2) h.hook.core.cancelUser(correlationId) }
            delay(30)
            h.sendRequest()
            awaitTrue { h.phoneTransport.handoffs.size == 1 }
            awaitTrue { h.hook.claimCalls.isNotEmpty() }
            delay(50)
            assertEquals(0, h.host.navigations.get())
            assertTrue(h.hook.beforeWriteCalls.single())
            assertFalse(h.hook.claimCalls.single())
        } finally { h.close() }
    }

    @Test
    fun production_timeout_then_late_handoff_is_rejected_without_launch() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.registerPending(nowMs = 1_000L)
            assertEquals(correlationId, h.hook.core.expire(61_000L)?.requestId)
            h.sendRequest()
            awaitTrue { h.phoneTransport.handoffs.size == 1 }
            awaitTrue { h.tvStatuses.isNotEmpty() }
            delay(60)
            assertEquals(0, h.host.navigations.get())
            assertEquals(HandoffState.REJECTED, h.tvStatuses.single().state)
            assertEquals(HandoffReason.unsupported, h.tvStatuses.single().reason)
            assertTrue(h.hook.claimCalls.isEmpty())
        } finally { h.close() }
    }
}
