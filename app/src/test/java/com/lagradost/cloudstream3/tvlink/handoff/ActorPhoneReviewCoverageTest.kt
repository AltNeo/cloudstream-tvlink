package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneInbound
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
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

/** Actor-level regression coverage for the phone side (no reducer-only substitutes). */
class ActorPhoneReviewCoverageTest {
    private val peerId = "peer-A"
    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val requestId = "req-1"
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")

    private class FakeCache : HeaderCachePort {
        val entries = HashMap<String, DownloadObjects.DownloadHeaderCached>()
        var onRead: (() -> Unit)? = null
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) { entries[id] = header }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? {
            onRead?.invoke()
            return entries[id]
        }
    }

    private class FakeTransport(
        var offerOk: Boolean = true,
        var handoffOk: Boolean = true,
        var decisionOk: Boolean = true,
        var onHandoff: (() -> Unit)? = null,
        var onDecision: (() -> Unit)? = null,
    ) : HandoffTransportPort {
        val offers = ArrayList<ProfileBindingOffer>()
        val quotes = ArrayList<ProfileBindingQuote>()
        val decisions = ArrayList<ProfileBindingDecision>()
        val handoffs = ArrayList<Handoff>()
        val statuses = ArrayList<HandoffStatus>()
        override fun sendOffer(offer: ProfileBindingOffer, binding: HandoffTransportBinding): Boolean {
            offers += offer
            return offerOk
        }
        override fun sendQuote(quote: ProfileBindingQuote, binding: HandoffTransportBinding): Boolean {
            quotes += quote
            return true
        }
        override fun sendDecision(decision: ProfileBindingDecision, binding: HandoffTransportBinding): Boolean {
            decisions += decision
            onDecision?.invoke()
            return decisionOk
        }
        override fun sendStatus(status: HandoffStatus, binding: HandoffTransportBinding): Boolean {
            statuses += status
            return true
        }
        override fun sendHandoff(handoff: Handoff, binding: HandoffTransportBinding): Boolean {
            handoffs += handoff
            onHandoff?.invoke()
            return handoffOk
        }
    }

    private class SessionPort(var session: ProfileBindingSessionContext?) : HandoffSessionPort {
        override fun currentSession(): ProfileBindingSessionContext? = session
    }

    private inner class Harness(
        val storeDir: File = File(Files.createTempDirectory("tvlink-actor-review").toFile(), "tvlink"),
        val cache: FakeCache = FakeCache(),
        val transport: FakeTransport = FakeTransport(),
        val sessionPort: SessionPort = SessionPort(context()),
        var now: Long = 1_000L,
        val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        effects: Executor = Executor { it.run() },
        val consentId: () -> String = { requestId },
        val handoffId: () -> String = { "handoff-1" },
        val reconnect: (suspend (String) -> Boolean)? = null,
    ) {
        val store: ProfileBindingStore = ProfileBindingStore(storeDir)
        val backend = TvLinkPhoneHandoff(
            sessionPort = sessionPort,
            transport = transport,
            headerCache = cache,
            capabilities = ProviderCapabilityLookup { ProviderCapabilities() },
            bindingStore = store,
            clockMillis = { now },
            newConsentRequestId = consentId,
            newHandoffId = handoffId,
            ioDispatcher = Dispatchers.Unconfined,
            effects = effects,
            effectScope = scope,
            reconnectSaved = reconnect ?: { false },
        ).also {
            it.updateTargets(listOf(TvTarget(peerId, "Living Room TV", ready = true, playGranted = true, paired = true)))
            cache.entries["2001"] = DownloadObjects.DownloadHeaderCached(
                apiName = "PlaceholderProvider",
                url = "https://media.example/show-from-cache",
                type = TvType.Movie,
                name = "Placeholder Show",
                poster = "https://media.example/poster.jpg",
                cacheTime = 1L,
                id = 2001,
            )
        }

        fun launchSend(request: SendToTvRequest) = scope.launch(Dispatchers.Default) {
            backend.send(peerId, request)
        }

        fun stop() {
            try { backend.close() } catch (_: Throwable) {}
            scope.cancel()
        }
    }

    companion object {
        private fun newStore(): ProfileBindingStore {
            val dir = File(Files.createTempDirectory("tvlink-actor-review").toFile(), "tvlink")
            return ProfileBindingStore(dir)
        }

        private fun context(
            pinned: Boolean = true,
            authenticated: Boolean = true,
            playGranted: Boolean = true,
            eligible: Boolean = true,
            authorized: Boolean = true,
            profile: ProfileSnapshot? = ProfileSnapshot(2, "Phone Profile"),
            token: String = "token-1",
            generation: Long = 1L,
        ) = ProfileBindingSessionContext(
            authenticatedPeerId = "peer-A",
            localDeviceId = "phone-local",
            sessionToken = token,
            sessionGeneration = generation,
            pinned = pinned,
            authenticated = authenticated,
            playGranted = playGranted,
            eligibleLocalHost = eligible,
            localAuthorized = authorized,
            localProfile = profile,
            localDeviceName = "Pixel 9",
        )

        private fun request(
            operationId: String,
            links: List<ExtractorLink> = listOf(link()),
            subtitles: List<com.lagradost.cloudstream3.ui.player.SubtitleData> = emptyList(),
        ): SendToTvRequest {
            val episode = ResultEpisode(
                headerName = "Placeholder Show", name = "Placeholder Episode", poster = null, episode = 1,
                seasonIndex = null, season = null, data = "placeholder", apiName = "PlaceholderProvider",
                id = 1001, index = 0, position = 0L, duration = 0L, score = null, description = null,
                isFiller = null, tvType = TvType.Movie, parentId = 2001,
                videoWatchState = VideoWatchState.None,
            )
            return SendToTvRequest(episode, links, subtitles, operationId)
        }

        @Suppress("DEPRECATION")
        private fun link(
            source: String = "PlaceholderProvider",
            url: String = "https://media.example/video.mp4",
            headers: Map<String, String> = mapOf("User-Agent" to "PlaceholderUA/1.0"),
            type: ExtractorLinkType = ExtractorLinkType.VIDEO,
        ) = ExtractorLink(
            source = source, name = "Direct", url = url, referer = "https://media.example/watch",
            quality = 720, headers = headers, extractorData = null, type = type, audioTracks = emptyList(),
        )

        private fun seed(store: ProfileBindingStore): ProfileBinding = run {
            val p = ProfileSnapshot(2, "Phone Profile")
            val tv = ProfileSnapshot(4, "Living Room Profile")
            assertTrue(
                store.recordApprovedBinding(
                    authenticatedPeerId = "peer-A", requestId = "seed", bindingId = "0123456789abcdef0123456789abcdef",
                    phoneProfile = p, tvProfile = tv,
                    phoneDecision = ProfileBindingDecision("seed", approved = true, bindingId = "0123456789abcdef0123456789abcdef"),
                    tvDecision = ProfileBindingDecision("seed", approved = true, bindingId = "0123456789abcdef0123456789abcdef"),
                ),
            )
            store.bindingFor("peer-A")!!
        }

        private suspend fun awaitUpdate(
            backend: TvLinkPhoneHandoff,
            operationId: String,
            timeoutMs: Long = 3_000L,
            predicate: (TvHandoffStatus) -> Boolean,
        ): TvHandoffUpdate {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (System.nanoTime() < deadline) {
                val update = backend.status.value
                if (update.operationId == operationId && predicate(update.status)) return update
                delay(10)
            }
            val last = backend.status.value
            throw AssertionError("status not reached for $operationId; last=${last.operationId}:${last.status::class.simpleName}")
        }
    }

    @Test
    fun send_after_close_completes_cancellation_promptly_without_effects_or_status_change() = runBlocking<Unit> {
        val h = Harness()
        try {
            h.backend.close()
            val beforeStatus = h.backend.status.value
            val beforeConsent = h.backend.consentState.value
            var cancelled = false
            kotlinx.coroutines.withTimeout(500L) {
                try {
                    h.backend.send(peerId, request("op-after-close"))
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                }
            }
            assertTrue("send after close must complete with cancellation", cancelled)
            assertEquals("status must not change", beforeStatus, h.backend.status.value)
            assertEquals("consent state must not change", beforeConsent, h.backend.consentState.value)
            assertTrue(h.transport.offers.isEmpty())
            assertTrue(h.transport.decisions.isEmpty())
            assertTrue(h.transport.handoffs.isEmpty())
        } finally { h.stop() }
    }

    @Test
    fun close_while_preflight_is_blocked_cancels_send_without_hanging() = runBlocking<Unit> {
        val readEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRead = java.util.concurrent.CountDownLatch(1)
        val cache = FakeCache().also { c ->
            c.onRead = {
                readEntered.countDown()
                releaseRead.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val h = Harness(cache = cache)
        try {
            val job = h.scope.launch(Dispatchers.Default) {
                try {
                    h.backend.send(peerId, request("op-close-preflight"))
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // Expected cancellation from close.
                }
            }
            assertTrue("preflight entered", readEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            h.backend.close()
            kotlinx.coroutines.withTimeout(500L) { job.join() }
            assertTrue("queued/preflight send joined/cancelled after close", job.isCompleted)
            assertTrue(h.transport.offers.isEmpty())
            assertTrue(h.transport.decisions.isEmpty())
            assertTrue(h.transport.handoffs.isEmpty())
        } finally {
            releaseRead.countDown()
            h.stop()
        }
    }

    @Test
    fun cancel_connecting_then_fresh_session_callback_never_offers_or_handoffs_and_new_op_starts() = runBlocking<Unit> {
        val reconnectAttempt = java.util.concurrent.CountDownLatch(1)
        val h = Harness(reconnect = { reconnectAttempt.countDown(); false })
        try {
            h.backend.updateTargets(listOf(TvTarget(peerId, "Living Room TV", ready = false, playGranted = true, paired = true)))
            val req = request("op-connect-cancel")
            val job = h.launchSend(req)
            assertTrue("actor reached Connecting/reconnect effect", reconnectAttempt.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(req.operationId, h.backend.status.value.operationId)
            h.backend.cancel(req.operationId)
            val cancelDeadline = System.nanoTime() + 2_000_000_000L
            while (h.backend.status.value.status is TvHandoffStatus.Sending && System.nanoTime() < cancelDeadline) delay(10)
            assertFalse(h.backend.status.value.status is TvHandoffStatus.Sending)
            job.cancel()
            // Fresh session arrives after cancel: stale callback must not resume old connecting op.
            val freshCtx = context(token = "token-late", generation = 2L)
            h.sessionPort.session = freshCtx
            h.backend.onSessionChanged(freshCtx)
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Quote(ProfileBindingQuote("req-late", 2, "Phone Profile", "Living Room TV", "Pixel 9", bindingId)),
                freshCtx,
            )
            delay(120)
            assertTrue(h.transport.offers.isEmpty())
            assertTrue(h.transport.handoffs.isEmpty())
            // A fresh operation can start after cancellation.
            h.backend.updateTargets(listOf(TvTarget(peerId, "Living Room TV", ready = true, playGranted = true, paired = true)))
            val fresh = request("op-after-connect-cancel")
            val freshJob = h.launchSend(fresh)
            val offerDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
            assertEquals(1, h.transport.offers.size)
            assertEquals(fresh.operationId, h.backend.status.value.operationId)
            freshJob.cancel()
        } finally { h.stop() }
    }

    @Test
    fun cancel_during_lookup_queued_behind_store_lock_and_send_cannot_emit_late_results() = runBlocking<Unit> {
        // Hold ProfileBindingStore's lock from an unrelated peer write, keeping the actor Lookup effect queued.
        val h = Harness()
        val lockEntered = java.util.concurrent.CountDownLatch(1)
        val releaseLock = java.util.concurrent.CountDownLatch(1)
        val otherBinding = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val lockHolder = Thread {
            h.store.recordApprovedBinding(
                authenticatedPeerId = "peer-other-lock",
                requestId = "req-other-lock",
                bindingId = otherBinding,
                phoneProfile = ProfileSnapshot(2, "Phone Profile"),
                tvProfile = ProfileSnapshot(4, "Living Room TV"),
                phoneDecision = ProfileBindingDecision("req-other-lock", approved = true, bindingId = otherBinding),
                tvDecision = ProfileBindingDecision("req-other-lock", approved = true, bindingId = otherBinding),
                stillCurrent = { lockEntered.countDown(); releaseLock.await(3, java.util.concurrent.TimeUnit.SECONDS); true },
            )
        }.also { it.isDaemon = true; it.start() }
        try {
            assertTrue(lockEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val lookupReq = request("op-cancel-lookup")
            val lookupJob = h.launchSend(lookupReq)
            val started = System.nanoTime() + 2_000_000_000L
            while (h.backend.status.value.operationId != lookupReq.operationId && System.nanoTime() < started) delay(10)
            delay(80) // Lookup effect is queued/blocked on store lock.
            h.backend.cancel(lookupReq.operationId)
            releaseLock.countDown()
            lockHolder.join(3_000L)
            delay(150)
            assertTrue("cancelled lookup never offers", h.transport.offers.isEmpty())
            assertTrue("cancelled lookup never sends handoff", h.transport.handoffs.isEmpty())
            lookupJob.cancel()

            // Cancel while a send handoff effect is in-flight; late completion must not revive Playing.
            seed(h.store)
            val handoffEntered = java.util.concurrent.CountDownLatch(1)
            val releaseHandoff = java.util.concurrent.CountDownLatch(1)
            h.transport.onHandoff = {
                handoffEntered.countDown()
                releaseHandoff.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            val sendReq = request("op-cancel-send")
            val sendJob = h.launchSend(sendReq)
            assertTrue(handoffEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, h.transport.handoffs.size)
            h.backend.cancel(sendReq.operationId)
            releaseHandoff.countDown()
            delay(180)
            assertTrue(
                "late send completion cannot turn cancelled op into Playing",
                h.backend.status.value.operationId != sendReq.operationId ||
                    h.backend.status.value.status !is TvHandoffStatus.Playing,
            )
            sendJob.cancel()
            // Stale old cancel cannot touch the next operation.
            h.transport.onHandoff = null
            val nextReq = request("op-after-send-cancel")
            val nextJob = h.launchSend(nextReq)
            val nextDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.handoffs.size < 2 && System.nanoTime() < nextDeadline) delay(10)
            assertEquals(2, h.transport.handoffs.size)
            assertEquals(nextReq.operationId, h.backend.status.value.operationId)
            h.backend.cancel(sendReq.operationId) // stale old id: no-op on current op
            delay(100)
            assertEquals(nextReq.operationId, h.backend.status.value.operationId)
            assertTrue(h.backend.status.value.status is TvHandoffStatus.Sending)
            nextJob.cancel()
        } finally {
            releaseLock.countDown()
            h.stop()
        }
    }

    @Test
    fun cancel_preflight_and_late_cache_completion_never_resurrects_operation() = runBlocking<Unit> {
        val readEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRead = java.util.concurrent.CountDownLatch(1)
        val cache = FakeCache().also { c ->
            c.onRead = {
                readEntered.countDown()
                releaseRead.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val h = Harness(cache = cache)
        try {
            val req = request("op-preflight-cancel")
            val job = h.launchSend(req)
            assertTrue(readEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            h.backend.cancel(req.operationId)
            releaseRead.countDown()
            delay(180)
            assertTrue("cancelled preflight must not offer", h.transport.offers.isEmpty())
            assertTrue("cancelled preflight must not send handoff", h.transport.handoffs.isEmpty())
            assertEquals(TvHandoffStatus.Idle, h.backend.status.value.status)
            job.cancel()
            // Fresh send after preflight cancellation works.
            cache.onRead = null
            val fresh = request("op-preflight-fresh")
            val freshJob = h.launchSend(fresh)
            val offerDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
            assertEquals(1, h.transport.offers.size)
            assertEquals(fresh.operationId, h.backend.status.value.operationId)
            freshJob.cancel()
        } finally {
            releaseRead.countDown()
            h.stop()
        }
    }

    @Test
    fun actor_ineligible_contexts_never_offer_or_persist() = runBlocking<Unit> {
        data class Case(val name: String, val ctx: ProfileBindingSessionContext, val failure: HandoffFailure)
        val cases = listOf(
            Case("pinned", context(pinned = false), HandoffFailure.DISCONNECTED),
            Case("authenticated", context(authenticated = false), HandoffFailure.DISCONNECTED),
            Case("grant", context(playGranted = false), HandoffFailure.NOT_READY),
            Case("eligible", context(eligible = false), HandoffFailure.NOT_READY),
            Case("authorized", context(authorized = false), HandoffFailure.NOT_READY),
            Case("locked", context(profile = ProfileSnapshot(2, "Phone Profile", locked = true)), HandoffFailure.PHONE_PROFILE_LOCKED),
        )
        for (case in cases) {
            val h = Harness(sessionPort = SessionPort(case.ctx))
            try {
                val job = h.launchSend(request("op-${case.name}"))
                val update = awaitUpdate(h.backend, "op-${case.name}") { it is TvHandoffStatus.CantPlay }
                assertEquals(case.name, case.failure, (update.status as TvHandoffStatus.CantPlay).failure)
                job.join()
                assertTrue(case.name, h.transport.offers.isEmpty())
                assertTrue(case.name, h.transport.quotes.isEmpty())
                assertTrue(case.name, h.transport.decisions.isEmpty())
                assertTrue(case.name, h.transport.handoffs.isEmpty())
                assertTrue(case.name, h.store.bindingFor(peerId) == null)
            } finally { h.stop() }
        }
    }

    @Test
    fun preflight_log_counts_exact_drop_rules_without_values_or_urls() = runBlocking<Unit> {
        val h = Harness()
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val oldSink = TvLinkLog.sink
        TvLinkLog.sink = { logs += it }
        try {
            val cookie = "session=placeholder-log-cookie-secret"
            val auth = "Bearer placeholder-log-auth-secret"
            val secretHeader = "placeholder-log-header-secret"
            val drm = newDrmExtractorLink(
                source = "DrmSource",
                name = "Placeholder DRM",
                url = "https://media.example/drm-private.mp4",
                type = ExtractorLinkType.DASH,
                uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
            ) { headers = mapOf("Cookie" to cookie) }
            val links = listOf(
                drm,
                link(
                    source = "LocalSource",
                    url = "http://localhost/private-local.mp4",
                    headers = mapOf("Cookie" to cookie),
                ),
                link(
                    source = "NonHttpSource",
                    url = "ftp://media.example/private-ftp.mp4",
                    headers = mapOf("Authorization" to auth),
                ),
                link(
                    source = "InvalidSource",
                    url = "https://media.example/private-bad.mp4\r\nX: y",
                    headers = mapOf("X-Secret" to secretHeader),
                ),
                link(
                    source = "TooLongSource",
                    url = "https://media.example/" + "x".repeat(9_000),
                    headers = mapOf("Authorization" to auth),
                ),
            )
            val job = h.launchSend(request("op-preflight-log", links))
            awaitUpdate(h.backend, "op-preflight-log") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.UNSUPPORTED
            }
            job.join()
            val preflight = logs.single { it.startsWith("preflight ") }
            assertTrue(preflight, preflight.contains("DRM=1"))
            assertTrue(preflight, preflight.contains("PLAYLIST=0"))
            assertTrue(preflight, preflight.contains("TORRENT=0"))
            assertTrue(preflight, preflight.contains("MAGNET=0"))
            assertTrue(preflight, preflight.contains("URL_NON_HTTP=1"))
            assertTrue(preflight, preflight.contains("URL_INVALID=1"))
            assertTrue(preflight, preflight.contains("URL_LOCAL=1"))
            assertTrue(preflight, preflight.contains("URL_TOO_LONG=1"))
            assertTrue(preflight, preflight.contains("CANNOT_FIT=0"))
            assertTrue(preflight, preflight.contains("reason=UNSUPPORTED"))
            val allLogs = logs.joinToString("\n")
            listOf(
                cookie, auth, secretHeader, "private-", "media.example", "X-Secret", "Cookie",
                "Authorization", "DrmSource", "LocalSource", "NonHttpSource", "InvalidSource",
                "TooLongSource", "credential=", "requiresPhone=", "unsupported=",
            ).forEach { forbidden ->
                assertFalse("preflight log leaked $forbidden", allLogs.contains(forbidden))
            }
        } finally {
            TvLinkLog.sink = oldSink
            h.stop()
        }
    }

    @Test
    fun actor_preflight_cache_drops_drm_and_budget_reject_before_consent() = runBlocking<Unit> {
        // Missing cache header: NO_LINKS, never ask consent.
        val missing = Harness()
        try {
            missing.cache.entries.clear()
            val job = missing.launchSend(request("op-missing-cache"))
            awaitUpdate(missing.backend, "op-missing-cache") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.NO_LINKS
            }
            job.join()
            assertTrue(missing.transport.offers.isEmpty())
            assertTrue(missing.store.bindingFor(peerId) == null)
        } finally { missing.stop() }

        // All links refused by exact rules: UNSUPPORTED, no offer/store.
        val allRefused = Harness()
        try {
            val local = link(source = "LocalSource", url = "http://localhost/video.mp4")
            val ftp = link(source = "FtpSource", url = "ftp://media.example/video.mp4")
            val job = allRefused.launchSend(request("op-all-refused", listOf(local, ftp)))
            awaitUpdate(allRefused.backend, "op-all-refused") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.UNSUPPORTED
            }
            job.join()
            assertTrue(allRefused.transport.offers.isEmpty())
            assertTrue(allRefused.store.bindingFor(peerId) == null)
        } finally { allRefused.stop() }

        // DRM link: UNSUPPORTED, no offer.
        val drm = Harness()
        try {
            val drmLink = newDrmExtractorLink(
                source = "DrmSource",
                name = "Placeholder DRM",
                url = "https://media.example/drm.mpd",
                type = ExtractorLinkType.DASH,
                uuid = UUID.fromString("00000000-0000-0000-0000-000000000000"),
            )
            val job = drm.launchSend(request("op-drm", listOf(drmLink)))
            awaitUpdate(drm.backend, "op-drm") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.UNSUPPORTED
            }
            job.join()
            assertTrue(drm.transport.offers.isEmpty())
        } finally { drm.stop() }

        // Partial drop: exact source count on Sending; healthy link with credentials survives.
        val partial = Harness()
        try {
            seed(partial.store)
            partial.transport.handoffOk = true
            val healthy = link(
                source = "HealthySource",
                url = "https://media.example/healthy.mp4",
                headers = mapOf(
                    "User-Agent" to "PlaceholderUA/1.0",
                    "Cookie" to "session=placeholder-cookie",
                    "Authorization" to "Bearer placeholder-token",
                ),
            )
            val local = link(source = "LocalSource", url = "http://localhost/refused.mp4")
            val job = partial.launchSend(request("op-partial", listOf(healthy, local)))
            val deadline = System.nanoTime() + 3_000_000_000L
            while (partial.transport.handoffs.isEmpty() && System.nanoTime() < deadline) delay(10)
            val handoff = partial.transport.handoffs.single()
            val sending = awaitUpdate(partial.backend, "op-partial") { it is TvHandoffStatus.Sending }
            assertEquals(listOf(DroppedSource("LocalSource", 1)), (sending.status as TvHandoffStatus.Sending).drops)
            assertEquals(1, handoff.links.size)
            val kept = handoff.links.single() as WireLink.Direct
            assertEquals("session=placeholder-cookie", kept.headers["Cookie"])
            assertEquals("Bearer placeholder-token", kept.headers["Authorization"])
            assertTrue(WireCodec.encode(WireCodec.handoffEnvelope(handoff, 1L)).isNotEmpty())
            partial.backend.onHandoffStatus(HandoffStatus(handoff.id, HandoffState.STARTED), partial.sessionPort.session!!)
            awaitUpdate(partial.backend, "op-partial") { it is TvHandoffStatus.Playing }
            job.join()
        } finally { partial.stop() }

        // Near-60k final payload is body-trimmed keeping usable links and still sends.
        val headers = LinkedHashMap<String, String>().apply {
            put("User-Agent", "PlaceholderUA/1.0")
            for (i in 0 until 19) put("X-H$i", "v".repeat(300))
        }
        val links = (0 until 20).map {
            link(source = "PlaceholderSource", url = "https://media.example/link-$it.mp4", headers = headers)
        }
        val budget = Harness()
        try {
            seed(budget.store)
            budget.transport.handoffOk = true
            val job = budget.launchSend(request("op-over-budget", links))
            val deadline = System.nanoTime() + 3_000_000_000L
            while (budget.transport.handoffs.isEmpty() && System.nanoTime() < deadline) delay(10)
            val handoff = budget.transport.handoffs.single()
            assertTrue(handoff.links.isNotEmpty())
            assertTrue(handoff.links.size < links.size)
            assertTrue(WireCodec.encode(WireCodec.handoffEnvelope(handoff, 1L)).isNotEmpty())
            awaitUpdate(budget.backend, "op-over-budget") { it is TvHandoffStatus.Sending }
            budget.backend.onHandoffStatus(
                HandoffStatus(handoff.id, HandoffState.STARTED),
                budget.sessionPort.session!!,
            )
            awaitUpdate(budget.backend, "op-over-budget") { it is TvHandoffStatus.Playing }
            job.join()
            assertTrue(budget.store.bindingFor(peerId) != null)
        } finally { budget.stop() }
    }

    @Test
    fun actor_consent_deadline_60s_and_launch_deadline_10s_after_send() = runBlocking<Unit> {
        val consent = Harness()
        try {
            consent.cache.entries.clear()
            consent.cache.entries["2001"] = DownloadObjects.DownloadHeaderCached(
                apiName = "PlaceholderProvider", url = "https://media.example/watch", type = TvType.Movie,
                name = "Placeholder Show", poster = null, cacheTime = 1L, id = 2001,
            )
            val job = consent.launchSend(request("op-consent-timeout"))
            val offerDeadline = System.nanoTime() + 3_000_000_000L
            while (consent.transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
            assertEquals(1, consent.transport.offers.size)
            consent.now = 1_000L + 59_000L
            consent.backend.checkTimeouts(consent.now)
            delay(40)
            assertTrue(consent.backend.status.value.status is TvHandoffStatus.Sending)
            consent.now = 1_000L + 61_000L
            consent.backend.checkTimeouts(consent.now)
            awaitUpdate(consent.backend, "op-consent-timeout") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.CONSENT_TIMEOUT
            }
            job.join()
            assertTrue(consent.transport.handoffs.isEmpty())
        } finally { consent.stop() }

        val launch = Harness()
        try {
            seed(launch.store)
            val job = launch.launchSend(request("op-launch-timeout"))
            val handoffDeadline = System.nanoTime() + 3_000_000_000L
            while (launch.transport.handoffs.isEmpty() && System.nanoTime() < handoffDeadline) delay(10)
            assertEquals(1, launch.transport.handoffs.size)
            // Wait for actor HandoffSent completion while fake clock is still 1_000, then advance
            // to exactly the absolute 10 s launch/play deadline.
            job.join()
            launch.now = 11_000L
            launch.backend.checkTimeouts(launch.now)
            awaitUpdate(launch.backend, "op-launch-timeout") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.TIMEOUT
            }
        } finally { launch.stop() }
    }

    @Test
    fun actor_stale_session_and_late_callbacks_cannot_touch_new_operation() = runBlocking<Unit> {
        val oldCtx = context(token = "token-old", generation = 1L)
        val newCtx = context(token = "token-new", generation = 2L)
        val h = Harness(sessionPort = SessionPort(oldCtx))
        try {
            val job1 = h.launchSend(request("op-old"))
            val offerDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
            val oldOffer = h.transport.offers.single()
            // Fresh session replaces old: old operation terminates once.
            h.sessionPort.session = newCtx
            h.backend.onSessionChanged(newCtx)
            awaitUpdate(h.backend, "op-old") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.DISCONNECTED
            }
            job1.join()
            // Deliver quote stamped with old session after new session exists: stale drop, no prompt/decision.
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Quote(ProfileBindingQuote(oldOffer.requestId, 2, "Phone Profile", "Living Room TV", "Pixel 9", bindingId)),
                oldCtx,
            )
            delay(80)
            assertTrue(h.transport.offers.size == 1)
            assertTrue(h.transport.decisions.isEmpty())
            assertTrue(h.transport.handoffs.isEmpty())

            // New op on fresh session works; late old-session callbacks cannot affect it.
            val job2 = h.launchSend(request("op-new"))
            val offer2Deadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.size < 2 && System.nanoTime() < offer2Deadline) delay(10)
            assertEquals(2, h.transport.offers.size)
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Quote(ProfileBindingQuote(oldOffer.requestId, 2, "Phone Profile", "Living Room TV", "Pixel 9", bindingId)),
                oldCtx,
            )
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Status(HandoffStatus("stale", HandoffState.STARTED)),
                oldCtx,
            )
            delay(80)
            assertEquals("op-new", h.backend.status.value.operationId)
            assertTrue(h.backend.status.value.status is TvHandoffStatus.Sending)
            job2.cancel()
        } finally { h.stop() }
    }

    @Test
    fun actor_second_send_preserves_active_deadline_and_dead_handle_is_inert() = runBlocking<Unit> {
        val h = Harness()
        try {
            val first = request("op-first")
            val job = h.launchSend(first)
            val offerDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
            val savedOffer = h.transport.offers.single()
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Quote(
                    ProfileBindingQuote(
                        savedOffer.requestId, 2, "Phone Profile", "Living Room TV", "Pixel 9", bindingId,
                    ),
                ),
                context(),
            )
            var promptDeadline = System.nanoTime() + 2_000_000_000L
            while (h.backend.promptOwner(savedOffer.requestId) == null && System.nanoTime() < promptDeadline) delay(10)
            val handle = requireNotNull(h.backend.promptOwner(savedOffer.requestId))
            h.backend.send(peerId, request("op-second"))
            val noticeDeadline = System.nanoTime() + 2_000_000_000L
            while (h.backend.notice.value != HandoffText.ALREADY_SENDING && System.nanoTime() < noticeDeadline) delay(10)
            assertEquals(HandoffText.ALREADY_SENDING, h.backend.notice.value)
            assertEquals(1, h.transport.offers.size)
            // Deadline remains anchored at first offer issue (1_000); second send did not reset it.
            h.now = 60_999L
            h.backend.checkTimeouts(h.now)
            delay(30)
            assertTrue(h.backend.status.value.status is TvHandoffStatus.Sending)
            h.now = 61_000L
            h.backend.checkTimeouts(h.now)
            awaitUpdate(h.backend, "op-first") { it is TvHandoffStatus.CantPlay }
            job.join()
            // Wait for the terminal decline effect to dispatch before taking the inert baseline.
            val declineDeadline = System.nanoTime() + 2_000_000_000L
            while (h.transport.decisions.none { it.requestId == savedOffer.requestId && !it.approved } &&
                System.nanoTime() < declineDeadline
            ) delay(10)
            assertTrue(
                "terminal consent timeout must dispatch its decline before dead-handle baseline",
                h.transport.decisions.any { it.requestId == savedOffer.requestId && !it.approved },
            )
            // Dead handle callbacks after terminal are inert: no sends, no new prompt, safe no-op.
            val offersBefore = h.transport.offers.size
            val decisionsBefore = h.transport.decisions.size
            val staleDecision = ProfileBindingDecision(savedOffer.requestId, approved = true, bindingId = bindingId)
            h.backend.deliverMessage(TvLinkPhoneInbound.Decision(staleDecision), context())
            handle.allow()
            handle.cancel()
            h.backend.checkTimeouts(h.now + 1_000L)
            delay(80)
            assertEquals(offersBefore, h.transport.offers.size)
            assertEquals(decisionsBefore, h.transport.decisions.size)
            assertTrue(h.backend.promptOwner(savedOffer.requestId) == null)
        } finally { h.stop() }
    }

    @Test
    fun actor_blocked_persist_after_forget_cannot_recreate_binding_and_fresh_consent_works() = runBlocking<Unit> {
        var requestSeq = 0
        val decisionEntered = java.util.concurrent.CountDownLatch(1)
        val releaseDecision = java.util.concurrent.CountDownLatch(1)
        val transport = FakeTransport().also { t ->
            t.onDecision = {
                decisionEntered.countDown()
                releaseDecision.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val h = Harness(
            transport = transport,
            consentId = { "req-${++requestSeq}" },
            handoffId = { "handoff-${requestSeq}" },
        )
        try {
            val firstJob = h.launchSend(request("op-forget-persist"))
            var offerDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.isEmpty() && System.nanoTime() < offerDeadline) delay(10)
            val offer = h.transport.offers.single()
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Quote(
                    ProfileBindingQuote(offer.requestId, 2, "Phone Profile", "Living Room TV", "Pixel 9", bindingId),
                ),
                context(),
            )
            offerDeadline = System.nanoTime() + 2_000_000_000L
            while (h.backend.promptOwner(offer.requestId) == null && System.nanoTime() < offerDeadline) delay(10)
            val handle = requireNotNull(h.backend.promptOwner(offer.requestId))

            // Hold the IO lane in the phone decision send, then queue persist behind it.
            handle.allow()
            assertTrue(decisionEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Decision(ProfileBindingDecision(offer.requestId, approved = true, bindingId = bindingId)),
                context(),
            )
            Thread.sleep(120)

            // Forget while persist is queued/blocked: synchronous fence must win when IO releases.
            h.backend.onPeerForgotten(peerId)
            releaseDecision.countDown()
            Thread.sleep(250)
            assertNull(h.store.bindingFor(peerId))
            assertNull(ProfileBindingStore(h.storeDir).bindingFor(peerId))
            firstJob.cancel()

            // Fresh session + fresh explicit consent succeeds.
            transport.onDecision = null
            val freshCtx = context(token = "token-2", generation = 2L)
            h.sessionPort.session = freshCtx
            h.backend.onSessionChanged(freshCtx)
            val freshJob = h.launchSend(request("op-fresh-after-forget"))
            val freshOfferDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.offers.size < 2 && System.nanoTime() < freshOfferDeadline) delay(10)
            assertEquals(2, h.transport.offers.size)
            val freshOffer = h.transport.offers.last()
            val freshBinding = "2".repeat(32)
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Quote(
                    ProfileBindingQuote(freshOffer.requestId, 2, "Phone Profile", "Living Room TV", "Pixel 9", freshBinding),
                ),
                freshCtx,
            )
            val freshPromptDeadline = System.nanoTime() + 2_000_000_000L
            while (h.backend.promptOwner(freshOffer.requestId) == null && System.nanoTime() < freshPromptDeadline) delay(10)
            val freshHandle = requireNotNull(h.backend.promptOwner(freshOffer.requestId))
            freshHandle.allow()
            h.backend.deliverMessage(
                TvLinkPhoneInbound.Decision(ProfileBindingDecision(freshOffer.requestId, approved = true, bindingId = freshBinding)),
                freshCtx,
            )
            val persistedDeadline = System.nanoTime() + 3_000_000_000L
            while (h.store.bindingFor(peerId)?.bindingId != freshBinding && System.nanoTime() < persistedDeadline) delay(10)
            assertEquals(freshBinding, h.store.bindingFor(peerId)?.bindingId)
            freshJob.cancel()
        } finally { h.stop() }
    }

    @Test
    fun actor_send_failure_and_disconnect_end_once_and_ignore_late_status() = runBlocking<Unit> {
        val failed = Harness()
        try {
            seed(failed.store)
            failed.transport.handoffOk = false
            val job = failed.launchSend(request("op-send-fail"))
            awaitUpdate(failed.backend, "op-send-fail") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.DISCONNECTED
            }
            job.join()
            assertEquals(1, failed.transport.handoffs.size)
            delay(60)
            assertEquals(1, failed.transport.handoffs.size)
        } finally { failed.stop() }

        val closed = Harness()
        try {
            seed(closed.store)
            val job = closed.launchSend(request("op-disconnect"))
            val handoffDeadline = System.nanoTime() + 3_000_000_000L
            while (closed.transport.handoffs.isEmpty() && System.nanoTime() < handoffDeadline) delay(10)
            val handoff = closed.transport.handoffs.single()
            closed.sessionPort.session = null
            closed.backend.onSessionDisconnected()
            awaitUpdate(closed.backend, "op-disconnect") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.DISCONNECTED
            }
            job.join()
            // Late STARTED after disconnect cannot revive the operation.
            closed.backend.onHandoffStatus(HandoffStatus(handoff.id, HandoffState.STARTED), context())
            delay(60)
            assertEquals("op-disconnect", closed.backend.status.value.operationId)
            assertTrue(closed.backend.status.value.status is TvHandoffStatus.CantPlay)
        } finally { closed.stop() }
    }

    @Test
    fun actor_profile_change_revokes_binding_and_ends_without_late_reuse() = runBlocking<Unit> {
        val h = Harness()
        try {
            seed(h.store)
            val job = h.launchSend(request("op-profile"))
            val handoffDeadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.handoffs.isEmpty() && System.nanoTime() < handoffDeadline) delay(10)
            val handoff = h.transport.handoffs.single()
            val changed = context(profile = ProfileSnapshot(7, "Other Phone Profile"))
            h.sessionPort.session = changed
            h.backend.onSessionChanged(changed)
            awaitUpdate(h.backend, "op-profile") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.PROFILE_MISMATCH
            }
            job.join()
            val revokeDeadline = System.nanoTime() + 2_000_000_000L
            while (h.store.bindingFor(peerId) != null && System.nanoTime() < revokeDeadline) delay(10)
            assertNull(h.store.bindingFor(peerId))
            // Late status cannot launch or reuse revoked binding.
            h.backend.onHandoffStatus(HandoffStatus(handoff.id, HandoffState.STARTED), changed)
            delay(60)
            assertEquals(1, h.transport.handoffs.size)
            assertTrue(h.backend.status.value.status is TvHandoffStatus.CantPlay)
        } finally { h.stop() }
    }

    @Test
    fun actor_effect_completion_after_profile_end_cannot_resurrect_or_launch() = runBlocking<Unit> {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val h = Harness(transport = FakeTransport().also { transport ->
            transport.onHandoff = {
                entered.countDown()
                release.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
        })
        try {
            seed(h.store)
            val job = h.launchSend(request("op-inflight"))
            assertTrue("effect entered", entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val changed = context(profile = ProfileSnapshot(7, "Other Phone Profile"))
            h.sessionPort.session = changed
            h.backend.onSessionChanged(changed)
            awaitUpdate(h.backend, "op-inflight") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.PROFILE_MISMATCH
            }
            release.countDown()
            job.join()
            delay(80)
            assertEquals(1, h.transport.handoffs.size)
            assertEquals("op-inflight", h.backend.status.value.operationId)
            assertTrue(h.backend.status.value.status is TvHandoffStatus.CantPlay)
            // Revoked binding is not resurrected by the late effect completion.
            val deadline = System.nanoTime() + 1_000_000_000L
            while (h.store.bindingFor(peerId) != null && System.nanoTime() < deadline) delay(10)
            assertNull(h.store.bindingFor(peerId))
        } finally { h.stop() }
    }

    @Test
    fun lock_right_after_play_tap_with_slow_search_sends_with_existing_binding() = runBlocking<Unit> {
        val readEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRead = java.util.concurrent.CountDownLatch(1)
        val cache = FakeCache().also { c ->
            c.onRead = {
                readEntered.countDown()
                releaseRead.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val port = SessionPort(context(eligible = true))
        val h = Harness(cache = cache, sessionPort = port)
        try {
            seed(h.store)
            val req = request("op-slow-locked")
            val job = h.launchSend(req)
            assertTrue("preflight entered", readEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            port.session = context(eligible = false) // phone locked while links resolve
            releaseRead.countDown()
            val deadline = System.nanoTime() + 3_000_000_000L
            while (h.transport.handoffs.isEmpty() && System.nanoTime() < deadline) delay(10)
            assertEquals("handoff sent while locked using binding", 1, h.transport.handoffs.size)
            assertTrue("no consent offered", h.transport.offers.isEmpty())
            assertTrue("no consent decision", h.transport.decisions.isEmpty())
            job.cancel()
        } finally {
            releaseRead.countDown()
            h.stop()
        }
    }

    @Test
    fun consent_refused_while_locked_without_existing_binding() = runBlocking<Unit> {
        val h = Harness(sessionPort = SessionPort(context(eligible = false)))
        try {
            val job = h.launchSend(request("op-consent-locked"))
            val update = awaitUpdate(h.backend, "op-consent-locked") {
                it is TvHandoffStatus.CantPlay && it.failure == HandoffFailure.NOT_READY
            }
            assertEquals(HandoffFailure.NOT_READY, (update.status as TvHandoffStatus.CantPlay).failure)
            job.join()
            assertTrue("consent must not start while locked", h.transport.offers.isEmpty())
            assertTrue(h.transport.decisions.isEmpty())
            assertTrue(h.transport.handoffs.isEmpty())
            assertTrue(h.store.bindingFor(peerId) == null)
        } finally { h.stop() }
    }

}
