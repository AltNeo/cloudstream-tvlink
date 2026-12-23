package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.tvlink.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLauncherTest {
    private val peerId = "peer-opaque-a"
    private val bindingId = "0123456789abcdef0123456789abcdef"

    private class FakeCachePort(
        private val events: MutableList<String>,
        var failWrite: Boolean = false,
    ) : HeaderCachePort {
        val entries = LinkedHashMap<String, DownloadObjects.DownloadHeaderCached>()
        val writtenIds = mutableListOf<String>()
        var onWrite: (() -> Unit)? = null

        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            events += "cache-write:$id"
            onWrite?.invoke()
            if (failWrite) {
                throw IllegalStateException("https://media.example/cache-failure")
            }
            writtenIds += id
            entries[id] = header
        }

        override fun read(id: String): DownloadObjects.DownloadHeaderCached? {
            events += "cache-read:$id"
            return entries[id]
        }
    }

    private class FakeSession : TvLaunchSession {
        @Volatile
        var live: Boolean = true

        override fun isLive(): Boolean = live

        override fun <T : Any> withLive(action: () -> T): T? =
            synchronized(this) {
                if (live) action() else null
            }
    }

    private class FakeHostPort(
        var snapshot: TvLaunchHostSnapshot?,
        val events: MutableList<String> = mutableListOf(),
    ) : TvLaunchHostPort {
        var afterSettings: TvLaunchHostSnapshot? = null
        var captureHandler: (suspend (Int, String) -> TvLaunchHostSnapshot?)? = null
        var transitionHandler: (suspend (TvLaunchHostSnapshot, String) -> TvLaunchHostSnapshot?)? = null
        var navigateResult: Boolean = true
        var captureCount: Int = 0
        var transitionCount: Int = 0
        var navigateCount: Int = 0
        val navigatedGenerators = mutableListOf<RemoteLinkGenerator>()
        var onNavigate: (() -> Unit)? = null
        var beforeNavigate: (() -> Unit)? = null
        var afterAccept: (suspend () -> Unit)? = null

        override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot? {
            captureCount += 1
            events += "capture:$captureCount"
            captureHandler?.let { return it(captureCount, authenticatedPeerId) }
            return snapshot
        }

        override suspend fun transitionSettingsToMain(
            settingsSnapshot: TvLaunchHostSnapshot,
            authenticatedPeerId: String,
        ): TvLaunchHostSnapshot? {
            transitionCount += 1
            events += "transition"
            transitionHandler?.let { return it(settingsSnapshot, authenticatedPeerId) }
            snapshot = afterSettings
            return afterSettings
        }

        override fun navigateToPlayer(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): Boolean {
            beforeNavigate?.invoke()
            val accepted = session.withLive {
                navigateCount += 1
                events += "navigate"
                onNavigate?.invoke()
                if (navigateResult) {
                    navigatedGenerators += generator
                    onAccepted()
                }
                navigateResult
            } ?: false
            if (accepted) kotlinx.coroutines.runBlocking { afterAccept?.invoke() }
            return accepted
        }
    }

    private fun episode(id: Int = 1001): ResultEpisode = ResultEpisode(
        headerName = "Placeholder Show",
        name = "Placeholder Episode",
        poster = null,
        episode = 1,
        seasonIndex = null,
        season = null,
        data = "placeholder-episode-data",
        apiName = "PlaceholderProvider",
        id = id,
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

    @Suppress("DEPRECATION")
    private fun link(name: String, url: String): ExtractorLink = ExtractorLink(
        source = "PlaceholderProvider",
        name = name,
        url = url,
        referer = "https://media.example/watch",
        quality = 720,
        type = ExtractorLinkType.VIDEO,
    )

    private fun subtitle(): SubtitleData = SubtitleData(
        originalName = "English",
        nameSuffix = "",
        url = "https://media.example/subs/en.vtt",
        origin = SubtitleOrigin.URL,
        mimeType = "text/vtt",
        headers = emptyMap(),
        languageCode = "en",
    )

    private fun header(id: Int = 4242): WireHeader = WireHeader(
        apiName = "PlaceholderProvider",
        url = "https://media.example/watch",
        type = WireMediaType.Movie,
        name = "Placeholder Show",
        poster = "https://media.example/poster.jpg",
        id = id,
    )

    private fun profileSnapshot(
        index: Int = 4,
        name: String = "Living Room Profile",
        locked: Boolean = false,
    ): ProfileSnapshot = ProfileSnapshot(index, name, locked)

    private fun storedBinding(): ProfileBinding = ProfileBinding(
        peerId = peerId,
        phoneAccountKeyIndex = 2,
        tvAccountKeyIndex = 4,
        phoneProfileName = "Phone Profile",
        tvProfileName = "Living Room Profile",
        bindingId = bindingId,
    )

    private fun profileRef(): ProfileBindingRef = ProfileBindingRef(
                phoneAccountKeyIndex = 2,
        tvAccountKeyIndex = 4,
        bindingId = bindingId,
    )

    private fun hostSnapshot(
        kind: TvLaunchHostKind = TvLaunchHostKind.MAIN,
        instance: Any = Any(),
        profile: ProfileSnapshot? = profileSnapshot(),
        authorization: Any? = Any(),
        caller: TvLaunchCaller? = TvLaunchCaller(peerId, hasPlayGrant = true),
    ): TvLaunchHostSnapshot = TvLaunchHostSnapshot(
        kind = kind,
        instance = instance,
        profile = profile,
        authorization = authorization,
        caller = caller,
    )

    private fun request(
        links: List<ExtractorLink> = listOf(
            link("Preferred", "https://media.example/preferred.mp4"),
            link("Other", "https://media.example/other.mp4"),
        ),
        preferredLink: Int? = 0,
        session: TvLaunchSession = FakeSession(),
    ): TvLaunchRequest = TvLaunchRequest(
        handoffId = "handoff-1",
        profile = profileRef(),
        header = header(),
        episode = episode(),
        links = links,
        subtitles = listOf(subtitle()),
        preferredLink = preferredLink,
        session = session,
        authenticatedPeerId = peerId,
    )

    private fun writer(port: FakeCachePort): HeaderCacheWriter = HeaderCacheWriter(
        cachePort = port,
        ioDispatcher = Dispatchers.Unconfined,
        nowMillis = { 1_700_000_000_000L },
    )

    private fun launcher(
        host: FakeHostPort,
        cachePort: FakeCachePort,
        binding: ProfileBinding? = storedBinding(),
        created: MutableList<RemoteLinkGenerator>,
    ): TvLauncher = TvLauncher(
        hostPort = host,
        bindingLookup = { requestedPeer -> binding?.takeIf { it.peerId == requestedPeer } },
        headerCacheWriter = writer(cachePort),
        mainDispatcher = Dispatchers.Unconfined,
        generatorFactory = { launchRequest ->
            RemoteLinkGenerator(
                episodes = listOf(launchRequest.episode),
                links = launchRequest.links,
                subtitles = launchRequest.subtitles,
                preferredLink = launchRequest.preferredLink,
            ).also { created += it }
        },
    )

    @Test
    fun tv_launcher_writes_header_cache_before_playback_navigate() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events)
        val host = FakeHostPort(hostSnapshot(), events)
        var cacheReadyAtNavigate = false
        host.onNavigate = {
            cacheReadyAtNavigate = cachePort.entries.containsKey("4242")
        }
        val created = mutableListOf<RemoteLinkGenerator>()
        val request = request()
        val result = launcher(host, cachePort, created = created).launch(request)

        assertTrue(result is TvLaunchResult.Started)
        assertTrue(result.accepted)
        assertEquals("handoff-1", result.handoffId)
        assertEquals(1001, (result as TvLaunchResult.Started).episodeId)
        assertTrue(cacheReadyAtNavigate)
        assertEquals(listOf("4242"), cachePort.writtenIds)
        val cached = requireNotNull(cachePort.entries["4242"])
        assertEquals(request.header.apiName, cached.apiName)
        assertEquals(request.header.url, cached.url)
        assertEquals(TvType.Movie, cached.type)
        assertEquals(request.header.name, cached.name)
        assertEquals(request.header.poster, cached.poster)
        assertEquals(request.header.id, cached.id)
        val writeIndex = events.indexOf("cache-write:4242")
        val readIndex = events.indexOf("cache-read:4242")
        val navigateIndex = events.indexOf("navigate")
        assertTrue(writeIndex >= 0 && readIndex > writeIndex && navigateIndex > readIndex)
        assertEquals(1, host.navigatedGenerators.size)
        assertSame(created.single(), host.navigatedGenerators.single())
        val forced = PlayerRemotePort.takeForcedInitialLink(created.single())
        assertNotNull(forced)
        assertSame(request.links[0], forced?.first)
    }

    @Test
    fun tv_launcher_accepts_main_and_settings_hosts_and_closes_settings() = runBlocking {
        val mainHost = FakeHostPort(hostSnapshot(kind = TvLaunchHostKind.MAIN))
        val mainCache = FakeCachePort(mutableListOf())
        val mainCreated = mutableListOf<RemoteLinkGenerator>()
        val mainResult = launcher(mainHost, mainCache, created = mainCreated).launch(request())
        assertTrue(mainResult is TvLaunchResult.Started)
        assertEquals(0, mainHost.transitionCount)
        assertEquals(1, mainHost.navigateCount)
        PlayerRemotePort.takeForcedInitialLink(mainCreated.single())

        val events = mutableListOf<String>()
        val settingsInstance = Any()
        val mainInstance = Any()
        val settingsAuth = Any()
        val mainAuth = Any()
        val settings = hostSnapshot(
            kind = TvLaunchHostKind.SETTINGS,
            instance = settingsInstance,
            authorization = settingsAuth,
        )
        val resumedMain = hostSnapshot(
            kind = TvLaunchHostKind.MAIN,
            instance = mainInstance,
            authorization = mainAuth,
        )
        val settingsHost = FakeHostPort(settings, events).apply {
            afterSettings = resumedMain
        }
        val settingsCache = FakeCachePort(events)
        val settingsCreated = mutableListOf<RemoteLinkGenerator>()
        val result = launcher(settingsHost, settingsCache, created = settingsCreated)
            .launch(request())

        assertTrue(result is TvLaunchResult.Started)
        assertEquals(1, settingsHost.transitionCount)
        assertEquals(1, settingsHost.navigateCount)
        assertTrue(events.indexOf("transition") >= 0)
        assertTrue(events.indexOf("transition") < events.indexOf("cache-write:4242"))
        assertTrue(events.indexOf("cache-write:4242") < events.indexOf("navigate"))
        assertEquals(1, settingsHost.navigatedGenerators.size)
        assertSame(settingsCreated.single(), settingsHost.navigatedGenerators.single())
        assertNotNull(PlayerRemotePort.takeForcedInitialLink(settingsCreated.single()))
    }

    @Test
    fun tv_launcher_rejects_selector_background_locked_or_profile_mismatch() = runBlocking {
        val cases = listOf(
            FakeHostPort(null) to HandoffReason.not_ready,
            FakeHostPort(hostSnapshot(kind = TvLaunchHostKind.OTHER)) to HandoffReason.not_ready,
            FakeHostPort(hostSnapshot(profile = profileSnapshot(locked = true))) to
                HandoffReason.profile_locked,
            FakeHostPort(
                hostSnapshot(
                    profile = profileSnapshot(name = "Other TV Profile"),
                ),
            ) to HandoffReason.profile_mismatch,
        )
        for ((host, expectedReason) in cases) {
            val events = mutableListOf<String>()
            val cachePort = FakeCachePort(events)
            val created = mutableListOf<RemoteLinkGenerator>()
            val hostLauncher = launcher(host, cachePort, created = created)
            val result = hostLauncher.launch(request())
            assertTrue(result is TvLaunchResult.Rejected)
            val rejected = result as TvLaunchResult.Rejected
            assertEquals(expectedReason, rejected.reason)
            assertEquals(0, host.navigateCount)
            assertTrue(cachePort.writtenIds.isEmpty())
            assertTrue(cachePort.entries.isEmpty())
            assertTrue(created.isEmpty())
            if (expectedReason == HandoffReason.profile_mismatch) {
                assertEquals("Living Room Profile", rejected.reasonDetail)
                assertFalse(rejected.toString().contains("Living Room Profile"))
                assertFalse(rejected.toString().contains("media.example"))
            }
        }
    }

    @Test
    fun tv_launcher_rejects_busy_and_cleans_forced_link() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events).apply { failWrite = true }
        val host = FakeHostPort(hostSnapshot())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        host.captureHandler = { count, _ ->
            if (count == 1) {
                entered.complete(Unit)
                release.await()
            }
            host.snapshot
        }
        val created = mutableListOf<RemoteLinkGenerator>()
        val hostLauncher = launcher(host, cachePort, created = created)

        val first = async { hostLauncher.launch(request()) }
        entered.await()
        val second = hostLauncher.launch(request())
        assertTrue(second is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.busy, (second as TvLaunchResult.Rejected).reason)
        assertEquals(0, host.navigateCount)
        assertTrue(cachePort.writtenIds.isEmpty())

        release.complete(Unit)
        val firstResult = first.await()
        assertTrue(firstResult is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.not_ready, (firstResult as TvLaunchResult.Rejected).reason)
        assertEquals(1, created.size)
        assertNull(PlayerRemotePort.takeForcedInitialLink(created.single()))
        assertEquals(0, host.navigateCount)
    }

    @Test
    fun tv_launcher_rechecks_profile_and_fenced_auth_after_cache_before_navigate() = runBlocking {
        // Profile changes during cache write: no navigation and forced link cleared.
        val profileEvents = mutableListOf<String>()
        val profileCache = FakeCachePort(profileEvents)
        val profileHost = FakeHostPort(hostSnapshot())
        profileCache.onWrite = {
            profileHost.snapshot = profileHost.snapshot?.copy(
                profile = profileSnapshot(name = "Different TV Profile"),
            )
        }
        val profileCreated = mutableListOf<RemoteLinkGenerator>()
        val profileResult = launcher(profileHost, profileCache, created = profileCreated)
            .launch(request())
        assertTrue(profileResult is TvLaunchResult.Rejected)
        assertEquals(
            HandoffReason.profile_mismatch,
            (profileResult as TvLaunchResult.Rejected).reason,
        )
        assertEquals(0, profileHost.navigateCount)
        assertNull(PlayerRemotePort.takeForcedInitialLink(profileCreated.single()))

        // Authorization fences/reauths with a different token during cache write:
        // no navigation and forced link cleared.
        for (fencedAuthorization in listOf<Any?>(null, Any())) {
            val fenceEvents = mutableListOf<String>()
            val fenceCache = FakeCachePort(fenceEvents)
            val fenceHost = FakeHostPort(hostSnapshot())
            fenceCache.onWrite = {
                fenceHost.snapshot = fenceHost.snapshot?.copy(authorization = fencedAuthorization)
            }
            val fenceCreated = mutableListOf<RemoteLinkGenerator>()
            val fenceResult = launcher(fenceHost, fenceCache, created = fenceCreated)
                .launch(request())
            assertTrue(fenceResult is TvLaunchResult.Rejected)
            assertEquals(
                HandoffReason.not_ready,
                (fenceResult as TvLaunchResult.Rejected).reason,
            )
            assertEquals(0, fenceHost.navigateCount)
            assertNull(PlayerRemotePort.takeForcedInitialLink(fenceCreated.single()))
        }

        // Settings transition to an unauthorized Main: no cache, no player.
        val closeEvents = mutableListOf<String>()
        val closeCache = FakeCachePort(closeEvents)
        val settings = hostSnapshot(
            kind = TvLaunchHostKind.SETTINGS,
            instance = Any(),
        )
        val closeHost = FakeHostPort(settings).apply {
            afterSettings = hostSnapshot(
                kind = TvLaunchHostKind.MAIN,
                instance = Any(),
                authorization = null,
            )
        }
        val closeCreated = mutableListOf<RemoteLinkGenerator>()
        val closeResult = launcher(closeHost, closeCache, created = closeCreated)
            .launch(request())
        assertTrue(closeResult is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.not_ready, (closeResult as TvLaunchResult.Rejected).reason)
        assertEquals(0, closeHost.navigateCount)
        assertTrue(closeCreated.isEmpty())
        assertTrue(closeCache.writtenIds.isEmpty())
    }

    @Test
    fun tv_launcher_navigation_failure_is_not_started_and_clears_forced_link() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events)
        val host = FakeHostPort(hostSnapshot()).apply { navigateResult = false }
        val created = mutableListOf<RemoteLinkGenerator>()
        val result = launcher(host, cachePort, created = created).launch(request())

        assertTrue(result is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.not_ready, (result as TvLaunchResult.Rejected).reason)
        assertEquals(1, host.navigateCount)
        assertTrue(cachePort.entries.containsKey("4242"))
        assertEquals(1, created.size)
        assertTrue(host.navigatedGenerators.isEmpty())
        assertNull(PlayerRemotePort.takeForcedInitialLink(created.single()))
    }

    @Test
    fun tv_launcher_cancellation_during_async_io_clears_forced_link_without_navigate() =
        runBlocking {
            val events = mutableListOf<String>()
            val cachePort = FakeCachePort(events)
            val host = FakeHostPort(hostSnapshot())
            val postCacheEntered = CompletableDeferred<Unit>()
            val holdPostCache = CompletableDeferred<Unit>()
            host.captureHandler = { count, _ ->
                if (count == 2) {
                    postCacheEntered.complete(Unit)
                    holdPostCache.await()
                }
                host.snapshot
            }
            val created = mutableListOf<RemoteLinkGenerator>()
            val hostLauncher = launcher(host, cachePort, created = created)
            val job = async { hostLauncher.launch(request()) }
            postCacheEntered.await()
            assertTrue(cachePort.entries.containsKey("4242"))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertEquals(0, host.navigateCount)
            assertEquals(1, created.size)
            assertNull(PlayerRemotePort.takeForcedInitialLink(created.single()))

            // A cancelled/aborted launch must not leave the busy latch stuck.
            host.captureHandler = null
            val next = hostLauncher.launch(request())
            assertTrue(next is TvLaunchResult.Started)
            assertNotNull(PlayerRemotePort.takeForcedInitialLink(created.last()))
        }

    @Test
    fun tv_launcher_rejects_session_closed_during_cache_before_navigation() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events)
        val host = FakeHostPort(hostSnapshot())
        val session = FakeSession()
        cachePort.onWrite = { session.live = false }
        val created = mutableListOf<RemoteLinkGenerator>()
        val result = launcher(host, cachePort, created = created).launch(
            request(session = session),
        )

        assertTrue(result is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.not_ready, (result as TvLaunchResult.Rejected).reason)
        assertEquals(0, host.navigateCount)
        assertTrue(host.navigatedGenerators.isEmpty())
        assertEquals(1, created.size)
        assertNull(PlayerRemotePort.takeForcedInitialLink(created.single()))
    }

    @Test
    fun tv_launcher_rejects_stale_or_replaced_session_before_navigation() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events)
        val host = FakeHostPort(hostSnapshot())
        val staleSession = FakeSession()
        val replacementSession = FakeSession()
        cachePort.onWrite = {
            staleSession.live = false
            assertTrue(replacementSession.live)
        }
        val created = mutableListOf<RemoteLinkGenerator>()
        val result = launcher(host, cachePort, created = created).launch(
            request(session = staleSession),
        )

        assertTrue(result is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.not_ready, (result as TvLaunchResult.Rejected).reason)
        assertEquals(0, host.navigateCount)
        assertTrue(host.navigatedGenerators.isEmpty())
        assertNull(PlayerRemotePort.takeForcedInitialLink(created.single()))

        // Closing the session just before the main navigation critical step also rejects.
        val atomicPort = FakeCachePort(mutableListOf())
        val atomicHost = FakeHostPort(hostSnapshot())
        val atomicSession = FakeSession()
        atomicHost.beforeNavigate = { atomicSession.live = false }
        val atomicCreated = mutableListOf<RemoteLinkGenerator>()
        val atomicResult = launcher(atomicHost, atomicPort, created = atomicCreated).launch(
            request(session = atomicSession),
        )
        assertTrue(atomicResult is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.not_ready, (atomicResult as TvLaunchResult.Rejected).reason)
        assertEquals(0, atomicHost.navigateCount)
        assertNull(PlayerRemotePort.takeForcedInitialLink(atomicCreated.single()))
    }

    @Test
    fun tv_launcher_rejects_empty_links_before_closing_settings() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events)
        val settings = hostSnapshot(kind = TvLaunchHostKind.SETTINGS, instance = Any())
        val host = FakeHostPort(settings).apply {
            afterSettings = hostSnapshot(kind = TvLaunchHostKind.MAIN, instance = Any())
        }
        val created = mutableListOf<RemoteLinkGenerator>()
        val result = launcher(host, cachePort, created = created).launch(
            request(links = emptyList()),
        )

        assertTrue(result is TvLaunchResult.Rejected)
        assertEquals(HandoffReason.unsupported, (result as TvLaunchResult.Rejected).reason)
        assertEquals(0, host.transitionCount)
        assertEquals(0, host.navigateCount)
        assertTrue(cachePort.writtenIds.isEmpty())
        assertTrue(created.isEmpty())
    }

    @Test
    fun tv_launcher_cancellation_after_accepted_navigation_keeps_forced_link() = runBlocking {
        val events = mutableListOf<String>()
        val cachePort = FakeCachePort(events)
        val host = FakeHostPort(hostSnapshot())
        val accepted = CompletableDeferred<Unit>()
        val holdAfterAccept = CompletableDeferred<Unit>()
        host.afterAccept = {
            accepted.complete(Unit)
            holdAfterAccept.await()
        }
        val created = mutableListOf<RemoteLinkGenerator>()
        val hostLauncher = launcher(host, cachePort, created = created)
        val launchRequest = request()
        val job = async(Dispatchers.Default) { hostLauncher.launch(launchRequest) }
        accepted.await()
        job.cancel()
        holdAfterAccept.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, host.navigateCount)
        assertEquals(1, host.navigatedGenerators.size)
        assertEquals(1, created.size)
        val forced = PlayerRemotePort.takeForcedInitialLink(created.single())
        assertNotNull(forced)
        assertSame(launchRequest.links[0], forced?.first)
    }
}
