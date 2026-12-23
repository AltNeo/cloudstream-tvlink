package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState
import com.lagradost.cloudstream3.tvlink.ProfileConsentRole
import com.lagradost.cloudstream3.tvlink.TvLinkProfileConsent
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffCoordinatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val tvId = "tv-1"
    private val phoneId = "phone-1"
    private val parentId = 2001
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")

    private fun newStore(): ProfileBindingStore {
        val root = Files.createTempDirectory("tvlink-coordinator-test").toFile()
        return ProfileBindingStore(File(root, "tvlink"))
    }

    private fun seedBinding(store: ProfileBindingStore) {
        assertTrue(
            store.recordApprovedBinding(
                authenticatedPeerId = tvId,
                requestId = "seed-request",
                bindingId = bindingId,
                phoneProfile = phoneProfile,
                tvProfile = tvProfile,
                phoneDecision = ProfileBindingDecision("seed-request", true, bindingId),
                tvDecision = ProfileBindingDecision("seed-request", true, bindingId),
            ),
        )
    }

    private fun session(
        peerId: String = tvId,
        localDeviceId: String = phoneId,
        token: String = "session-token-1",
        generation: Long = 1L,
        profile: ProfileSnapshot? = phoneProfile,
    ) = ProfileBindingSessionContext(
        authenticatedPeerId = peerId,
        localDeviceId = localDeviceId,
        sessionToken = token,
        sessionGeneration = generation,
        pinned = true,
        authenticated = true,
        playGranted = true,
        eligibleLocalHost = true,
        localAuthorized = true,
        localProfile = profile,
        localDeviceName = "Pixel 9",
    )

    private fun header(id: Int = parentId, url: String = "https://media.example/show-from-cache") =
        DownloadObjects.DownloadHeaderCached(
            apiName = "PlaceholderProvider",
            url = url,
            type = TvType.TvSeries,
            name = "Placeholder Show",
            poster = "https://media.example/poster.jpg",
            cacheTime = 123L,
            id = id,
        )

    private fun episode(parent: Int = parentId, position: Long = 12_345L) = ResultEpisode(
        headerName = "Placeholder Show",
        name = "Placeholder Episode",
        poster = "https://media.example/episode-poster.jpg",
        episode = 2,
        seasonIndex = 0,
        season = 1,
        data = "https://media.example/episode/data",
        apiName = "PlaceholderProvider",
        id = 6001,
        index = 1,
        position = position,
        duration = 67_890L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = parent,
        videoWatchState = VideoWatchState.None,
        totalEpisodeIndex = 2,
        airDate = 1_700_000_000_000L,
        runTime = 24,
    )

    @Suppress("DEPRECATION")
    private fun link(
        source: String = "PlaceholderSource",
        name: String = "Placeholder Direct",
        url: String = "https://media.example/video.mp4",
        type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        headers: Map<String, String> = mapOf("User-Agent" to "PlaceholderUA/1.0"),
    ) = ExtractorLink(
        source = source,
        name = name,
        url = url,
        referer = "https://media.example/watch",
        quality = 720,
        headers = headers,
        extractorData = null,
        type = type,
        audioTracks = emptyList(),
    )

    private fun subtitle() = SubtitleData(
        originalName = "English",
        nameSuffix = "EN",
        url = "https://media.example/subs/en.vtt",
        origin = SubtitleOrigin.URL,
        mimeType = "text/vtt",
        headers = mapOf("User-Agent" to "PlaceholderUA/1.0"),
        languageCode = "en",
    )

    private fun request(
        operationId: String,
        links: List<ExtractorLink> = listOf(link()),
        subtitles: List<SubtitleData> = emptyList(),
        position: Long = 12_345L,
    ) = SendToTvRequest(episode(position = position), links, subtitles, operationId)

    private class FakeTransport : HandoffTransportPort {
        var handoffResult = true
        val offers = ArrayList<ProfileBindingOffer>()
        val quotes = ArrayList<ProfileBindingQuote>()
        val decisions = ArrayList<ProfileBindingDecision>()
        val statuses = ArrayList<HandoffStatus>()
        val handoffs = ArrayList<Handoff>()
        val offerBindings = CopyOnWriteArrayList<HandoffTransportBinding>()
        val decisionBindings = CopyOnWriteArrayList<HandoffTransportBinding>()
        val handoffBindings = CopyOnWriteArrayList<HandoffTransportBinding>()
        val decisionThreads = CopyOnWriteArrayList<String>()
        val firstOffer = CountDownLatch(1)
        val secondOffer = CountDownLatch(1)

        override fun sendOffer(offer: ProfileBindingOffer, binding: HandoffTransportBinding): Boolean {
            offers += offer
            offerBindings += binding
            if (offers.size == 1) firstOffer.countDown()
            if (offers.size == 2) secondOffer.countDown()
            return true
        }

        override fun sendQuote(quote: ProfileBindingQuote, binding: HandoffTransportBinding): Boolean =
            true.also { quotes += quote }

        override fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding): Boolean {
            decisions += decision
            decisionBindings += binding
            decisionThreads += Thread.currentThread().name
            return true
        }

        override fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding): Boolean =
            true.also { statuses += status }

        override fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean {
            if (!handoffResult) return false
            handoffs += handoff
            handoffBindings += binding
            return true
        }
    }

    private class FakeSessionPort(var session: ProfileBindingSessionContext?) : HandoffSessionPort {
        override fun currentSession(): ProfileBindingSessionContext? = session
    }

    private class FakeHeaderCache : HeaderCachePort {
        val entries = HashMap<String, DownloadObjects.DownloadHeaderCached>()
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            entries[id] = header
        }

        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private fun counting(prefix: String): () -> String {
        var index = 0
        return { "$prefix-${++index}" }
    }

    private fun backend(
        store: ProfileBindingStore,
        transport: FakeTransport,
        sessionPort: FakeSessionPort,
        cache: FakeHeaderCache,
        clock: () -> Long = { 1_000L },
        consentIds: () -> String = counting("request"),
        handoffIds: () -> String = counting("handoff"),
    ): TvLinkPhoneHandoff {
        cache.write(parentId.toString(), header())
        return TvLinkPhoneHandoff(
            sessionPort = sessionPort,
            transport = transport,
            headerCache = cache,
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = store,
            clockMillis = clock,
            newConsentRequestId = consentIds,
            newHandoffId = handoffIds,
            ioDispatcher = Dispatchers.Unconfined,
            effects = java.util.concurrent.Executor { it.run() },
        ).also {
            it.updateTargets(listOf(TvTarget(tvId, "Living Room TV", ready = true, playGranted = true)))
        }
    }

    @Test
    fun coordinator_uses_cached_header_reuses_binding_and_redacts_payloads() {
        val store = newStore()
        seedBinding(store)
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val backend = backend(store, transport, sessionPort, FakeHeaderCache())
        assertTrue(backend.isSendable(tvId))
        assertEquals(TvHandoffUpdate(null, TvHandoffStatus.Idle), backend.status.value)

        runBlocking {
            backend.send(tvId, request("op-1", subtitles = listOf(subtitle())))
        }
        val handoff = transport.handoffs.single()
        assertEquals("handoff-1", handoff.id)
        assertEquals(phoneId, handoff.profile.peerId)
        assertEquals(bindingId, handoff.profile.bindingId)
        assertEquals("https://media.example/show-from-cache", handoff.header.url)
        assertEquals(12_345L, handoff.startPositionMs)
        assertEquals(1, handoff.subs.size)
        assertEquals(0, handoff.preferredLink)
        assertEquals("op-1", backend.status.value.operationId)
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        assertTrue(transport.offers.isEmpty())
        listOf("media.example", "PlaceholderUA", "session-token").forEach {
            assertFalse(backend.status.value.toString().contains(it))
        }

        // Missing cache header never fabricates a show URL or asks consent.
        val missing = TvLinkPhoneHandoff(
            sessionPort = sessionPort,
            transport = transport,
            headerCache = FakeHeaderCache(),
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = store,
            newConsentRequestId = counting("missing-request"),
            newHandoffId = counting("missing-handoff"),
            ioDispatcher = Dispatchers.Unconfined,
        )
        missing.updateTargets(listOf(TvTarget(tvId, "Living Room TV", ready = true, playGranted = true)))
        runBlocking { missing.send(tvId, request("op-missing")) }
        assertEquals(
            TvHandoffUpdate("op-missing", TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.NO_LINKS)),
            missing.status.value,
        )
        assertEquals(1, transport.handoffs.size)
        assertTrue(transport.offers.isEmpty())
    }

    @Test
    fun coordinator_explicit_consent_sends_once_and_correlates_statuses() {
        val store = newStore()
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val backend = backend(
            store, transport, sessionPort, FakeHeaderCache(),
            consentIds = { "request-consent-1" }, handoffIds = { "handoff-consent-1" },
        )
        val job = scope.launch { backend.send(tvId, request("op-consent")) }
        val offer = transport.offers.single()
        assertEquals("request-consent-1", offer.requestId)
        assertEquals("op-consent", backend.status.value.operationId)
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)

        val quote = ProfileBindingQuote(
            offer.requestId, 4, "Living Room Profile", "Living Room TV", "Pixel 9", bindingId,
        )
        assertTrue(backend.onProfileBindingQuote(quote, requireNotNull(sessionPort.session)))
        assertTrue(backend.consentState.value is ProfileBindingConsentUiState.Prompt)
        val tvApproved = ProfileBindingDecision(offer.requestId, approved = true, bindingId = bindingId)
        assertTrue(backend.onProfileBindingDecision(tvApproved, requireNotNull(sessionPort.session)))
        assertTrue(transport.handoffs.isEmpty())
        val promptHandle = requireNotNull(backend.promptOwner(offer.requestId))
        assertTrue(promptHandle.allow())
        runBlocking { job.join() }
        val handoff = transport.handoffs.single()
        assertEquals("handoff-consent-1", handoff.id)
        assertEquals(bindingId, handoff.profile.bindingId)
        assertEquals(phoneId, handoff.profile.peerId)
        assertNotNull(store.bindingFor(tvId))
        assertFalse(backend.onProfileBindingDecision(tvApproved, requireNotNull(sessionPort.session)))
        assertFalse(promptHandle.allow())
        assertNull(backend.promptOwner(offer.requestId))
        assertEquals(1, transport.handoffs.size)

        assertTrue(backend.onHandoffStatus(HandoffStatus(handoff.id, HandoffState.RECEIVED), requireNotNull(sessionPort.session)))
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        assertTrue(backend.onHandoffStatus(HandoffStatus(handoff.id, HandoffState.STARTED), requireNotNull(sessionPort.session)))
        assertEquals(
            TvHandoffUpdate("op-consent", TvHandoffStatus.Playing("Living Room TV")),
            backend.status.value,
        )
        assertFalse(backend.onHandoffStatus(HandoffStatus("unknown-id", HandoffState.STARTED), requireNotNull(sessionPort.session)))
        assertFalse(backend.onHandoffStatus(HandoffStatus(handoff.id, HandoffState.STARTED), requireNotNull(sessionPort.session)))
    }

    @Test
    fun coordinator_consent_timeout_is_60s_and_play_timeout_starts_after_send() {
        var now = 1_000L
        val store = newStore()
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val backend = backend(
            store, transport, sessionPort, FakeHeaderCache(),
            clock = { now }, consentIds = { "request-timeout" }, handoffIds = { "handoff-timeout" },
        )
        val job = scope.launch { backend.send(tvId, request("op-consent-timeout")) }
        assertEquals(1, transport.offers.size)
        assertFalse(backend.checkTimeouts(now + 10_000L))
        assertFalse(job.isCompleted)
        assertTrue(backend.checkTimeouts(now + PROFILE_CONSENT_TIMEOUT_MS))
        runBlocking { job.join() }
        assertEquals(
            TvHandoffUpdate(
                "op-consent-timeout",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.CONSENT_TIMEOUT),
            ),
            backend.status.value,
        )
        assertEquals("Profile consent timed out", HandoffText.reason(HandoffFailure.CONSENT_TIMEOUT))
        assertTrue(transport.handoffs.isEmpty())
        assertNull(store.bindingFor(tvId))

        val store2 = newStore()
        seedBinding(store2)
        val transport2 = FakeTransport()
        val backend2 = backend(store2, transport2, sessionPort, FakeHeaderCache(), clock = { now })
        now = 2_000L
        runBlocking { backend2.send(tvId, request("op-play-timeout")) }
        assertEquals(1, transport2.handoffs.size)
        assertFalse(backend2.checkTimeouts(now + PROFILE_PLAY_START_TIMEOUT_MS - 1L))
        assertTrue(backend2.checkTimeouts(now + PROFILE_PLAY_START_TIMEOUT_MS))
        assertEquals(
            TvHandoffUpdate(
                "op-play-timeout",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.TIMEOUT),
            ),
            backend2.status.value,
        )
        assertEquals("TV didn't answer", HandoffText.reason(HandoffFailure.TIMEOUT))
    }

    @Test
    fun coordinator_disconnect_cancel_stale_session_and_operation_are_ignored() {
        val store = newStore()
        seedBinding(store)
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val backend = backend(store, transport, sessionPort, FakeHeaderCache())
        runBlocking { backend.send(tvId, request("op-old")) }
        val oldHandoff = transport.handoffs.last()
        val oldSession = sessionPort.session!!
        val newSession = session(token = "session-token-2", generation = 2L)
        sessionPort.session = newSession
        assertFalse(backend.onHandoffStatus(HandoffStatus(oldHandoff.id, HandoffState.STARTED), oldSession))
        backend.onSessionChanged(newSession)
        assertEquals(
            TvHandoffUpdate(
                "op-old",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, canPlayHere = true),
            ),
            backend.status.value,
        )
        assertEquals("TV disconnected \u2014 play here?", HandoffText.reason(HandoffFailure.DISCONNECTED))
        assertFalse(backend.onHandoffStatus(HandoffStatus(oldHandoff.id, HandoffState.STARTED), newSession))

        // A newer operation ignores the previous operation's handoff id.
        runBlocking { backend.send(tvId, request("op-new")) }
        val newHandoff = transport.handoffs.last()
        assertFalse(backend.onHandoffStatus(HandoffStatus(oldHandoff.id, HandoffState.STARTED), newSession))
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        assertTrue(backend.onHandoffStatus(HandoffStatus(newHandoff.id, HandoffState.STARTED), newSession))
        assertEquals("op-new", backend.status.value.operationId)
        assertTrue(backend.status.value.status is TvHandoffStatus.Playing)

        // Cancellation propagates, cancels consent work and publishes no late failure.
        val store2 = newStore()
        val transport2 = FakeTransport()
        val sessionPort2 = FakeSessionPort(session())
        val cancelBackend = backend(
            store2, transport2, sessionPort2, FakeHeaderCache(),
            consentIds = { "request-cancel" }, handoffIds = { "handoff-cancel" },
        )
        val job = scope.launch { cancelBackend.send(tvId, request("op-cancel")) }
        assertEquals(1, transport2.offers.size)
        runBlocking { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertTrue(transport2.handoffs.isEmpty())
        assertFalse(transport2.decisions.last().approved)
        assertFalse(cancelBackend.status.value.status is TvHandoffStatus.CantPlay)
        assertNull(cancelBackend.promptOwner("request-cancel"))
        assertFalse(cancelBackend.onHandoffStatus(HandoffStatus("handoff-cancel", HandoffState.STARTED), requireNotNull(sessionPort2.session)))
        assertTrue(transport2.handoffs.isEmpty())
    }

    @Test
    fun coordinator_all_dropped_partial_survivors_and_exact_rejections() {
        val store = newStore()
        seedBinding(store)
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val backend = backend(store, transport, sessionPort, FakeHeaderCache())
        val healthy = link(
            source = "HealthySource",
            url = "https://media.example/healthy.mp4",
            headers = mapOf("User-Agent" to "PlaceholderUA/1.0", "X-Custom" to "keep-secret"),
        )
        val credential = link(
            source = "CredSource",
            url = "https://media.example/credential.mp4",
            headers = mapOf(
                "User-Agent" to "PlaceholderUA/1.0",
                "Authorization" to "Bearer secret-token",
            ),
        )
        runBlocking {
            backend.send(tvId, request("op-partial", links = listOf(healthy, credential)))
        }
        assertEquals(
            listOf("https://media.example/healthy.mp4"),
            transport.handoffs.single().links.map { (it as com.lagradost.cloudstream3.lanlink.wire.WireLink.Direct).url },
        )
        val partial = backend.status.value
        assertEquals(
            TvHandoffStatus.Sending("Living Room TV", drops = listOf(DroppedSource("CredSource", 1))),
            partial.status,
        )
        assertEquals("Only plays on phone: CredSource (1)", HandoffText.dropNote((partial.status as TvHandoffStatus.Sending).drops))
        listOf("media.example", "secret-token", "keep-secret").forEach {
            assertFalse(partial.status.toString().contains(it))
        }

        val transportPhone = FakeTransport()
        val allPhoneBackend = backend(store, transportPhone, sessionPort, FakeHeaderCache())
        runBlocking {
            allPhoneBackend.send(
                tvId,
                request(
                    "op-all-phone",
                    links = listOf(
                        credential,
                        link(source = "LocalSource", url = "http://localhost/video.mp4"),
                    ),
                ),
            )
        }
        assertEquals(
            TvHandoffUpdate(
                "op-all-phone",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.REQUIRES_PHONE),
            ),
            allPhoneBackend.status.value,
        )
        assertEquals("This source only plays on phone", HandoffText.reason(HandoffFailure.REQUIRES_PHONE))
        assertTrue(transportPhone.offers.isEmpty())
        assertTrue(transportPhone.handoffs.isEmpty())

        val transportDrm = FakeTransport()
        val drmBackend = backend(store, transportDrm, sessionPort, FakeHeaderCache())
        val drm = runBlocking {
            newDrmExtractorLink(
                source = "DrmSource",
                name = "Placeholder DRM",
                url = "https://media.example/drm.mpd",
                type = ExtractorLinkType.DASH,
                uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
            )
        }
        runBlocking { drmBackend.send(tvId, request("op-drm", links = listOf(drm))) }
        assertEquals(
            TvHandoffUpdate("op-drm", TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.UNSUPPORTED)),
            drmBackend.status.value,
        )
        assertEquals("This link can't play on TV", HandoffText.reason(HandoffFailure.UNSUPPORTED))
        assertTrue(transportDrm.offers.isEmpty())

        val transportEmpty = FakeTransport()
        val emptyBackend = backend(store, transportEmpty, sessionPort, FakeHeaderCache())
        runBlocking { emptyBackend.send(tvId, request("op-empty", links = emptyList())) }
        assertEquals(
            TvHandoffUpdate("op-empty", TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.NO_LINKS)),
            emptyBackend.status.value,
        )
        assertEquals("No playable links found", HandoffText.reason(HandoffFailure.NO_LINKS))
        assertTrue(transportEmpty.offers.isEmpty())

        // Finish the earlier partial handoff; a second send is busy, not a supersession.
        val partialHandoff = transport.handoffs.single()
        assertTrue(
            backend.onHandoffStatus(
                HandoffStatus(partialHandoff.id, HandoffState.STARTED),
                requireNotNull(sessionPort.session),
            ),
        )

        // TV rejection reasons map to exact phone lines; only profile_mismatch carries detail.
        val rejections = listOf(
            Triple(HandoffReason.not_ready, null, HandoffFailure.NOT_READY to "Open CloudStream on TV"),
            Triple(HandoffReason.profile_locked, null, HandoffFailure.PROFILE_LOCKED to "PIN-locked profiles aren't supported"),
            Triple(HandoffReason.profile_mismatch, "Guest Profile", HandoffFailure.PROFILE_MISMATCH to "Switch TV profile to Guest Profile"),
            Triple(HandoffReason.profile_mismatch, null, HandoffFailure.PROFILE_MISMATCH to "Switch the TV profile"),
            Triple(HandoffReason.unsupported, null, HandoffFailure.UNSUPPORTED to "This link can't play on TV"),
            Triple(HandoffReason.busy, null, HandoffFailure.BUSY to "TV is busy"),
        )
        var opIndex = 0
        for ((reason, detail, expected) in rejections) {
            val op = "op-reject-${++opIndex}"
            runBlocking { backend.send(tvId, request(op)) }
            val handoff = transport.handoffs.last()
            val status = HandoffStatus(handoff.id, HandoffState.REJECTED, reason, detail)
            assertTrue(backend.onHandoffStatus(status, requireNotNull(sessionPort.session)))
            val cant = backend.status.value.status as TvHandoffStatus.CantPlay
            assertEquals(op, backend.status.value.operationId)
            assertEquals(expected.first, cant.failure)
            assertEquals(expected.second, HandoffText.reason(cant.failure, cant.detail))
        }
    }

    @Test
    fun coordinator_rejects_final_handoff_over_60k_budget_before_transport() {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = "PlaceholderUA/1.0"
        for (index in 0 until 19) headers["X-H$index"] = "v".repeat(300)
        val links = (0 until 20).map { index ->
            link(
                source = "PlaceholderSource",
                name = "Link $index",
                url = "https://media.example/link-$index.mp4",
                headers = headers,
            )
        }

        // Existing binding: final actual-ref encode guard also rejects before transport.
        val store = newStore()
        seedBinding(store)
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val backend = backend(store, transport, sessionPort, FakeHeaderCache())
        runBlocking { backend.send(tvId, request("op-oversize", links = links)) }
        assertEquals(
            TvHandoffUpdate(
                "op-oversize",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.UNSUPPORTED),
            ),
            backend.status.value,
        )
        assertEquals("This link can't play on TV", HandoffText.reason(HandoffFailure.UNSUPPORTED))
        assertTrue(transport.handoffs.isEmpty())
        assertTrue(transport.offers.isEmpty())

        // No existing binding: early pure preflight rejects without Offer/Quote/prompt/store effects.
        val emptyStore = newStore()
        val earlyTransport = FakeTransport()
        val earlyBackend = backend(emptyStore, earlyTransport, sessionPort, FakeHeaderCache())
        runBlocking { earlyBackend.send(tvId, request("op-oversize-no-binding", links = links)) }
        assertEquals(
            TvHandoffUpdate(
                "op-oversize-no-binding",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.UNSUPPORTED),
            ),
            earlyBackend.status.value,
        )
        assertTrue(earlyTransport.offers.isEmpty())
        assertTrue(earlyTransport.quotes.isEmpty())
        assertTrue(earlyTransport.decisions.isEmpty())
        assertTrue(earlyTransport.handoffs.isEmpty())
        assertEquals(ProfileBindingConsentUiState.Idle, earlyBackend.consentState.value)
        assertNull(earlyBackend.bindingConsentPrompt())
        assertNull(emptyStore.bindingFor(tvId))
    }

    @Test
    fun second_send_during_active_op_is_rejected_busy_and_preserves_first() {
        val store = newStore()
        seedBinding(store)
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val enteredOldRead = CountDownLatch(1)
        val releaseOldRead = CountDownLatch(1)
        val reads = AtomicInteger(0)
        val cached = header()
        val blockingCache = object : HeaderCachePort {
            override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) = Unit
            override fun read(id: String): DownloadObjects.DownloadHeaderCached? {
                if (reads.incrementAndGet() == 1) {
                    enteredOldRead.countDown()
                    releaseOldRead.await(5, TimeUnit.SECONDS)
                }
                return cached
            }
        }
        val backend = TvLinkPhoneHandoff(
            sessionPort = sessionPort,
            transport = transport,
            headerCache = blockingCache,
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = store,
            clockMillis = { 1_000L },
            newConsentRequestId = counting("request"),
            newHandoffId = counting("handoff"),
            ioDispatcher = Dispatchers.IO,
        )
        backend.updateTargets(listOf(TvTarget(tvId, "Living Room TV", ready = true, playGranted = true)))

        val oldJob = scope.launch { backend.send(tvId, request("op-old-slow")) }
        assertTrue(enteredOldRead.await(5, TimeUnit.SECONDS))
        // Second send while the first is still mapping is rejected busy, not allowed to supersede.
        runBlocking { backend.send(tvId, request("op-new-fast")) }
        assertEquals(
            TvHandoffUpdate(
                "op-new-fast",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
            ),
            backend.status.value,
        )
        assertEquals("TV is busy", HandoffText.reason(HandoffFailure.BUSY))

        releaseOldRead.countDown()
        runBlocking { oldJob.join() }
        assertEquals(1, transport.handoffs.size)
        assertEquals("op-old-slow", backend.status.value.operationId)
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        assertTrue(
            backend.onHandoffStatus(
                HandoffStatus(transport.handoffs.single().id, HandoffState.STARTED),
                requireNotNull(sessionPort.session),
            ),
        )
        assertEquals("op-old-slow", backend.status.value.operationId)
        assertTrue(backend.status.value.status is TvHandoffStatus.Playing)
    }

    @Test
    fun second_send_during_consent_is_rejected_busy_and_preserves_first_prompt() {
        val store = newStore()
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "coordinator-io").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val cache = FakeHeaderCache()
            cache.write(parentId.toString(), header())
            val backend = TvLinkPhoneHandoff(
                sessionPort = sessionPort,
                transport = transport,
                headerCache = cache,
                capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
                bindingStore = store,
                clockMillis = { 1_000L },
                newConsentRequestId = counting("request"),
                newHandoffId = counting("handoff"),
                ioDispatcher = dispatcher,
            )
            backend.updateTargets(listOf(TvTarget(tvId, "Living Room TV", ready = true, playGranted = true)))

            val firstJob = scope.launch { backend.send(tvId, request("op-super-old")) }
            assertTrue(transport.firstOffer.await(5, TimeUnit.SECONDS))
            val secondJob = scope.launch { backend.send(tvId, request("op-super-new")) }
            runBlocking { secondJob.join() }

            assertEquals(listOf("request-1"), transport.offers.map { it.requestId })
            assertTrue(transport.decisions.isEmpty())
            val consentState = backend.consentState.value
            assertTrue(consentState is ProfileBindingConsentUiState.WaitingForQuote)
            assertEquals(
                "request-1",
                (consentState as ProfileBindingConsentUiState.WaitingForQuote).requestId,
            )
            assertEquals(
                TvHandoffUpdate(
                    "op-super-new",
                    TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
                ),
                backend.status.value,
            )
            assertTrue(backend.promptOwner("request-1") != null)
            assertNull(backend.promptOwner("request-2"))
            assertTrue(firstJob.isActive)
            assertEquals("session-token-1", transport.offerBindings.single().session.sessionToken)
            assertEquals(1L, transport.offerBindings.single().session.sessionGeneration)

            runBlocking { firstJob.cancelAndJoin() }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (transport.decisions.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(listOf("request-1"), transport.decisions.map { it.requestId })
            assertEquals(listOf(false), transport.decisions.map { it.approved })
            assertEquals(listOf("coordinator-io"), transport.decisionThreads.toList())
            assertFalse(transport.decisionThreads.contains(Thread.currentThread().name))
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun second_begin_same_id_is_rejected_and_old_tokens_cannot_touch_newer_pending() {
        val store = newStore()
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val router = HandoffTransportRouter(transport)
        val consent = TvLinkProfileConsent(
            role = ProfileConsentRole.PHONE,
            store = store,
            transport = router,
            newBindingId = { bindingId },
            clockMillis = { 1_000L },
        )
        val coordinator = HandoffCoordinator(
            sessionPort = sessionPort,
            transport = transport,
            transportRouter = router,
            consent = consent,
            newConsentRequestId = { "same-request" },
            newHandoffId = { "same-handoff" },
            clockMillis = { 1_000L },
            effects = java.util.concurrent.Executor { it.run() },
        )
        val mapped = WireMapper.map(
            header = header(),
            episode = episode(),
            links = listOf(link()),
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            subtitles = emptyList(),
        )
        val firstToken = coordinator.begin("op-same")
        assertTrue(firstToken > 0L)
        // A second send with the same id while active is rejected, never superseding.
        assertEquals(0L, coordinator.begin("op-same"))
        coordinator.cancelOperation(firstToken, "op-same")

        val token = coordinator.begin("op-same")
        assertTrue(token > firstToken)
        val job = scope.launch {
            coordinator.send(token, "op-same", tvId, "Living Room TV", mapped, mapped.episode.position)
        }
        assertEquals(1, transport.offers.size)
        assertTrue(coordinator.status.value.status is TvHandoffStatus.Sending)

        // Old token callbacks remain fenced by exact operation token + id ownership.
        coordinator.cancelOperation(firstToken, "op-same")
        assertTrue(coordinator.status.value.status is TvHandoffStatus.Sending)
        assertTrue(transport.decisions.isEmpty())
        assertTrue(job.isActive)

        coordinator.reject(firstToken, "op-same", "Living Room TV", HandoffFailure.NOT_READY)
        assertEquals("op-same", coordinator.status.value.operationId)
        assertTrue(coordinator.status.value.status is TvHandoffStatus.Sending)

        runBlocking { job.cancelAndJoin() }
        assertEquals(1, transport.decisions.size)
        assertFalse(transport.decisions.single().approved)
        assertEquals("same-request", transport.decisions.single().requestId)
        assertEquals("session-token-1", transport.decisionBindings.single().session.sessionToken)
    }

    // ----- operation lifecycle (one op per send, handles, absolute deadlines) -----

    private fun consenting(
        now: () -> Long = { 1_000L },
        ids: () -> String = { "request-op" },
        effects: java.util.concurrent.Executor? = null,
    ): Triple<TvLinkPhoneHandoff, FakeTransport, FakeSessionPort> {
        val transport = FakeTransport()
        val sessionPort = FakeSessionPort(session())
        val cache = FakeHeaderCache().also { it.write(parentId.toString(), header()) }
        val backend = TvLinkPhoneHandoff(
            sessionPort = sessionPort,
            transport = transport,
            headerCache = cache,
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = newStore(),
            clockMillis = now,
            newConsentRequestId = ids,
            newHandoffId = counting("handoff"),
            ioDispatcher = Dispatchers.Unconfined,
            effects = effects ?: java.util.concurrent.Executor { it.run() },
        ).also {
            it.updateTargets(listOf(TvTarget(tvId, "Living Room TV", ready = true, playGranted = true)))
        }
        return Triple(backend, transport, sessionPort)
    }

    @Test
    fun consent_deadline_is_absolute_and_quote_does_not_reset_it() {
        var now = 1_000L
        val (backend, transport, sessionPort) = consenting(now = { now })
        val job = scope.launch { backend.send(tvId, request("op-abs")) }
        val offer = transport.offers.single()
        now = 51_000L
        val quote = ProfileBindingQuote(offer.requestId, 4, "Living Room Profile", "Living Room TV", "Pixel 9", bindingId)
        assertTrue(backend.onProfileBindingQuote(quote, requireNotNull(sessionPort.session)))
        assertFalse(backend.checkTimeouts(60_999L))
        assertTrue(backend.checkTimeouts(61_000L))
        runBlocking { job.join() }
        assertTrue(backend.status.value.status is TvHandoffStatus.CantPlay)
        assertNull(backend.promptOwner(offer.requestId))
    }

    @Test
    fun lost_notification_ends_locally_without_remote_and_clears_prompt() {
        val (backend, transport, sessionPort) = consenting()
        transport.decisions.clear()
        val job = scope.launch { backend.send(tvId, request("op-lost")) }
        val offer = transport.offers.single()
        assertTrue(backend.checkTimeouts(1_000L + PROFILE_CONSENT_TIMEOUT_MS))
        runBlocking { job.join() }
        // Cancel notification is best effort; no retry and no dependence on any remote reply.
        assertEquals(1, transport.decisions.size)
        assertFalse(backend.checkTimeouts(1_000L + PROFILE_CONSENT_TIMEOUT_MS + 1))
        assertEquals(1, transport.decisions.size)
        assertNull(backend.promptOwner(offer.requestId))
        assertEquals(
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.CONSENT_TIMEOUT),
            backend.status.value.status,
        )
    }

    @Test
    fun dead_handle_after_end_is_inert_and_logs_only_operation_name() {
        val logs = ArrayList<String>()
        val old = com.lagradost.cloudstream3.tvlink.TvLinkLog.sink
        com.lagradost.cloudstream3.tvlink.TvLinkLog.sink = { logs += it }
        try {
            var n = 0
            val (backend, transport, _) = consenting(ids = { "request-${++n}" })
            val job1 = scope.launch { backend.send(tvId, request("op-1")) }
            val handle = requireNotNull(backend.promptOwner("request-1"))
            assertTrue(handle.cancel())
            runBlocking { job1.join() }
            assertFalse(handle.allow())
            assertFalse(handle.cancel())
            assertNull(backend.promptOwner("request-1"))

            // After the first operation ends, a fresh send is accepted with a new request id.
            val job2 = scope.launch { backend.send(tvId, request("op-2")) }
            assertNotNull(backend.promptOwner("request-2"))
            assertTrue(logs.any { it.contains("dead-handle") })
            assertTrue(logs.none { it.contains("request-") || it.contains("op-1") || it.contains("op-2") })
            runBlocking { job2.cancelAndJoin() }
            assertTrue(transport.handoffs.isEmpty())
        } finally {
            com.lagradost.cloudstream3.tvlink.TvLinkLog.sink = old
        }
    }

    @Test
    fun second_send_during_consent_is_rejected_busy_without_resetting_first_deadline() {
        var now = 1_000L
        val (backend, transport, sessionPort) = consenting(now = { now })
        val job = scope.launch { backend.send(tvId, request("op-first")) }
        val firstOffer = transport.offers.single()
        assertEquals("request-1", firstOffer.requestId)
        val handle = requireNotNull(backend.promptOwner("request-1"))
        now = 50_000L
        runBlocking { backend.send(tvId, request("op-second")) }
        assertEquals(
            TvHandoffUpdate(
                "op-second",
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
            ),
            backend.status.value,
        )
        assertEquals(1, transport.offers.size)
        assertTrue(transport.decisions.isEmpty())
        val consentState = backend.consentState.value
        assertTrue(consentState is ProfileBindingConsentUiState.WaitingForQuote)
        assertEquals(
            "request-1",
            (consentState as ProfileBindingConsentUiState.WaitingForQuote).requestId,
        )
        assertNotNull(backend.promptOwner("request-1"))
        assertNull(backend.promptOwner("request-2"))

        // Quote does not reset the 60 s window started by the first Offer at t=1000.
        val quote = ProfileBindingQuote(
            "request-1", 4, "Living Room Profile", "Living Room TV", "Pixel 9", bindingId,
        )
        assertTrue(backend.onProfileBindingQuote(quote, requireNotNull(sessionPort.session)))
        assertTrue(backend.consentState.value is ProfileBindingConsentUiState.Prompt)
        assertTrue(backend.promptOwner("request-1") === handle)
        assertFalse(backend.checkTimeouts(60_999L))
        assertTrue(backend.checkTimeouts(61_000L))
        runBlocking { job.join() }
        assertEquals("op-first", backend.status.value.operationId)
        val ended = backend.status.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.CONSENT_TIMEOUT, ended.failure)
        assertNull(backend.promptOwner("request-1"))
        assertEquals(listOf("request-1"), transport.decisions.map { it.requestId })
        assertTrue(transport.handoffs.isEmpty())
    }

    @Test
    fun disconnect_during_consent_and_sending_each_end_once_with_play_here() {
        val (backend, transport, _) = consenting()
        val job = scope.launch { backend.send(tvId, request("op-dc-consent")) }
        assertEquals(1, transport.offers.size)
        backend.onSessionDisconnected()
        runBlocking { job.join() }
        val consentEnd = backend.status.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.DISCONNECTED, consentEnd.failure)
        assertTrue(consentEnd.canPlayHere)

        val store = newStore()
        seedBinding(store)
        val t2 = FakeTransport()
        val sp2 = FakeSessionPort(session())
        val sending = backend(store, t2, sp2, FakeHeaderCache())
        runBlocking { sending.send(tvId, request("op-dc-sending")) }
        assertEquals(1, t2.handoffs.size)
        sending.onSessionDisconnected()
        val ended = sending.status.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.DISCONNECTED, ended.failure)
        assertTrue(ended.canPlayHere)
        // Late status after end is ignored; terminal result is not revived.
        assertFalse(sending.onHandoffStatus(HandoffStatus(t2.handoffs.single().id, HandoffState.STARTED), session()))
        assertTrue(sending.status.value.status is TvHandoffStatus.CantPlay)
    }

    @Test
    fun late_decision_after_end_and_double_tap_send_nothing() {
        val (backend, transport, sessionPort) = consenting()
        val job = scope.launch { backend.send(tvId, request("op-late")) }
        val offer = transport.offers.single()
        val handle = requireNotNull(backend.promptOwner(offer.requestId))
        assertTrue(handle.cancel())
        assertFalse(handle.cancel())
        assertFalse(handle.allow())
        runBlocking { job.join() }
        val approved = ProfileBindingDecision(offer.requestId, approved = true, bindingId = bindingId)
        assertFalse(backend.onProfileBindingDecision(approved, requireNotNull(sessionPort.session)))
        assertTrue(transport.handoffs.isEmpty())
        assertEquals(TvHandoffStatus.Declined, backend.status.value.status)
    }

    @Test
    fun reconnect_with_new_session_during_prompt_ends_old_operation() {
        val (backend, transport, sessionPort) = consenting()
        val job = scope.launch { backend.send(tvId, request("op-reconnect")) }
        val offer = transport.offers.single()
        val handle = requireNotNull(backend.promptOwner(offer.requestId))
        sessionPort.session = session(token = "session-token-2", generation = 2L)
        backend.onSessionChanged(sessionPort.session)
        runBlocking { job.join() }
        assertFalse(handle.allow())
        assertTrue(transport.handoffs.isEmpty())
        assertTrue(backend.status.value.status is TvHandoffStatus.CantPlay)
    }

    @Test
    fun stale_start_is_skipped_by_owner_guard_after_old_operation_ended() {
        val queued = ArrayList<Runnable>()
        var n = 0
        val (backend, transport, _) = consenting(
            ids = { "request-${++n}" },
            effects = java.util.concurrent.Executor { queued += it },
        )
        val job1 = scope.launch { backend.send(tvId, request("op-a")) }
        runBlocking { job1.cancelAndJoin() }
        val job2 = scope.launch { backend.send(tvId, request("op-b")) }
        assertTrue(transport.offers.isEmpty())
        queued.toList().forEach { it.run() }
        assertEquals(listOf("request-2"), transport.offers.map { it.requestId })
        assertTrue(transport.decisions.isEmpty())
        assertEquals("op-b", backend.status.value.operationId)
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        runBlocking { job2.cancelAndJoin() }
    }

    @Test
    fun full_effect_queue_fails_closed_without_hanging() {
        val (backend, transport, _) = consenting(
            effects = java.util.concurrent.Executor { throw java.util.concurrent.RejectedExecutionException() },
        )
        runBlocking { backend.send(tvId, request("op-full")) }
        assertTrue(transport.offers.isEmpty())
        assertTrue(backend.status.value.status is TvHandoffStatus.CantPlay)
    }
}
