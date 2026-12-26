package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.tvlink.cw.CwResolvedPlayback
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** Batch 1A end-to-end simulation fixture scenarios. Later slices add their scenarios here. */
class TvLinkSimulationTest {
    @get:Rule val timeout = Timeout.seconds(45)
    @get:Rule val folder = TemporaryFolder()

    @Suppress("DEPRECATION")
    private fun link(url: String = "https://media.example/media/opaque%2Fid?token=placeholder"): ExtractorLink =
        ExtractorLink(
            source = "PlaceholderExtension",
            name = "Direct — 日本語",
            url = url,
            referer = "https://media.example/page",
            quality = 720,
            headers = mapOf("X-Fixture" to "placeholder"),
            type = ExtractorLinkType.VIDEO,
        )

    private fun episode(
        id: Int = -1001,
        parentId: Int = -202,
        episodeNumber: Int = 4,
        header: String = "Placeholder Show — 日本語",
    ): ResultEpisode = ResultEpisode(
        headerName = header,
        name = "Opaque Episode",
        poster = null,
        episode = episodeNumber,
        seasonIndex = null,
        season = null,
        data = "opaque%2Fid+==",
        apiName = "PlaceholderProvider",
        id = id,
        index = episodeNumber - 1,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = parentId,
        videoWatchState = VideoWatchState.None,
    )

    private suspend fun advancePlayback(fixture: TvLinkSimulationFixture, totalMs: Long, stepMs: Long = 15_000L) {
        var remaining = totalMs
        while (remaining > 0L) {
            val step = minOf(stepMs, remaining)
            fixture.advanceVirtualTime(step)
            remaining -= step
            delay(5)
        }
    }

    @Test
    fun three_hour_playback_stays_one_session_with_virtual_keepalives() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.seedHeader(
                headerId = -202,
                url = "https://media.example/watch?opaque=1",
                name = "Placeholder Show — 日本語",
            )
            fixture.phoneResumeStore.position = 62_056L
            fixture.phoneResumeStore.duration = 310_656L
            fixture.start()
            val ep = episode()
            val media = link()
            val initialToken = requireNotNull(fixture.phoneTarget).sessionToken
            fixture.sendAndAwaitPlaying(ep, listOf(media), operationId = "op-3h")
            assertEquals(1L, fixture.tvLaunchNavigations)
            assertEquals("Placeholder Show — 日本語", fixture.phoneView.title)
            assertEquals("E4", fixture.phoneView.episodeLabel)
            assertEquals(
                "real-shaped negative episode id must persist in TV resume store",
                -1001,
                fixture.tvResumeStore.writes.lastOrNull()?.episodeId,
            )
            assertTrue("header cache must accept negative parent id", fixture.tvCache.entries.containsKey("-202"))
            assertEquals(setOf("playPause", "seek", "selectOptions"), fixture.phoneView.capabilitiesOrEmpty())

            advancePlayback(fixture, 3L * 60L * 60L * 1000L)
            val view = fixture.awaitPhoneView(8_000L) {
                it.visible && it.active && it.playing &&
                    it.positionMs >= 3L * 60L * 60L * 1000L - 20_000L
            }
            assertEquals("3h playback must not create a replacement session", initialToken, fixture.phoneTarget?.sessionToken)
            assertTrue("same session generation", requireNotNull(fixture.phoneTarget).sessionGeneration >= 1L)
            assertEquals("only one TV launch", 1L, fixture.tvLaunchNavigations)
            assertTrue("phone keepalive fired across virtual 3h: ${fixture.phoneKeepAliveFired}", fixture.phoneKeepAliveFired >= 700L)
            assertTrue("TV keepalive fired across virtual 3h: ${fixture.tvKeepAliveFired}", fixture.tvKeepAliveFired >= 700L)
            assertTrue(view.playing)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun link_lost_and_restored_mid_playback_and_mid_command() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            val ep = episode()
            val media = link()
            fixture.sendAndAwaitPlaying(ep, listOf(media), operationId = "op-loss")
            val oldToken = requireNotNull(fixture.phoneTarget).sessionToken
            val oldGen = fixture.phoneView.playerGen
            advancePlayback(fixture, 30_000L)
            fixture.awaitPhoneView(5_000L) { it.positionMs >= 25_000L }

            fixture.takeLinkDown()
            assertTrue("TV playback continues while the link is down", fixture.tvPlayer?.playing == true)
            advancePlayback(fixture, 20_000L)
            fixture.sendPhoneAction(PlayerAction.pause) // mid-command link loss: TV must not apply this

            fixture.restoreLink()
            val restored = fixture.awaitPhoneView(6_000L) {
                it.visible && it.active && it.playing &&
                    it.positionMs >= 45_000L && it.pendingAction == null
            }
            assertNotEquals("restored link must use a fresh exact session", oldToken, fixture.phoneTarget?.sessionToken)
            assertEquals("same TV player generation survives link loss", oldGen, restored.playerGen)
            assertTrue("lost command must not pause the TV", fixture.tvPlayer?.playing == true)
            assertEquals(restored.title, fixture.phoneView.title)

            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
            assertFalse("post-restore command must control TV", fixture.tvPlayer?.playing == true)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun either_process_restart_recovers_exact_session_and_control() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.seedHeader(headerId = -202, url = "https://media.example/watch?opaque=1")
            fixture.start()
            fixture.sendAndAwaitPlaying(episode(id = -1001, episodeNumber = 4), listOf(link()), operationId = "op-tv-restart")
            assertEquals(1L, fixture.tvLaunchNavigations)

            fixture.restartTvProcess()
            fixture.awaitPhoneView(5_000L) { !it.visible }
            fixture.sendAndAwaitPlaying(episode(id = -1002, episodeNumber = 5), listOf(link()), operationId = "op-after-tv-restart")
            assertEquals(2L, fixture.tvLaunchNavigations)

            val beforePhoneRestart = fixture.phoneView
            val tokenBefore = requireNotNull(fixture.phoneTarget).sessionToken
            fixture.restartPhoneProcess()
            val afterPhoneRestart = fixture.awaitPhoneView(6_000L) {
                it.visible && it.active && it.playing && it.title != null
            }
            assertNotEquals(tokenBefore, fixture.phoneTarget?.sessionToken)
            assertEquals(beforePhoneRestart.title, afterPhoneRestart.title)
            assertEquals(beforePhoneRestart.playerGen, afterPhoneRestart.playerGen)
            assertTrue(afterPhoneRestart.positionMs >= beforePhoneRestart.positionMs)

            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
            assertFalse(fixture.tvPlayer?.playing == true)
        } finally {
            fixture.close()
        }
    }

    /** The real lock-screen controller wired to the fixture's real runtime and real remote state. */
    private class Lock(fixture: TvLinkSimulationFixture) {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val holds = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val stops = java.util.concurrent.atomic.AtomicInteger()
        val controller = com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenController(
            scope = scope,
            view = fixture.phonePlayerState,
            phone = fixture.phoneRuntime.phoneState,
            nowMs = { fixture.clock.nowMs },
            setHold = { holds += it; fixture.phoneRuntime.setBackgroundHold(it) },
            startService = { starts.incrementAndGet(); true },
            stopService = { stops.incrementAndGet() },
            askNotificationPermission = { true },
            recheckMs = 20L,
        ).also { it.start() }
        init {
            scope.launch { fixture.phoneWiring.backend.status.collect { controller.onHandoffStatus(it.status) } }
        }
        val holding: Boolean get() = holds.lastOrNull() == true
        fun close() = scope.cancel()
    }

    private suspend fun until(timeoutMs: Long = 5_000L, what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!cond()) {
            if (System.nanoTime() >= deadline) throw AssertionError("timeout: $what")
            delay(10)
        }
    }

    @Test
    fun locked_during_playback_keeps_same_session_and_commands_work() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-bg")
            val oldToken = requireNotNull(fixture.phoneTarget).sessionToken
            val playerGen = fixture.phoneView.playerGen
            until(what = "service+hold up") { lock.holding && lock.starts.get() == 1 }

            fixture.setPhoneForeground(false) // screen locked / app in background
            advancePlayback(fixture, 60_000L)
            assertEquals("same session while locked", oldToken, fixture.phoneTarget?.sessionToken)
            assertTrue(fixture.tvPlayer?.playing == true)
            assertEquals(0, lock.stops.get())

            fixture.sendPhoneAction(PlayerAction.pause) // lock-screen pause button path
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
            assertFalse("command reached the TV while locked", fixture.tvPlayer?.playing == true)
            fixture.sendPhoneAction(PlayerAction.seekTo, 5_000L)
            fixture.awaitPhoneView(5_000L) { it.positionMs in 4_000L..8_000L && it.pendingAction == null }

            fixture.setPhoneForeground(true)
            assertEquals("unlock does not reconnect", oldToken, fixture.phoneTarget?.sessionToken)
            assertEquals(playerGen, fixture.phoneView.playerGen)
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun background_without_playback_still_disconnects() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            val oldToken = requireNotNull(fixture.phoneTarget).sessionToken
            fixture.setPhoneForeground(false)
            until(what = "session dropped") { fixture.phoneRuntime.targets.value.isEmpty() }
            assertEquals(0, lock.starts.get())
            assertFalse(lock.holding)
            fixture.setPhoneForeground(true)
            until(6_000L, "reconnect on foreground") {
                fixture.phoneTarget != null && fixture.phoneTarget?.sessionToken != oldToken
            }
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun episode_gap_keeps_service_and_link_then_next_player_resumes_same_session() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            fixture.sendAndAwaitPlaying(episode(id = -1001, episodeNumber = 4), listOf(link()), operationId = "op-e4")
            val token = requireNotNull(fixture.phoneTarget).sessionToken
            until(what = "up") { lock.holding }
            fixture.setPhoneForeground(false)

            fixture.closeTvPlayer()
            fixture.awaitPhoneView(5_000L) { !it.visible }
            until(what = "waiting model") { lock.controller.model.value.waiting }
            advancePlayback(fixture, 60_000L)
            assertTrue("held through the TV-closed gap", lock.holding)
            assertEquals(0, lock.stops.get())
            assertEquals(token, fixture.phoneTarget?.sessionToken)

            // The next-episode request needs the phone link during the gap.
            fixture.sendAndAwaitPlaying(episode(id = -1002, episodeNumber = 5), listOf(link()), operationId = "op-e5")
            until(what = "live again") { !lock.controller.model.value.waiting }
            assertEquals(token, fixture.phoneTarget?.sessionToken)
            assertEquals(1, lock.starts.get())
            assertEquals(0, lock.stops.get())
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun tv_closed_and_nothing_follows_stops_the_service_after_90_seconds() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-close")
            until(what = "up") { lock.holding }
            fixture.setPhoneForeground(false)
            fixture.closeTvPlayer()
            fixture.awaitPhoneView(5_000L) { !it.visible }
            advancePlayback(fixture, 100_000L)
            until(what = "service stopped") { lock.stops.get() == 1 }
            assertFalse(lock.holding)
            until(what = "backgrounded link released") { fixture.phoneRuntime.targets.value.isEmpty() }
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun link_loss_two_minutes_recovers_with_service_kept() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-loss2")
            until(what = "up") { lock.holding }
            fixture.setPhoneForeground(false)
            val gen = fixture.phoneView.playerGen
            fixture.takeLinkDown()
            advancePlayback(fixture, 120_000L)
            assertTrue("service+hold kept although the shared view hid", lock.holding)
            assertEquals(0, lock.stops.get())
            fixture.restoreLink() // backgrounded phone reconnects by itself
            val back = fixture.awaitPhoneView(8_000L) { it.visible && it.active && it.pendingAction == null }
            assertEquals(gen, back.playerGen)
            until(what = "live model") { !lock.controller.model.value.waiting }
            assertEquals(0, lock.stops.get())
            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun link_loss_over_five_minutes_stops_service_and_releases_link() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-loss6")
            until(what = "up") { lock.holding }
            fixture.setPhoneForeground(false)
            fixture.takeLinkDown()
            advancePlayback(fixture, 4L * 60_000L)
            assertTrue(lock.holding)
            advancePlayback(fixture, 2L * 60_000L)
            until(what = "service stopped after >5 min") { lock.stops.get() == 1 }
            assertFalse(lock.holding)
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun tap_lock_at_once_links_arrive_25_seconds_later_plays_on_the_same_session() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            fixture.seedApprovedPhoneBinding()
            val lock = Lock(fixture).also { lockRef = it }
            val token = requireNotNull(fixture.phoneTarget).sessionToken
            lock.controller.onFinding("Living Room TV") // tap on "Play on <TV>"; upstream starts resolving links
            until(what = "service+hold at the tap") { lock.starts.get() == 1 && lock.holding }
            fixture.setPhoneForeground(false) // locked at once
            advancePlayback(fixture, 25_000L) // provider search
            assertEquals("link stays up during the search", token, fixture.phoneTarget?.sessionToken)
            assertTrue(lock.controller.model.value.finding)
            assertEquals(0, lock.stops.get())

            fixture.sendAndAwaitPlaying(episode(id = -2002, episodeNumber = 2), listOf(link()), operationId = "op-find") // links arrived
            until(what = "live") { lock.controller.model.value.starting == null }
            assertEquals(token, fixture.phoneTarget?.sessionToken)
            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
            assertEquals(1, lock.starts.get()); assertEquals(0, lock.stops.get())
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun consent_refused_while_locked_without_existing_binding() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            lock.controller.onFinding("Living Room TV")
            until(what = "service+hold at the tap") { lock.starts.get() == 1 && lock.holding }
            fixture.setPhoneForeground(false)
            advancePlayback(fixture, 5_000L)
            val failure = try {
                fixture.sendToTv(episode(), listOf(link()), operationId = "op-consent-locked")
                null
            } catch (error: AssertionError) {
                error
            }
            assertTrue("expected NOT_READY refusal, got $failure", failure?.message?.contains("NOT_READY") == true)
            assertNull(fixture.phoneWiring.backend.bindingConsentPrompt())
            assertTrue(
                fixture.phoneWiring.backend.consentState.value is
                    com.lagradost.cloudstream3.tvlink.ProfileBindingConsentUiState.Idle,
            )
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun send_then_lock_at_once_keeps_session_and_ends_in_a_controllable_player() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
            fixture.seedApprovedPhoneBinding()
            val lock = Lock(fixture).also { lockRef = it }
            val token = requireNotNull(fixture.phoneTarget).sessionToken
            val send = kotlinx.coroutines.GlobalScope.async {
                fixture.sendToTv(episode(), listOf(link()), operationId = "op-lock")
            }
            until(what = "service started on Sending") { lock.starts.get() == 1 && lock.holding }
            fixture.setPhoneForeground(false) // user locks the phone right after confirming
            send.await()
            fixture.awaitPhoneView(6_000L) { it.visible && it.active && it.playing && it.title != null }
            assertEquals("same session through send+lock", token, fixture.phoneTarget?.sessionToken)
            until(what = "live model") { lock.controller.model.value.starting == null }
            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
            assertEquals(1, lock.starts.get())
            assertEquals(0, lock.stops.get())
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun five_quick_volume_presses_end_at_ten_and_a_fast_slider_drag_ends_at_the_last_value() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-vol")
            fixture.awaitPhoneView(5_000L) { it.volume?.level == 5 }
            for (level in 6..10) fixture.setPhoneVolume(level) // 5 presses, no waiting between them
            fixture.advanceVirtualTime(1_000L)
            fixture.awaitPhoneView(8_000L) { it.volume?.level == 10 && it.pendingVolumeLevel == null }
            assertEquals("TV ends at 10", 10, fixture.tvVolumeLevel)
            assertTrue("coalesced, not 5 round trips: ${fixture.volumeCommandLevels}", fixture.volumeCommandLevels.size < 5)

            for (level in listOf(12, 3, 14, 7, 2, 9, 4)) fixture.setPhoneVolume(level) // slider drag
            fixture.advanceVirtualTime(1_000L)
            fixture.awaitPhoneView(8_000L) { it.volume?.level == 4 && it.pendingVolumeLevel == null }
            assertEquals(4, fixture.tvVolumeLevel)
            assertEquals(4, fixture.volumeCommandLevels.last())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun idle_no_player_session_survives_ten_virtual_minutes_with_keepalive() = runBlocking {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            val initialToken = requireNotNull(fixture.phoneTarget).sessionToken
            assertTrue("no TV player is attached in the idle fixture", fixture.tvPlayer == null)
            assertTrue("no TV launch in idle fixture", fixture.tvLaunchNavigations == 0L)
            assertFalse(fixture.phoneView.visible)

            advancePlayback(fixture, 10L * 60L * 1000L)
            assertEquals(
                "idle no-player connected session must stay alive on keepalives",
                initialToken,
                fixture.phoneTarget?.sessionToken,
            )
            assertTrue("idle phone keepalives fired: ${fixture.phoneKeepAliveFired}", fixture.phoneKeepAliveFired >= 38L)
            assertTrue("idle TV keepalives fired: ${fixture.tvKeepAliveFired}", fixture.tvKeepAliveFired >= 38L)
            assertFalse(fixture.phoneView.visible)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun keepalive_disabled_drops_session_after_45_virtual_seconds() = runBlocking {
        val fixture = TvLinkSimulationFixture(folder.newFolder(), keepAliveEnabled = false)
        try {
            fixture.start()
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-no-keepalive")
            val initialToken = requireNotNull(fixture.phoneTarget).sessionToken

            fixture.advanceVirtualTime(44_000L)
            delay(30)
            assertEquals(
                "session must still be alive immediately before the 45 s idle deadline",
                initialToken,
                fixture.phoneTarget?.sessionToken,
            )

            fixture.advanceVirtualTime(2_000L)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (fixture.phoneTarget?.sessionToken == initialToken && System.nanoTime() < deadline) {
                delay(20)
            }
            assertNotEquals(
                "no keepalive must lose the old session at 45 virtual seconds (fresh reconnect is a new session)",
                initialToken,
                fixture.phoneTarget?.sessionToken,
            )
        } finally {
            fixture.close()
        }
    }

    @Suppress("DEPRECATION_ERROR", "DEPRECATION")
    private fun cwSeriesResponse(): TvSeriesLoadResponse = TvSeriesLoadResponse(
        name = "Placeholder Show — 日本語",
        url = "https://media.example/watch?opaque=1",
        apiName = "PlaceholderProvider",
        type = TvType.TvSeries,
        episodes = listOf(
            Episode(data = "episode-1-data", name = "Episode 1", season = 1, episode = 1),
            Episode(data = "episode-2-data", name = "Episode 2", season = 1, episode = 2),
            Episode(data = "episode-3-data", name = "Episode 3", season = 1, episode = 3),
            Episode(data = "episode-4-data", name = "Episode 4", season = 1, episode = 4),
        ),
        posterUrl = "https://media.example/poster.jpg",
    )

    private fun cwEpisode(
        response: TvSeriesLoadResponse,
        season: Int,
        episode: Int,
        index: Int,
    ): ResultEpisode {
        val mainId = response.getId()
        return ResultEpisode(
            headerName = response.name,
            name = "Episode $episode",
            poster = response.posterUrl,
            episode = episode,
            seasonIndex = season,
            season = season,
            data = "episode-$episode-data",
            apiName = response.apiName,
            id = mainId + season * 100_000 + episode + 1,
            index = index,
            position = 0L,
            duration = 0L,
            score = null,
            description = null,
            isFiller = null,
            tvType = TvType.TvSeries,
            parentId = mainId,
            videoWatchState = VideoWatchState.None,
        )
    }

    private fun installFakeCwProvider(fixture: TvLinkSimulationFixture, response: TvSeriesLoadResponse) {
        fixture.cwHasExtension = { apiName -> apiName == response.apiName }
        fixture.cwLoadResponse = { _, _ -> response }
        fixture.cwResolvePlayback = { _, _ -> CwResolvedPlayback(listOf(link()), emptyList()) }
    }

    @Test
    fun a_phone_sent_player_knows_its_next_sibling_for_the_resume_save_but_not_after_the_last_episode() = runBlocking {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(), url = response.url, name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                ep2, listOf(link()), operationId = "op-nm-1",
                siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2)),
            )
            val next = fixture.tvNextMeta() as? ResultEpisode
            assertNotNull("next sibling reaches the TV resume save", next)
            assertEquals(3, next!!.episode)
            assertEquals(1, next.season)
            assertEquals(ep2.parentId, next.parentId)
            assertEquals(cwEpisode(response, 1, 3, index = 2).id, next.id)
            // The last episode has no next: upstream then removes the card, as it should.
            fixture.sendAndAwaitPlaying(
                cwEpisode(response, 1, 3, index = 2), listOf(link()), operationId = "op-nm-2",
                siblings = listOf(cwEpisode(response, 1, 2, index = 0)),
            )
            assertNull(fixture.tvNextMeta())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun phone_sent_episode_prefetches_at_90s_counts_down_and_launches_next() = runBlocking {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            val prev = cwEpisode(response, 1, 1, index = 0)
            val next = cwEpisode(response, 1, 3, index = 2)
            fixture.sendAndAwaitPlaying(
                episode = ep2,
                links = listOf(link()),
                operationId = "op-prefetch",
                siblings = listOf(prev, next),
            )
            fixture.awaitPhoneView(5_000L) { it.hasNext && it.nextTitle == "S1:E3" && it.hasPrev }
            assertEquals(1L, fixture.tvLaunchNavigations)

            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            // Let the real phone resolver receive the CW request and send the staged handoff.
            val stagedDeadline = System.nanoTime() + 3_000_000_000L
            while (!fixture.episodeStaged && System.nanoTime() < stagedDeadline) {
                fixture.pumpMainQueue()
                delay(10)
            }
            assertTrue("next episode must be prefetched before the countdown", fixture.episodeStaged)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertTrue("countdown should be 10 at end: ${fixture.episodeUi}", fixture.episodeUi.countdownSeconds in 1..10)
            advancePlayback(fixture, 10_500L, stepMs = 1_000L)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (fixture.tvLaunchNavigations < 2L && System.nanoTime() < deadline) delay(20)
            assertEquals("prefetched next episode must launch after countdown", 2L, fixture.tvLaunchNavigations)
            fixture.awaitPhoneView(5_000L) { it.episodeLabel == "S1 E3" && it.hasNext }
            assertEquals("S1 E3", fixture.phoneView.episodeLabel)
            assertEquals("S1:E4", fixture.phoneView.nextTitle)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun received_next_episode_survives_link_drop_and_launches_at_countdown_end() = runBlocking {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                episode = ep2,
                links = listOf(link()),
                operationId = "op-link-drop-next",
                siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2)),
            )
            advancePlayback(fixture, 210_000L)
            val stagedDeadline = System.nanoTime() + 3_000_000_000L
            while (!fixture.episodeStaged && System.nanoTime() < stagedDeadline) {
                fixture.pumpMainQueue()
                delay(10)
            }
            assertTrue("staged handoff must arrive before link loss", fixture.episodeStaged)
            fixture.takeLinkDown()
            fixture.signalTvEnded()
            fixture.awaitPhoneView(2_000L) { true }
            assertTrue(fixture.episodeUi.countdownSeconds != null)
            advancePlayback(fixture, 10_500L, stepMs = 1_000L)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (fixture.tvLaunchNavigations < 2L && System.nanoTime() < deadline) delay(20)
            assertEquals("received next episode must still launch after link loss", 2L, fixture.tvLaunchNavigations)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun unknown_duration_asks_at_real_end_and_still_counts_down() = runBlocking {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 0L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                episode = ep2,
                links = listOf(link()),
                operationId = "op-unknown-duration",
                siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2)),
            )
            advancePlayback(fixture, 30_000L)
            delay(100)
            assertEquals("no prefetch without duration", null, fixture.episodeUi.countdownSeconds)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(3_000L) { it.countdownSeconds != null }
            advancePlayback(fixture, 10_500L, stepMs = 1_000L)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (fixture.tvLaunchNavigations < 2L && System.nanoTime() < deadline) delay(20)
            assertEquals(2L, fixture.tvLaunchNavigations)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun tv_native_playback_exposes_neighbors_without_phone_sent_countdown() = runBlocking {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            val ep1 = episode(id = -1011, episodeNumber = 1)
            val ep2 = episode(id = -1012, episodeNumber = 2)
            val ep3 = episode(id = -1013, episodeNumber = 3)
            fixture.attachNativePlayback(ep2, listOf(ep1, ep2, ep3), index = 1)
            val view = fixture.awaitPhoneView(5_000L) {
                it.visible && it.active && it.hasPrev && it.hasNext && it.nextTitle == "E3"
            }
            assertEquals("E3", view.nextTitle)
            assertNull(view.countdownSeconds)
            assertNull(view.findingTitle)
            assertNull(view.episodeNotice)
        } finally {
            fixture.close()
        }
    }
    private suspend fun awaitLaunchCount(fixture: TvLinkSimulationFixture, count: Long) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (fixture.tvLaunchNavigations < count && System.nanoTime() < deadline) {
            fixture.pumpMainQueue()
            delay(20)
        }
        assertEquals(count, fixture.tvLaunchNavigations)
    }

    private suspend fun awaitStaged(fixture: TvLinkSimulationFixture) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!fixture.episodeStaged && System.nanoTime() < deadline) {
            fixture.pumpMainQueue()
            delay(10)
        }
        assertTrue("next episode must be staged ui=${fixture.episodeUi} launches=${fixture.tvLaunchNavigations} staged=${fixture.episodeStaged} phone=${fixture.phoneView}", fixture.episodeStaged)
    }

    @Test
    fun locked_phone_through_episode_end_plays_three_in_a_row() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        var lockRef: Lock? = null
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            val ep1 = cwEpisode(response, 1, 1, index = 0)
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            val ep3 = cwEpisode(response, 1, 3, index = 2)
            fixture.sendAndAwaitPlaying(
                episode = ep1,
                links = listOf(link()),
                operationId = "op-locked-3",
                siblings = listOf(ep2),
            )
            until(what = "service+hold up") { lock.holding && lock.starts.get() == 1 }
            val token = requireNotNull(fixture.phoneTarget).sessionToken
            fixture.setPhoneForeground(false)

            for ((endCount, nextTitle) in listOf(2L to "S1 E2", 3L to "S1 E3")) {
                advancePlayback(fixture, 210_000L, stepMs = 15_000L)
                awaitStaged(fixture)
                assertTrue("TV reports expecting next during prefetch", fixture.phoneView.expectingNext)
                fixture.signalTvEnded()
                fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
                advancePlayback(fixture, 10_500L, stepMs = 1_000L)
                awaitLaunchCount(fixture, endCount)
                fixture.awaitPhoneView(5_000L) { it.episodeLabel == nextTitle && it.active && it.playing }
                assertEquals("locked phone keeps same session", token, fixture.phoneTarget?.sessionToken)
                assertEquals(0, lock.stops.get())
            }
            assertEquals(3L, fixture.tvLaunchNavigations)
            assertEquals("S1 E3", fixture.phoneView.episodeLabel)
            assertEquals("S1:E4", fixture.phoneView.nextTitle)
            assertTrue("TV still playing while phone locked", fixture.tvPlayer?.playing == true)
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun next_from_lock_screen_uses_registry_and_updates_version() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        var lockRef: Lock? = null
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val lock = Lock(fixture).also { lockRef = it }
            val ep1 = cwEpisode(response, 1, 1, index = 0)
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                episode = ep1,
                links = listOf(link()),
                operationId = "op-lock-next",
                siblings = listOf(ep2),
            )
            fixture.awaitPhoneView(5_000L) { it.hasNext && it.nextTitle == "S1:E2" && !it.hasPrev }
            until(what = "service+hold up") { lock.holding }
            fixture.setPhoneForeground(false)
            val token = requireNotNull(fixture.phoneTarget).sessionToken
            val nav = com.lagradost.cloudstream3.tvlink.lockscreen.TvLinkEpisodeNavRegistry.nav
            assertEquals(token, fixture.phoneTarget?.sessionToken)
            val version = nav.version.value
            assertTrue(nav.hasNext())
            assertFalse(nav.hasPrevious())
            nav.next()
            awaitLaunchCount(fixture, 2L)
            fixture.awaitPhoneView(5_000L) { it.episodeLabel == "S1 E2" && it.hasPrev && it.hasNext }
            assertTrue("version bumps when hasPrev/hasNext change", nav.version.value > version)
            assertTrue(nav.hasPrevious())
            assertTrue(nav.hasNext())
            assertEquals(token, fixture.phoneTarget?.sessionToken)
            assertEquals(0, lock.stops.get())
        } finally {
            lockRef?.close(); fixture.close()
        }
    }

    @Test
    fun cancel_from_phone_stays_ended_without_launch() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                episode = ep2,
                links = listOf(link()),
                operationId = "op-cancel",
                siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2)),
            )
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertNotNull("TV countdown is running", fixture.episodeUi.countdownSeconds)
            fixture.sendPhoneEpisode(com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.cancel)
            assertEquals(
                "Cancel shows immediately on the phone",
                com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.cancel,
                fixture.phoneView.pendingEpisodeAction,
            )
            assertFalse(
                "countdown row hides immediately",
                com.lagradost.cloudstream3.tvlink.player.PlayerMediaText.showCountdownRow(fixture.phoneView),
            )
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds == null }
            val cancelDeadline = System.nanoTime() + 3_000_000_000L
            while (fixture.episodeUi.countdownSeconds != null && System.nanoTime() < cancelDeadline) {
                fixture.pumpMainQueue()
                delay(10)
            }
            assertNull("phone Cancel stops the TV countdown", fixture.episodeUi.countdownSeconds)
            assertFalse("cancel clears staged", fixture.episodeStaged)
            advancePlayback(fixture, 60_000L, stepMs = 5_000L)
            delay(100)
            assertNull("cancel stays at end: no countdown returns", fixture.episodeUi.countdownSeconds)
            assertEquals("cancel must not launch later", 1L, fixture.tvLaunchNavigations)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun play_now_from_phone_launches_tv_countdown_next_episode_without_waiting() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                episode = ep2,
                links = listOf(link()),
                operationId = "op-play-now",
                siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2)),
            )
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertNotNull("TV countdown is running", fixture.episodeUi.countdownSeconds)
            assertEquals(1L, fixture.tvLaunchNavigations)

            fixture.sendPhoneEpisode(com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.playNow)
            fixture.awaitPhoneView(5_000L) {
                it.pendingEpisodeAction == com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.playNow ||
                    it.episodeLabel == "S1 E3"
            }
            awaitLaunchCount(fixture, 2L)
            fixture.awaitPhoneView(5_000L) { it.episodeLabel == "S1 E3" }
            assertEquals(2L, fixture.tvLaunchNavigations)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancel_then_relaunch_same_episode_from_phone_counts_down_again() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            val siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2))
            fixture.sendAndAwaitPlaying(ep2, listOf(link()), operationId = "op-relaunch-1", siblings = siblings)
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            fixture.sendPhoneEpisode(com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.cancel)
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds == null }
            val stopDeadline = System.nanoTime() + 3_000_000_000L
            while (fixture.episodeUi.countdownSeconds != null && System.nanoTime() < stopDeadline) {
                fixture.pumpMainQueue()
                delay(10)
            }
            assertNull("TV countdown canceled", fixture.episodeUi.countdownSeconds)

            // Start the exact same episode again from the phone with a new handoff id.
            fixture.sendToTv(ep2, listOf(link()), operationId = "op-relaunch-2", siblings = siblings)
            awaitLaunchCount(fixture, 2L)
            fixture.awaitPhoneView(5_000L) { it.visible && it.active && it.playing }
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertNotNull("relaunched same episode counts down again", fixture.episodeUi.countdownSeconds)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancel_then_seek_back_over_30s_rearms_prefetch_and_countdown_in_same_player() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            val siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2))
            fixture.sendAndAwaitPlaying(ep2, listOf(link()), operationId = "op-seek-rearm", siblings = siblings)
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            fixture.sendPhoneEpisode(com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.cancel)
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds == null }
            // Seek back 90s (>30s) in the same player; prefetch + countdown re-arm.
            fixture.sendPhoneAction(PlayerAction.seekTo, 120_000L)
            fixture.awaitPhoneView(5_000L) { it.positionMs in 115_000L..125_000L }
            advancePlayback(fixture, 105_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertEquals("same TV player", 1L, fixture.tvLaunchNavigations)
            assertNotNull(fixture.episodeUi.countdownSeconds)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun failure_text_then_replay_over_30s_rearms_prefetch_and_countdown() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            var providerReady = false
            fixture.cwHasExtension = { apiName -> apiName == response.apiName }
            fixture.cwLoadResponse = { _, _ -> if (providerReady) response else null }
            fixture.cwResolvePlayback = { _, _ -> CwResolvedPlayback(listOf(link()), emptyList()) }
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            val siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2))
            fixture.sendAndAwaitPlaying(ep2, listOf(link()), operationId = "op-fail-replay", siblings = siblings)
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) {
                it.episodeNotice == com.lagradost.cloudstream3.tvlink.player.EPISODE_UNREACHABLE_TEXT
            }
            assertNull(fixture.episodeUi.countdownSeconds)

            providerReady = true
            // Replay/seek back >30s in the same player.
            fixture.sendPhoneAction(PlayerAction.seekTo, 60_000L)
            fixture.awaitPhoneView(5_000L) { it.positionMs in 55_000L..65_000L }
            advancePlayback(fixture, 160_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertNull(fixture.phoneView.episodeNotice)
            assertNotNull(fixture.episodeUi.countdownSeconds)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun local_player_open_keeps_tv_link_prefetch_and_countdown_working() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            val siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2))
            fixture.sendAndAwaitPlaying(ep2, listOf(link()), operationId = "op-local-player", siblings = siblings)
            val token = requireNotNull(fixture.phoneTarget).sessionToken

            fixture.setLocalPlayerOpen(true)
            assertTrue(TvLinkLocalPlayer.open.value)
            // TV Link session/commands still work while the local player owns media keys.
            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
            fixture.sendPhoneAction(PlayerAction.play)
            fixture.awaitPhoneView(5_000L) { it.playing && it.active }

            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.signalTvEnded()
            fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
            assertNotNull("TV countdown keeps running with local player open", fixture.episodeUi.countdownSeconds)
            assertEquals("same TV link session", token, fixture.phoneTarget?.sessionToken)

            val localMode = com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenMediaPolicy.mode(
                localPlayerOpen = true,
                localMusicActive = false,
                castActive = false,
            )
            assertFalse(localMode.sessionActive)
            assertFalse(localMode.remoteVolume)
            assertFalse(localMode.mediaCardVisible)

            fixture.setLocalPlayerOpen(false)
            assertFalse(TvLinkLocalPlayer.open.value)
            val tvMode = com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenMediaPolicy.mode(
                localPlayerOpen = false,
                localMusicActive = false,
                castActive = false,
            )
            assertTrue(tvMode.sessionActive)
            assertTrue(tvMode.remoteVolume)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun staged_episode_plays_when_phone_process_is_gone() = runBlocking<Unit> {
        val response = cwSeriesResponse()
        val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
        try {
            installFakeCwProvider(fixture, response)
            fixture.seedHeader(
                headerId = response.getId(),
                url = response.url,
                name = response.name,
                type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
            )
            fixture.start()
            val ep2 = cwEpisode(response, 1, 2, index = 1)
            fixture.sendAndAwaitPlaying(
                episode = ep2,
                links = listOf(link()),
                operationId = "op-phone-gone",
                siblings = listOf(cwEpisode(response, 1, 1, index = 0), cwEpisode(response, 1, 3, index = 2)),
            )
            advancePlayback(fixture, 210_000L, stepMs = 15_000L)
            awaitStaged(fixture)
            fixture.stopPhoneProcess()
            assertTrue(fixture.phoneRuntime.targets.value.isEmpty())
            fixture.signalTvEnded()
            advancePlayback(fixture, 10_500L, stepMs = 1_000L)
            awaitLaunchCount(fixture, 2L)
            val tv = requireNotNull(fixture.tvPlayer)
            assertTrue("staged episode plays on TV with phone gone", tv.playing)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun episode_swap_preserves_metadata_in_both_orders() = runBlocking<Unit> {
        for (order in TvPlayerSwapOrder.entries) {
            val response = cwSeriesResponse()
            val fixture = TvLinkSimulationFixture(folder.newFolder(), tvPlayerDurationMs = 300_000L)
            try {
                fixture.tvSwapOrder = order
                installFakeCwProvider(fixture, response)
                fixture.seedHeader(
                    headerId = response.getId(),
                    url = response.url,
                    name = response.name,
                    type = com.lagradost.cloudstream3.lanlink.wire.WireMediaType.TvSeries,
                )
                fixture.start()
                val ep1 = cwEpisode(response, 1, 1, index = 0)
                val ep2 = cwEpisode(response, 1, 2, index = 1)
                val ep3 = cwEpisode(response, 1, 3, index = 2)
                val ep4 = cwEpisode(response, 1, 4, index = 3)
                fixture.sendAndAwaitPlaying(
                    episode = ep1,
                    links = listOf(link()),
                    operationId = "op-swap-$order",
                    siblings = listOf(ep2),
                )
                fixture.awaitPhoneView(5_000L) { it.hasNext && it.nextTitle == "S1:E2" }
                advancePlayback(fixture, 210_000L, stepMs = 15_000L)
                awaitStaged(fixture)
                fixture.signalTvEnded()
                fixture.awaitPhoneView(5_000L) { it.countdownSeconds != null }
                advancePlayback(fixture, 10_500L, stepMs = 1_000L)
                awaitLaunchCount(fixture, 2L)
                fixture.awaitPhoneView(5_000L) {
                    it.episodeLabel == "S1 E2" && it.hasPrev && it.hasNext && it.nextTitle == "S1:E3"
                }

                // A fresh phone send over the running player must also keep its handoff metadata.
                fixture.sendAndAwaitPlaying(
                    episode = ep3,
                    links = listOf(link()),
                    operationId = "op-over-$order",
                    siblings = listOf(ep2, ep4),
                )
                awaitLaunchCount(fixture, 3L)
                fixture.awaitPhoneView(5_000L) {
                    it.episodeLabel == "S1 E3" && it.hasPrev && it.hasNext && it.nextTitle == "S1:E4"
                }
                assertEquals(0, fixture.tvLaunchNavigations - 3L)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun receiver_main_thread_socket_write_failure_closes_session_cleanly_and_reconnects() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-tv-fatal")
            val oldToken = requireNotNull(fixture.phoneTarget).sessionToken
            val session = requireNotNull(fixture.tvSession)
            assertTrue(session.isLive())
            // Pre-encryption encode/validation errors stay non-fatal.
            assertFalse(session.sendStatus(com.lagradost.cloudstream3.lanlink.wire.HandoffStatus("id", com.lagradost.cloudstream3.lanlink.wire.HandoffState.REJECTED, null)))
            assertTrue("encode error must not close session", session.isLive())
            // A throwable from the socket write (designated main thread) must close at once.
            assertFalse(session.sendKeepAlive())
            assertFalse("fatal socket write closed the session", session.isLive())
            val deadline = System.nanoTime() + 8_000_000_000L
            while (fixture.phoneTarget?.sessionToken == oldToken && System.nanoTime() < deadline) {
                fixture.pumpMainQueue()
                delay(20)
            }
            assertNotEquals("phone reconnects with a fresh session", oldToken, fixture.phoneTarget?.sessionToken)
            fixture.awaitPhoneView(5_000L) { it.visible && it.active && it.playing }
            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun phone_main_thread_socket_write_failure_ends_session_cleanly_and_reconnects() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-phone-fatal")
            val oldToken = requireNotNull(fixture.phoneTarget).sessionToken
            val oldTvSession = requireNotNull(fixture.tvSession)
            assertFalse("fatal phone write fails", fixture.sendPhoneCommandOnDesignatedMain())
            val deadline = System.nanoTime() + 8_000_000_000L
            while ((fixture.phoneTarget?.sessionToken == oldToken ||
                    fixture.tvSession === oldTvSession ||
                    fixture.tvSession?.isLive() != true) && System.nanoTime() < deadline
            ) {
                fixture.pumpMainQueue()
                delay(20)
            }
            assertNotEquals("phone session replaced after fatal write", oldToken, fixture.phoneTarget?.sessionToken)
            assertTrue("TV accepted fresh live session", fixture.tvSession?.isLive() == true && fixture.tvSession !== oldTvSession)
            fixture.awaitPhoneView(5_000L) { it.visible && it.active && it.playing }
            fixture.sendPhoneAction(PlayerAction.pause)
            fixture.awaitPhoneView(5_000L) { !it.playing && it.active }
        } finally {
            fixture.close()
        }
    }

}

private fun com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView.capabilitiesOrEmpty(): Set<String> =
    buildSet {
        if (canPlayPause) add("playPause")
        if (canSeek) add("seek")
        if (sourceOptions.isNotEmpty() || subtitleOptions.isNotEmpty()) add("selectOptions")
    }
