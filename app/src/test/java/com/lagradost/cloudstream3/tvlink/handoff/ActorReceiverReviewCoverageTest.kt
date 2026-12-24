package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingOffer
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingQuote
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireMessage
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.tvlink.ReceiverSessionTransport
import com.lagradost.cloudstream3.tvlink.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.tvlink.TvLinkReceiverSessionPort
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import kotlinx.coroutines.Dispatchers
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Actor-level regression coverage for the TV receiver session port. */
class ActorReceiverReviewCoverageTest {
    private val phoneId = "peer-A"
    private val otherPhoneId = "peer-B"
    private val bindingId = "0123456789abcdef0123456789abcdef"
    private val phoneProfile = ProfileSnapshot(2, "Phone Profile")
    private val tvProfile = ProfileSnapshot(4, "Living Room Profile")

    private class FakeCache : HeaderCachePort {
        val entries = HashMap<String, DownloadObjects.DownloadHeaderCached>()
        var onWrite: (() -> Unit)? = null
        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            onWrite?.invoke()
            entries[id] = header
        }
        override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
    }

    private class FakeTvHost(var navigateResult: Boolean = true) : TvLaunchHostPort {
        val navigations = java.util.concurrent.atomic.AtomicInteger()
        var throwAfterAccept: Boolean = false
        var grant: Boolean = true
        var profile: ProfileSnapshot? = ProfileSnapshot(4, "Living Room Profile")
        private val hostInstance = Any()
        private val hostAuthorization = Any()
        override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot =
            TvLaunchHostSnapshot(
                kind = TvLaunchHostKind.MAIN,
                instance = hostInstance,
                profile = profile,
                authorization = hostAuthorization,
                caller = TvLaunchCaller(authenticatedPeerId, hasPlayGrant = grant),
            )
        override suspend fun transitionSettingsToMain(
            settingsSnapshot: TvLaunchHostSnapshot,
            authenticatedPeerId: String,
        ): TvLaunchHostSnapshot = captureSnapshot(authenticatedPeerId)
        override fun navigateToPlayer(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): Boolean = session.withLive {
            navigations.incrementAndGet()
            if (navigateResult) onAccepted()
            if (throwAfterAccept) throw IllegalStateException("post-accept")
            navigateResult
        } ?: false
    }

    private class Captured {
        val envelopes = CopyOnWriteArrayList<WireEnvelope>()
        val statuses: List<HandoffStatus>
            get() = envelopes.mapNotNull { payload(it) as? HandoffStatus }
        val quotes: List<ProfileBindingQuote>
            get() = envelopes.mapNotNull { payload(it) as? ProfileBindingQuote }
        val decisions: List<ProfileBindingDecision>
            get() = envelopes.mapNotNull { payload(it) as? ProfileBindingDecision }
        companion object {
            private fun payload(envelope: WireEnvelope): Any? =
                (WireCodec.decode(WireCodec.encode(envelope)) as? WireMessage.Known)?.payload
        }
    }

    private class FakePositionStore : TvResumePositionStore {
        data class Write(val accountKeyIndex: Int, val episodeId: Int, val position: Long, val duration: Long)
        val writes = CopyOnWriteArrayList<Write>()
        val entries = HashMap<Pair<Int, Int>, PosDur>()
        var onRead: (() -> Unit)? = null
        var failRead: Boolean = false
        var failWrite: Boolean = false
        override fun read(accountKeyIndex: Int, episodeId: Int): PosDur? {
            onRead?.invoke()
            if (failRead) throw IllegalStateException("storage read failed")
            return entries[accountKeyIndex to episodeId]
        }
        override fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
            if (failWrite) throw IllegalStateException("storage write failed")
            val value = PosDur(position, duration)
            entries[accountKeyIndex to episodeId] = value
            writes += Write(accountKeyIndex, episodeId, position, duration)
        }
        fun put(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
            entries[accountKeyIndex to episodeId] = PosDur(position, duration)
        }
    }

    private inner class Harness(
        val phone: String = "peer-A",
        val peerOthers: Boolean = false,
        var storeDir: File = File(Files.createTempDirectory("tvlink-receiver-actor").toFile(), "tvlink"),
        var now: Long = 1_000L,
    ) {
        val store = ProfileBindingStore(storeDir)
        val resumeStore = FakePositionStore()
        val cache = FakeCache()
        val host = FakeTvHost()
        val captured = Captured()
        val live = AtomicBoolean(true)
        val grant = AtomicBoolean(true)
        var profile: ProfileSnapshot? = tvProfile
        var token: String = "token-1"
        var generation: Long = 1L
        val launcher = TvLauncher(
            hostPort = host,
            bindingLookup = { peer -> store.bindingFor(peer) },
            headerCacheWriter = HeaderCacheWriter(cachePort = cache, ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined, nowMillis = { 1L }),
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        val port = TvLinkReceiverSessionPort(
            store = store,
            launcher = launcher,
            contextProvider = { session ->
                ProfileBindingSessionContext(
                    authenticatedPeerId = session.authenticatedPeerId,
                    localDeviceId = "tv-local",
                    sessionToken = session.sessionToken,
                    sessionGeneration = session.sessionGeneration,
                    pinned = true,
                    authenticated = session.isLive(),
                    playGranted = grant.get(),
                    eligibleLocalHost = true,
                    localAuthorized = true,
                    localProfile = profile,
                    localDeviceName = "Living Room TV",
                )
            },
            clockMillis = { now },
            playbackMapper = { WirePlaybackMapper.map(it) },
            resumePositionWriter = TvResumePositionWriter(resumeStore, Dispatchers.Unconfined),
        )
        val session = ReceiverSessionTransport(
            canonicalSession = Any(),
            authenticatedPeerId = phone,
            sessionToken = token,
            sessionGeneration = generation,
            sendEnvelope = { env -> captured.envelopes += env; live.get() },
            liveCheck = { live.get() },
            authorizePlayCheck = { grant.get() },
        )
        fun otherSession(token: String = this.token, generation: Long = this.generation): ReceiverSessionTransport =
            ReceiverSessionTransport(
                canonicalSession = Any(),
                authenticatedPeerId = otherPhoneId,
                sessionToken = token,
                sessionGeneration = generation,
                sendEnvelope = { env -> captured.envelopes += env; live.get() },
                liveCheck = { live.get() },
                authorizePlayCheck = { grant.get() },
            )
        fun open() { port.onSessionOpened(session) }
        fun close() { port.close() }
    }

    private fun seed(store: ProfileBindingStore, peer: String = phoneId): ProfileBinding {
        val tv = ProfileSnapshot(4, "Living Room Profile")
        assertTrue(
            store.recordApprovedBinding(
                authenticatedPeerId = peer, requestId = "seed", bindingId = bindingId,
                phoneProfile = phoneProfile, tvProfile = tv,
                phoneDecision = ProfileBindingDecision("seed", approved = true, bindingId = bindingId),
                tvDecision = ProfileBindingDecision("seed", approved = true, bindingId = bindingId),
            ),
        )
        return store.bindingFor(peer)!!
    }

    private fun handoff(
        id: String = "handoff-1",
        binding: String = bindingId,
        startPositionMs: Long? = 0L,
        duration: Long = 600_000L,
        episodeId: Int = 1001,
    ): Handoff = Handoff(
        id = id,
        leaseGen = 0L,
        profile = ProfileBindingRef(2, 4, binding),
        header = WireHeader(
            apiName = "PlaceholderProvider", url = "https://media.example/watch",
            type = WireMediaType.Movie, name = "Placeholder Show", poster = null, id = 2001,
        ),
        episode = WireEpisode(
            headerName = "Placeholder Show", name = "Placeholder Episode", poster = null, episode = 1,
            seasonIndex = null, season = null, data = "placeholder", apiName = "PlaceholderProvider",
            id = episodeId, index = 0, position = 0L, duration = duration, isFiller = null,
            tvType = WireMediaType.Movie, parentId = 2001, videoWatchState = WireWatchState.None,
        ),
        links = listOf(
            WireLink.Direct(
                name = "Direct", source = "PlaceholderProvider", quality = 720,
                headers = mapOf("User-Agent" to "PlaceholderUA/1.0"), referer = "https://media.example/watch",
                url = "https://media.example/video.mp4", type = WireLinkType.VIDEO, audio = emptyList(),
            ),
        ),
        subs = emptyList(),
        preferredLink = 0,
        startPositionMs = startPositionMs,
    )

    private fun await(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10L)
        }
        return condition()
    }

    @Test
    fun receiver_actor_emits_received_then_started_and_never_navigates_twice() {
        val h = Harness()
        try {
            seed(h.store)
            h.open()
            h.port.onPayload(h.session, handoff())
            assertTrue("RECEIVED status", await { h.captured.statuses.any { it.state == HandoffState.RECEIVED } })
            assertTrue("STARTED status", await { h.captured.statuses.any { it.state == HandoffState.STARTED } })
            assertTrue("navigation", await { h.host.navigations.get() == 1 })
            val states = h.captured.statuses.map { it.state }
            assertEquals(HandoffState.RECEIVED, states.first())
            assertEquals(HandoffState.STARTED, states.last())
            val started = h.captured.statuses.last()
            assertEquals("handoff-1", started.id)
            assertEquals(0, h.captured.decisions.size)
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_acceptance_wins_when_navigation_port_throws_after_accept() {
        val h = Harness()
        try {
            seed(h.store)
            h.host.throwAfterAccept = true
            h.open()
            h.port.onPayload(h.session, handoff("handoff-accept-then-throw"))
            assertTrue("STARTED emitted after confirmed acceptance", await { h.captured.statuses.any { it.id == "handoff-accept-then-throw" && it.state == HandoffState.STARTED } })
            Thread.sleep(120)
            assertEquals(1, h.host.navigations.get())
            val statuses = h.captured.statuses.filter { it.id == "handoff-accept-then-throw" }
            assertEquals(HandoffState.STARTED, statuses.last().state)
            assertTrue(
                "confirmed acceptance must never emit REJECTED",
                statuses.none { it.state == HandoffState.REJECTED },
            )
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_rejects_busy_second_peer_and_preserves_first_active_operation() {
        val h = Harness()
        try {
            seed(h.store)
            val cacheEntered = CountDownLatch(1)
            val releaseCache = CountDownLatch(1)
            h.cache.onWrite = {
                cacheEntered.countDown()
                releaseCache.await(3, TimeUnit.SECONDS)
            }
            h.open()
            val secondSession = h.otherSession()
            h.port.onSessionOpened(secondSession)
            h.port.onPayload(h.session, handoff("handoff-first"))
            assertTrue(cacheEntered.await(3, TimeUnit.SECONDS))
            // While first is active, the second peer gets an explicit busy rejection on its own session.
            h.port.onPayload(secondSession, handoff("handoff-busy", bindingId, startPositionMs = 358_000L))
            // Let the mailbox authorize the bounded cleanup effect while the first cache write holds I/O.
            Thread.sleep(100)
            releaseCache.countDown()
            assertTrue(
                "second peer rejected busy",
                await {
                    h.captured.statuses.any {
                        it.id == "handoff-busy" && it.state == HandoffState.REJECTED && it.reason == HandoffReason.busy
                    }
                },
            )
            assertTrue("first still navigates once", await { h.host.navigations.get() == 1 })
            Thread.sleep(80)
            assertEquals(1, h.host.navigations.get())
            assertTrue(h.captured.statuses.any { it.id == "handoff-first" && it.state == HandoffState.STARTED })
            assertTrue("busy rejection must not write resume position", h.resumeStore.writes.isEmpty())
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_session_closed_during_cache_blocks_navigation_and_post_close_status() {
        val h = Harness()
        try {
            seed(h.store)
            val closed = CountDownLatch(1)
            h.cache.onWrite = {
                h.session.markClosed()
                h.live.set(false)
                h.port.onSessionClosed(h.session)
                closed.countDown()
            }
            h.open()
            h.port.onPayload(h.session, handoff("handoff-close"))
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            Thread.sleep(250)
            assertEquals(0, h.host.navigations.get())
            assertTrue(
                "no post-close STARTED",
                h.captured.statuses.none { it.id == "handoff-close" && it.state == HandoffState.STARTED },
            )
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_revoked_grant_and_profile_mismatch_locked_unsupported_reject_without_nav() {
        // Revoked play grant -> not_ready rejection, no launch.
        val revoked = Harness()
        try {
            seed(revoked.store)
            revoked.grant.set(false)
            revoked.open()
            revoked.port.onPayload(revoked.session, handoff("handoff-revoked"))
            assertTrue(
                await {
                    revoked.captured.statuses.any {
                        it.id == "handoff-revoked" && it.state == HandoffState.REJECTED &&
                            it.reason == HandoffReason.not_ready
                    }
                },
            )
            assertEquals(0, revoked.host.navigations.get())
        } finally { revoked.close() }

        // Locked TV profile -> profile_locked status, no launch.
        val locked = Harness()
        try {
            seed(locked.store)
            locked.profile = ProfileSnapshot(4, "Living Room Profile", locked = true)
            locked.open()
            locked.port.onPayload(locked.session, handoff("handoff-locked"))
            assertTrue(
                await {
                    locked.captured.statuses.any {
                        it.id == "handoff-locked" && it.state == HandoffState.REJECTED &&
                            it.reason == HandoffReason.profile_locked
                    }
                },
            )
            assertEquals(0, locked.host.navigations.get())
        } finally { locked.close() }

        // Real profile name mismatch -> profile_mismatch carrying stored TV profile name only.
        val mismatch = Harness()
        try {
            seed(mismatch.store)
            mismatch.profile = ProfileSnapshot(4, "Other TV Profile")
            mismatch.open()
            mismatch.port.onPayload(mismatch.session, handoff("handoff-mismatch"))
            assertTrue(
                await {
                    mismatch.captured.statuses.any {
                        it.id == "handoff-mismatch" && it.state == HandoffState.REJECTED &&
                            it.reason == HandoffReason.profile_mismatch
                    }
                },
            )
            val rejected = mismatch.captured.statuses.first { it.id == "handoff-mismatch" }
            assertEquals("Living Room Profile", rejected.reasonDetail)
            assertEquals(0, mismatch.host.navigations.get())
        } finally { mismatch.close() }

        // Invalid binding id -> unsupported status, no launch.
        val unsupported = Harness()
        try {
            seed(unsupported.store)
            unsupported.open()
            unsupported.port.onPayload(unsupported.session, handoff("handoff-unsupported", binding = "NOT-A-32-HEX-ID"))
            assertTrue(
                await {
                    unsupported.captured.statuses.any {
                        it.id == "handoff-unsupported" && it.state == HandoffState.REJECTED &&
                            it.reason == HandoffReason.unsupported
                    }
                },
            )
            assertEquals(0, unsupported.host.navigations.get())
        } finally { unsupported.close() }
    }

    @Test
    fun receiver_actor_persist_write_failure_declines_and_next_consent_uses_fresh_binding_id() {
        val h = Harness()
        try {
            val pending = File(h.storeDir, ProfileBindingStore.FILE_NAME + ".new")
            assertTrue(pending.mkdir())
            h.open()
            h.port.onPayload(h.session, ProfileBindingOffer("req-write-fail", 2, "Phone Profile", "Pixel 9"))
            assertTrue("TV quote", await { h.captured.quotes.isNotEmpty() })
            val firstQuote = h.captured.quotes.first()
            h.port.onPayload(h.session, ProfileBindingDecision(firstQuote.requestId, approved = true, bindingId = firstQuote.bindingId))
            assertTrue("TV prompt", await { h.port.prompt.value != null })
            val handle = requireNotNull(h.port.prompt.value).handle
            // Explicit visible/resumed gate: racey local OK before prompt render/resume is inert.
            h.port.tvOk(handle)
            Thread.sleep(60)
            assertTrue(h.captured.decisions.isEmpty())
            h.port.promptRendered(handle, resumed = false)
            h.port.tvOk(handle)
            Thread.sleep(60)
            assertTrue(h.captured.decisions.isEmpty())
            assertNull(h.store.bindingFor(phoneId))
            assertTrue(h.port.promptRendered(handle, resumed = true))
            assertTrue(h.port.tvOk(handle))
            assertTrue(
                "write failure must terminate without launch",
                await { h.captured.decisions.any { it.requestId == firstQuote.requestId && !it.approved } },
            )
            assertNull(h.store.bindingFor(phoneId))
            assertEquals(0, h.host.navigations.get())
            assertTrue(await { h.port.prompt.value == null })

            // Store fail-closed already removed the transient pending path; next explicit offer gets a fresh binding id.
            h.port.onPayload(h.session, ProfileBindingOffer("req-write-retry", 2, "Phone Profile", "Pixel 9"))
            assertTrue("fresh quote", await { h.captured.quotes.any { it.requestId == "req-write-retry" } })
            val retryQuote = h.captured.quotes.first { it.requestId == "req-write-retry" }
            assertNotEquals(firstQuote.bindingId, retryQuote.bindingId)
            h.port.onPayload(h.session, ProfileBindingDecision(retryQuote.requestId, approved = true, bindingId = retryQuote.bindingId))
            assertTrue(await { h.port.prompt.value?.requestId == "req-write-retry" })
            val retryHandle = requireNotNull(h.port.prompt.value).handle
            assertTrue(h.port.promptRendered(retryHandle, resumed = true))
            assertTrue(h.port.tvOk(retryHandle))
            assertTrue("retry persist succeeds", await { h.store.bindingFor(phoneId)?.bindingId == retryQuote.bindingId })
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_consent_timeout_60s_declines_without_persist_or_launch() {
        val h = Harness()
        try {
            h.open()
            h.port.onPayload(h.session, ProfileBindingOffer("req-timeout", 2, "Phone Profile", "Pixel 9"))
            assertTrue("quote before timeout", await { h.captured.quotes.isNotEmpty() })
            h.now = 1_000L + 59_000L
            Thread.sleep(150)
            assertTrue("not early", h.captured.decisions.none { it.requestId == "req-timeout" && !it.approved })
            h.now = 1_000L + 61_000L
            assertTrue(
                "60s consent timeout declines once",
                await { h.captured.decisions.any { it.requestId == "req-timeout" && !it.approved } },
            )
            assertNull(h.store.bindingFor(phoneId))
            assertEquals(0, h.host.navigations.get())
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_replayed_decision_and_cross_session_callbacks_are_fenced() {
        val h = Harness()
        try {
            h.open()
            h.port.onPayload(h.session, ProfileBindingOffer("req-one", 2, "Phone Profile", "Pixel 9"))
            assertTrue(await { h.captured.quotes.size == 1 })
            val quote = h.captured.quotes.single()
            val decision = ProfileBindingDecision(quote.requestId, approved = true, bindingId = quote.bindingId)
            // Decision with an unquoted/wrong binding id is dropped without a decision or store write.
            h.port.onPayload(h.session, ProfileBindingDecision(quote.requestId, approved = true, bindingId = "f".repeat(32)))
            Thread.sleep(100)
            assertTrue(h.captured.decisions.isEmpty())
            assertNull(h.store.bindingFor(phoneId))
            // Valid phone decision then replay same decision: no duplicate persist or duplicate callback.
            h.port.onPayload(h.session, decision)
            h.port.onPayload(h.session, decision)
            assertTrue(await { h.port.prompt.value != null })
            assertEquals(0, h.captured.decisions.size)
            // Foreign/stale session object with same peer cannot act on this prompt handle.
            val stale = ReceiverSessionTransport(
                canonicalSession = Any(), authenticatedPeerId = phoneId, sessionToken = "old-token",
                sessionGeneration = 0L, sendEnvelope = { false }, liveCheck = { false }, authorizePlayCheck = { false },
            )
            h.port.onPayload(stale, handoff("handoff-stale"))
            Thread.sleep(120)
            assertEquals(0, h.host.navigations.get())
            assertNotNull(h.port.prompt.value)
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_persists_farther_phone_position_in_explicit_bound_profile() {
        val ahead = Harness()
        try {
            seed(ahead.store)
            ahead.resumeStore.put(4, 1001, 100_000L, 600_000L)
            ahead.open()
            ahead.port.onPayload(ahead.session, handoff("handoff-position", startPositionMs = 358_000L, duration = 600_000L))
            assertTrue("navigation", await { ahead.host.navigations.get() == 1 })
            assertEquals(
                listOf(FakePositionStore.Write(4, 1001, 358_000L, 600_000L)),
                ahead.resumeStore.writes.toList(),
            )
            assertEquals(PosDur(358_000L, 600_000L), ahead.resumeStore.read(4, 1001))
        } finally { ahead.close() }

        val tvAhead = Harness()
        try {
            seed(tvAhead.store)
            tvAhead.resumeStore.put(4, 1001, 566_000L, 600_000L)
            tvAhead.open()
            tvAhead.port.onPayload(tvAhead.session, handoff("handoff-tv-ahead", startPositionMs = 358_000L, duration = 600_000L))
            assertTrue("navigation", await { tvAhead.host.navigations.get() == 1 })
            assertTrue("TV ahead must not be rewound", tvAhead.resumeStore.writes.isEmpty())
            assertEquals(PosDur(566_000L, 600_000L), tvAhead.resumeStore.read(4, 1001))
        } finally { tvAhead.close() }
    }

    @Test
    fun receiver_actor_profile_change_while_writer_paused_never_writes_or_navigates() {
        val h = Harness()
        try {
            seed(h.store)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.resumeStore.onRead = {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
            h.open()
            h.port.onPayload(h.session, handoff("handoff-profile-race", startPositionMs = 358_000L))
            assertTrue("writer read entered", entered.await(3, TimeUnit.SECONDS))
            h.profile = ProfileSnapshot(4, "Other TV Profile")
            h.port.hostStateChanged()
            Thread.sleep(60)
            release.countDown()
            Thread.sleep(250)
            assertEquals(0, h.host.navigations.get())
            assertTrue("profile-changed operation must not write", h.resumeStore.writes.isEmpty())
        } finally { h.close() }
    }

    @Test
    fun receiver_actor_resume_position_storage_failure_still_plays_with_tv_position() {
        for (readFail in listOf(true, false)) {
            val h = Harness()
            try {
                seed(h.store)
                h.resumeStore.put(4, 1001, 100_000L, 600_000L)
                h.resumeStore.failRead = readFail
                h.resumeStore.failWrite = !readFail
                h.open()
                h.port.onPayload(h.session, handoff("handoff-storage-fail-$readFail", startPositionMs = 358_000L))
                assertTrue("storage failure must still navigate", await { h.host.navigations.get() == 1 })
                assertTrue(
                    "storage failure must reach STARTED",
                    await { h.captured.statuses.any { it.id == "handoff-storage-fail-$readFail" && it.state == HandoffState.STARTED } },
                )
                assertTrue("storage failure must not advance TV position", h.resumeStore.writes.isEmpty())
                assertEquals(100_000L, h.resumeStore.entries[4 to 1001]?.position)
            } finally { h.close() }
        }
    }

    @Test
    fun receiver_actor_rejected_declined_cancelled_stale_never_writes_resume_position() {
        val rejected = Harness()
        try {
            rejected.open()
            rejected.port.onPayload(rejected.session, handoff("handoff-rejected", startPositionMs = 358_000L))
            assertTrue(
                "unapproved handoff rejected",
                await { rejected.captured.statuses.any { it.id == "handoff-rejected" && it.state == HandoffState.REJECTED } },
            )
            assertEquals(0, rejected.host.navigations.get())
            assertTrue(rejected.resumeStore.writes.isEmpty())
        } finally { rejected.close() }

        val cancelled = Harness()
        try {
            seed(cancelled.store)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            cancelled.cache.onWrite = {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
            cancelled.open()
            cancelled.port.onPayload(cancelled.session, handoff("handoff-stale-cancel", startPositionMs = 358_000L))
            assertTrue("cache write entered", entered.await(3, TimeUnit.SECONDS))
            cancelled.session.markClosed()
            cancelled.live.set(false)
            cancelled.port.onSessionClosed(cancelled.session)
            release.countDown()
            Thread.sleep(250)
            assertEquals(0, cancelled.host.navigations.get())
            assertTrue("cancelled/stale operation must not write position", cancelled.resumeStore.writes.isEmpty())
        } finally { cancelled.close() }
    }
}
