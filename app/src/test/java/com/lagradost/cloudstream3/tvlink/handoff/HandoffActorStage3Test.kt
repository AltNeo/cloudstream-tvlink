package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.io.File
import java.nio.file.Files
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class HandoffActorStage3Test {
    @get:Rule val timeout = Timeout.seconds(20)

    private class FakeCache : HeaderCachePort {
        private val entries = HashMap<String, DownloadObjects.DownloadHeaderCached>().apply {
            put(
                "2001",
                DownloadObjects.DownloadHeaderCached(
                    apiName = "PlaceholderProvider",
                    url = "https://media.example/show-from-cache",
                    type = TvType.Movie,
                    name = "Placeholder Show",
                    poster = "https://media.example/poster.jpg",
                    cacheTime = 1L,
                    id = 2001,
                ),
            )
        }
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) { entries[id] = header }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private class FakeTransport(var offerOk: Boolean = true) : HandoffTransportPort {
        val offers = ArrayList<ProfileBindingOffer>()
        val decisions = ArrayList<ProfileBindingDecision>()
        val statuses = ArrayList<HandoffStatus>()
        override fun sendOffer(offer: ProfileBindingOffer, binding: HandoffTransportBinding): Boolean {
            offers += offer
            return offerOk
        }
        override fun sendQuote(quote: ProfileBindingQuote, binding: HandoffTransportBinding): Boolean = false
        override fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding): Boolean {
            decisions += decision
            return true
        }
        override fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding): Boolean {
            statuses += status
            return true
        }
        override fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean = false
    }

    @Suppress("DEPRECATION")
    private fun request(id: String): SendToTvRequest {
        val episode = ResultEpisode(
            headerName = "Placeholder Show", name = null, poster = null, episode = 1, seasonIndex = null,
            season = null, data = "placeholder", apiName = "PlaceholderProvider", id = 1001, index = 0,
            position = 0L, duration = 0L, score = null, description = null, isFiller = null,
            tvType = TvType.Movie, parentId = 2001, videoWatchState = VideoWatchState.None,
        )
        val link = ExtractorLink(
            source = "PlaceholderProvider", name = "Direct", url = "https://media.example/video.mp4",
            referer = "https://media.example/page", quality = 720, headers = mapOf("X-Keep" to "v"),
            type = ExtractorLinkType.VIDEO,
        )
        return SendToTvRequest(episode, listOf(link), emptyList(), operationId = id)
    }

    private fun phoneCtx(peerId: String, token: String = "token-1", gen: Long = 1L) =
        ProfileBindingSessionContext(
            authenticatedPeerId = peerId, localDeviceId = "phone-local", sessionToken = token,
            sessionGeneration = gen, pinned = true, authenticated = true, playGranted = true,
            eligibleLocalHost = true, localAuthorized = true,
            localProfile = ProfileSnapshot(2, "Phone Profile"), localDeviceName = "Pixel 9",
        )

    private fun store(): ProfileBindingStore {
        val dir = File(Files.createTempDirectory("tvlink-actor-test").toFile(), "tvlink")
        return ProfileBindingStore(dir)
    }

    @Test
    fun connecting_deadline_is_absolute_and_explicit_play_here_consumes_original_request_once() = runBlocking<Unit> {
        var now = 1_000L
        val req = request("op-conn")
        val transport = FakeTransport(offerOk = false)
        var session: ProfileBindingSessionContext? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val backend = TvLinkPhoneHandoff(
            sessionPort = object : HandoffSessionPort { override fun currentSession() = session },
            transport = transport,
            headerCache = FakeCache(),
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = store(),
            clockMillis = { now },
            ioDispatcher = Dispatchers.Unconfined,
            effectScope = scope,
            reconnectSaved = { false },
        )
        backend.updateTargets(listOf(TvTarget("peer-A", "Living Room TV", ready = false, playGranted = true, paired = true)))
        val job = launch(Dispatchers.Default) { backend.send("peer-A", req) }
        val startDeadline = System.nanoTime() + 3_000_000_000L
        while (backend.status.value.status !is TvHandoffStatus.Sending && System.nanoTime() < startDeadline) delay(10)
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        assertEquals(req.operationId, backend.status.value.operationId)
        // Before the absolute 10 s deadline the operation stays connecting.
        now = 10_999L
        backend.checkTimeouts(now)
        delay(40)
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        now = 11_000L
        backend.checkTimeouts(now)
        withTimeout(2_000L) { job.join() }
        val status = backend.status.value
        assertEquals(req.operationId, status.operationId)
        val cant = status.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.CONNECT_FAILED, cant.failure)
        assertEquals("Living Room TV", cant.detail)
        assertTrue(cant.canPlayHere)
        assertEquals("Can't reach Living Room TV. Open CloudStream on the TV and try again", HandoffText.reason(cant.failure, cant.detail))
        assertTrue(transport.offers.isEmpty())
        // Late/foreign callbacks after terminal are safe-log no-ops, never resurrect/downgrade.
        backend.deliverMessage(
            com.lagradost.cloudstream3.tvlink.TvLinkPhoneInbound.Status(HandoffStatus("stale", com.lagradost.cloudstream3.lanlink.wire.HandoffState.STARTED)),
            phoneCtx("peer-A"),
        )
        backend.deliverMessage(
            com.lagradost.cloudstream3.tvlink.TvLinkPhoneInbound.Quote(
                ProfileBindingQuote("req-late", 2, "Phone Profile", "Living Room TV", "Pixel 9", "0123456789abcdef0123456789abcdef"),
            ),
            phoneCtx("peer-A"),
        )
        delay(80)
        assertEquals(req.operationId, backend.status.value.operationId)
        assertEquals(HandoffFailure.CONNECT_FAILED, (backend.status.value.status as TvHandoffStatus.CantPlay).failure)
        // Explicit Play here consumes held original request once; second tap is rejected.
        assertTrue(backend.playHere(req))
        val playDeadline = System.nanoTime() + 2_000_000_000L
        while (backend.playedLocally.value == null && System.nanoTime() < playDeadline) delay(10)
        assertSame(req, backend.playedLocally.value)
        assertFalse(backend.playHere(req))
        scope.cancel()
    }

    @Test
    fun connecting_reconnects_on_fresh_session_and_continues_same_operation() = runBlocking<Unit> {
        val req = request("op-reconnect")
        val transport = FakeTransport()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var session: ProfileBindingSessionContext? = null
        lateinit var backend: TvLinkPhoneHandoff
        var attempts = 0
        backend = TvLinkPhoneHandoff(
            sessionPort = object : HandoffSessionPort { override fun currentSession() = session },
            transport = transport,
            headerCache = FakeCache(),
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = store(),
            clockMillis = { 1_000L },
            ioDispatcher = Dispatchers.Unconfined,
            effectScope = scope,
            reconnectSaved = {
                attempts += 1
                session = phoneCtx("peer-A", token = "token-new", gen = 2L)
                backend.onSessionChanged(session)
                true
            },
        )
        backend.updateTargets(listOf(TvTarget("peer-A", "Living Room TV", ready = false, playGranted = true, paired = true)))
        val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        sendScope.launch { backend.send("peer-A", req) }
        val offerDeadline = System.nanoTime() + 4_000_000_000L
        while (transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
        assertEquals(1, transport.offers.size)
        assertEquals(req.operationId, backend.status.value.operationId)
        assertTrue(attempts >= 1)
        // Same operation reaches offer after fresh session context; explicit consent timeout still resolves one terminal.
        val sent = transport.offers.single()
        assertTrue(sent.requestId.isNotBlank())
        assertTrue(backend.status.value.status is TvHandoffStatus.Sending)
        backend.checkTimeouts(62_000L)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (backend.status.value.status !is TvHandoffStatus.CantPlay && System.nanoTime() < deadline) delay(10)
        assertTrue(backend.status.value.status is TvHandoffStatus.CantPlay)
        scope.cancel()
    }
}
