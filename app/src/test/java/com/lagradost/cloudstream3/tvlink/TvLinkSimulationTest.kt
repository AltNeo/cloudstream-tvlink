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
import kotlinx.coroutines.delay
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
            while (!fixture.episodeStaged && System.nanoTime() < stagedDeadline) delay(10)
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
            while (!fixture.episodeStaged && System.nanoTime() < stagedDeadline) delay(10)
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
}

private fun com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView.capabilitiesOrEmpty(): Set<String> =
    buildSet {
        if (canPlayPause) add("playPause")
        if (canSeek) add("seek")
        if (sourceOptions.isNotEmpty() || subtitleOptions.isNotEmpty()) add("selectOptions")
    }
