package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffReason
import com.lagradost.cloudstream3.lanlink.wire.HandoffState
import com.lagradost.cloudstream3.lanlink.wire.HandoffStatus
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireAudio
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireSub
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.tvlink.ReceiverHandoffSession
import com.lagradost.cloudstream3.tvlink.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverHandoffHandlerTest {
    private val peerId = "phone-1"
    private val bindingId = "0123456789abcdef0123456789abcdef"

    private fun handoff(id: String = "handoff-1", links: List<WireLink>? = null): Handoff = Handoff(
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
        links = links ?: listOf(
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
        startPositionMs = 500L,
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
        val cache: FakeCachePort,
    ) : TvLaunchHostPort {
        var navigations = 0
        var captureCount = 0
        override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot? {
            captureCount++
            return snapshot
        }
        override suspend fun transitionSettingsToMain(
            settingsSnapshot: TvLaunchHostSnapshot,
            authenticatedPeerId: String,
        ): TvLaunchHostSnapshot? = snapshot
        override suspend fun navigateToPlayer(
            mainSnapshot: TvLaunchHostSnapshot,
            generator: RemoteLinkGenerator,
            session: TvLaunchSession,
            onAccepted: () -> Unit,
        ): Boolean {
            val accepted = session.withLive {
                navigations++
                onAccepted()
                true
            } ?: false
            return accepted
        }
    }

    private class FakeSession(
        override val authenticatedPeerId: String,
        override val sessionToken: String = "token-1",
        override val sessionGeneration: Long = 1L,
    ) : ReceiverHandoffSession {
        var live = true
        var authorized = true
        val statuses = ArrayList<HandoffStatus>()
        override fun isLive(): Boolean = live
        override fun <T : Any> withLive(action: () -> T): T? = if (live) action() else null
        override fun authorizePlay(): Boolean = live && authorized
        override fun sendStatus(status: HandoffStatus): Boolean {
            if (!live) return false
            statuses += status
            return true
        }
    }

    private fun hostSnapshot(
        profile: ProfileSnapshot? = ProfileSnapshot(4, "Living Room Profile"),
        hasPlayGrant: Boolean = true,
    ) = TvLaunchHostSnapshot(
        kind = TvLaunchHostKind.MAIN,
        instance = Any(),
        profile = profile,
        authorization = Any(),
        caller = TvLaunchCaller("phone-1", hasPlayGrant),
    )

    private fun launcher(
        host: FakeHostPort,
        cache: FakeCachePort,
        binding: ProfileBinding? = ProfileBinding(
            peerId = peerId,
            phoneAccountKeyIndex = 2,
            tvAccountKeyIndex = 4,
            phoneProfileName = "Phone Profile",
            tvProfileName = "Living Room Profile",
            bindingId = bindingId,
        ),
    ): TvLauncher = TvLauncher(
        hostPort = host,
        bindingLookup = { requested -> binding?.takeIf { it.peerId == requested } },
        headerCacheWriter = HeaderCacheWriter(
            cachePort = cache,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { 1L },
        ),
        mainDispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun receiver_handoff_requires_live_authorized_pinned_play_grant_and_emits_statuses() = runBlocking {
        val cache = FakeCachePort()
        val host = FakeHostPort(hostSnapshot(), cache)
        val handler = ReceiverHandoffHandler(launcher(host, cache))
        val session = FakeSession(peerId)

        session.live = false
        assertFalse(handler.handle(handoff("closed"), session))
        session.live = true
        session.authorized = false
        assertFalse(handler.handle(handoff("unauth"), session))
        assertTrue(host.cache.entries.isEmpty())
        assertEquals(0, host.navigations)

        session.authorized = true
        assertTrue(handler.handle(handoff("live"), session))
        assertEquals(
            listOf(HandoffState.RECEIVED, HandoffState.STARTED),
            session.statuses.map { it.state },
        )
        assertEquals(1, host.navigations)
        assertNotNull(cache.entries["4242"])
    }

    @Test
    fun receiver_handoff_rejects_duplicate_and_closed_during_cache_without_status_after_close() = runBlocking {
        val cache = FakeCachePort()
        val host = FakeHostPort(hostSnapshot(), cache)
        val handler = ReceiverHandoffHandler(launcher(host, cache))
        val session = FakeSession(peerId)
        assertTrue(handler.handle(handoff("once"), session))
        assertFalse("duplicate id ignored", handler.handle(handoff("once"), session))
        assertEquals(1, host.navigations)
        assertEquals(2, session.statuses.size)

        val cache2 = FakeCachePort()
        val host2 = FakeHostPort(hostSnapshot(), cache2)
        val session2 = FakeSession(peerId)
        cache2.onWrite = { session2.live = false }
        val handler2 = ReceiverHandoffHandler(launcher(host2, cache2))
        assertFalse(handler2.handle(handoff("closed-during-cache"), session2))
        assertEquals(0, host2.navigations)
        assertEquals(listOf(HandoffState.RECEIVED), session2.statuses.map { it.state })
    }

    @Test
    fun receiver_handoff_rejects_profile_mismatch_locked_and_unsupported_with_status() = runBlocking {
        val cache = FakeCachePort()
        val mismatchHost = FakeHostPort(
            hostSnapshot(profile = ProfileSnapshot(5, "Different TV Profile")),
            cache,
        )
        val session = FakeSession(peerId)
        assertFalse(ReceiverHandoffHandler(launcher(mismatchHost, cache)).handle(handoff("mismatch"), session))
        assertEquals(HandoffReason.profile_mismatch, session.statuses.last().reason)
        assertEquals(HandoffState.REJECTED, session.statuses.last().state)
        assertEquals(0, mismatchHost.navigations)

        val lockedHost = FakeHostPort(
            hostSnapshot(profile = ProfileSnapshot(4, "Living Room Profile", locked = true)),
            cache,
        )
        val session2 = FakeSession(peerId)
        assertFalse(ReceiverHandoffHandler(launcher(lockedHost, cache)).handle(handoff("locked"), session2))
        assertEquals(HandoffReason.profile_locked, session2.statuses.last().reason)

        val emptyHost = FakeHostPort(hostSnapshot(), cache)
        val session3 = FakeSession(peerId)
        assertFalse(
            ReceiverHandoffHandler(launcher(emptyHost, cache)).handle(
                handoff("empty", links = emptyList()),
                session3,
            ),
        )
        assertEquals(HandoffReason.unsupported, session3.statuses.last().reason)
    }
}
