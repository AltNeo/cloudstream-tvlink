package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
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
            keepUntilMs = { 0L },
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
            val lock = Lock(fixture).also { lockRef = it }
            val token = requireNotNull(fixture.phoneTarget).sessionToken
            lock.controller.onFinding("Living Room TV") // tap on "Play on <TV>"; upstream starts resolving links
            until(what = "service+hold at the tap") { lock.starts.get() == 1 && lock.holding }
            fixture.setPhoneForeground(false) // locked at once
            advancePlayback(fixture, 25_000L) // provider search
            assertEquals("link stays up during the search", token, fixture.phoneTarget?.sessionToken)
            assertTrue(lock.controller.model.value.finding)
            assertEquals(0, lock.stops.get())

            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-find") // links arrived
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
    fun send_then_lock_at_once_keeps_session_and_ends_in_a_controllable_player() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        var lockRef: Lock? = null
        try {
            fixture.start()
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
}

private fun com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView.capabilitiesOrEmpty(): Set<String> =
    buildSet {
        if (canPlayPause) add("playPause")
        if (canSeek) add("seek")
        if (sourceOptions.isNotEmpty() || subtitleOptions.isNotEmpty()) add("selectOptions")
    }
