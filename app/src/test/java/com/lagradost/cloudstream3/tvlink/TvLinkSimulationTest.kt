package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.io.File
import kotlinx.coroutines.delay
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

    @Test
    fun phone_in_background_keeps_tv_playing_and_controls_resume_after_foreground() = runBlocking<Unit> {
        val fixture = TvLinkSimulationFixture(folder.newFolder())
        try {
            fixture.start()
            fixture.sendAndAwaitPlaying(episode(), listOf(link()), operationId = "op-bg")
            val oldToken = requireNotNull(fixture.phoneTarget).sessionToken
            val playerGen = fixture.phoneView.playerGen
            advancePlayback(fixture, 10_000L)
            fixture.awaitPhoneView(5_000L) { it.positionMs >= 5_000L }

            fixture.setPhoneForeground(false)
            val deadline = System.nanoTime() + 3_000_000_000L
            while (fixture.phoneRuntime.targets.value.isNotEmpty() && System.nanoTime() < deadline) delay(10)
            assertTrue("backgrounded phone drops current runtime session (1C extends this)", fixture.phoneRuntime.targets.value.isEmpty())
            advancePlayback(fixture, 20_000L)
            assertTrue("TV playback keeps playing while phone is backgrounded", fixture.tvPlayer?.playing == true)

            fixture.setPhoneForeground(true)
            val resumed = fixture.awaitPhoneView(6_000L) {
                it.visible && it.active && it.playing &&
                    it.positionMs >= 25_000L
            }
            assertNotEquals(oldToken, fixture.phoneTarget?.sessionToken)
            assertEquals(playerGen, resumed.playerGen)
            assertTrue(fixture.tvPlayer?.playing == true)
            fixture.sendPhoneAction(PlayerAction.seekTo, 5_000L)
            fixture.awaitPhoneView(5_000L) { it.positionMs in 4_000L..8_000L && it.pendingAction == null }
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
