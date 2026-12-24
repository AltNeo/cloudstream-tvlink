package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.tvlink.handoff.HandoffText
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkPlayChoiceTest {
    @Suppress("DEPRECATION")
    private fun link() = ExtractorLink(
        source = "PlaceholderProvider", name = "Direct", url = "https://media.example/video.mp4",
        referer = "https://media.example/watch", quality = 720, headers = mapOf("X-Test" to "secret"),
        extractorData = null, type = ExtractorLinkType.VIDEO, audioTracks = emptyList(),
    )

    private fun episode() = ResultEpisode(
        headerName = "Placeholder Show", name = "Placeholder Episode", poster = null, episode = 1,
        seasonIndex = 0, season = 1, data = "placeholder", apiName = "PlaceholderProvider",
        id = 6001, index = 0, position = 0L, duration = 0L, score = null, description = null,
        isFiller = null, tvType = TvType.Movie, parentId = 2001, videoWatchState = VideoWatchState.None,
    )

    private fun result() = LinkLoadingResult(listOf(link()), emptyList(), HashMap())

    private fun target(id: String, name: String = "Living Room TV", ready: Boolean = true, grant: Boolean = true) =
        TvTarget(id, name, ready = ready, playGranted = grant, paired = true)

    private fun coordinator(
        targets: () -> List<TvTarget>,
        canLaunch: () -> Boolean = { true },
        sent: MutableList<Pair<String, SendToTvRequest>> = mutableListOf(),
        dispatched: MutableList<Int> = mutableListOf(),
        logs: MutableList<String> = mutableListOf(),
        exitLogs: MutableList<String> = mutableListOf(),
        sendResult: (String, SendToTvRequest) -> Boolean = { peer, req -> sent += peer to req; true },
        phoneAction: () -> Int = { 42 },
    ) = TvLinkPlayChoiceCoordinator(
        launcherAvailable = canLaunch,
        connectedTargets = targets,
        sendToPeer = sendResult,
        phoneAction = phoneAction,
        log = { op, e -> logs += "$op:${e.javaClass.simpleName}" },
        exitLog = { reason, paired, ready, granted ->
            exitLogs += tvLinkPlayChoiceExitLog(reason, paired, ready, granted)
        },
    ).let { it to Triple(sent, dispatched, logs) }

    private fun assertEntryGateMatrix() {
        val connected = listOf(target("peer-a"))
        val notConnected = listOf(target("peer-b", ready = false), target("peer-c", grant = false))
        assertTrue(tvLinkPlayChoiceHasTarget(tvRole = false) { connected })
        assertFalse(tvLinkPlayChoiceHasTarget(tvRole = false) { notConnected })
        assertFalse("TV role must never prompt", tvLinkPlayChoiceHasTarget(tvRole = true) { connected })
        assertFalse(
            "target lookup exception must fall back without throwing",
            tvLinkPlayChoiceHasTarget(tvRole = false) { throw IllegalStateException("secret-peer-id") },
        )
    }

    private fun resultSource(name: String): String =
        File("src/main/java/com/lagradost/cloudstream3/ui/result", name).readText()

    @Test
    fun no_connected_tv_and_tv_role_are_synchronous_false_without_chooser_or_fallback() {
        val targets = listOf(target("p-off", ready = false), target("p-nogrant", grant = false))
        for (canLaunch in listOf(false, true)) {
            val (c, out) = coordinator(targets = { targets }, canLaunch = { canLaunch })
            var shown = false
            val intercepted = c.intercept(episode(), { out.second += it }, { _, _ -> error("must not resolve") }) { _, _ -> shown = true }
            assertFalse(intercepted)
            assertFalse(shown)
            assertTrue(out.first.isEmpty())
            assertTrue(out.second.isEmpty())
        }
    }

    @Test
    fun tv_outcome_binds_immutable_peer_and_feeds_actor_request_once() {
        val targets = listOf(target("peer-a", "Living Room TV"), target("peer-b", "Bedroom TV"))
        val (c, out) = coordinator(targets = { targets }, phoneAction = { 7 })
        val callbacks = mutableListOf<(TvLinkPlayOutcome) -> Unit>()
        val resolvedPeers = mutableListOf<String>()
        val intercepted = c.intercept(
            episode(),
            { out.second += it },
            { peer, done ->
                resolvedPeers += peer
                done(peer, result())
            },
        ) { rows, finish ->
            assertEquals(targets, rows)
            callbacks += finish
        }
        assertTrue(intercepted)
        assertEquals(1, callbacks.size)
        // TV(peer-b) captured per click; duplicate/late callback ignored.
        callbacks.single()(TvLinkPlayOutcome.Tv("peer-b", "Bedroom TV"))
        callbacks.single()(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV"))
        assertEquals(listOf("peer-b"), resolvedPeers)
        assertEquals(listOf("peer-b"), out.first.map { it.first })
        val request = out.first.single().second
        assertEquals(1, request.links.size)
        assertEquals("placeholder", request.episode.data)
        assertTrue(request.operationId.isNotBlank())
        assertTrue("TV outcome never dispatches phone default", out.second.isEmpty())
    }

    @Test
    fun phone_dispatches_existing_default_action_and_cancelled_does_nothing() {
        val targets = listOf(target("peer-a"))
        val phone = coordinator(targets = { targets }, phoneAction = { 123 })
        var finish: ((TvLinkPlayOutcome) -> Unit)? = null
        assertTrue(phone.first.intercept(episode(), { phone.second.second += it }, { _, _ -> error("no resolve") }) { _, cb -> finish = cb })
        finish!!(TvLinkPlayOutcome.Phone)
        assertEquals(listOf(123), phone.second.second)
        assertTrue(phone.second.first.isEmpty())

        val cancel = coordinator(targets = { targets })
        var cancelFinish: ((TvLinkPlayOutcome) -> Unit)? = null
        assertTrue(cancel.first.intercept(episode(), { cancel.second.second += it }, { _, _ -> error("no resolve") }) { _, cb -> cancelFinish = cb })
        cancelFinish!!(TvLinkPlayOutcome.Cancelled)
        assertTrue(cancel.second.second.isEmpty())
        assertTrue(cancel.second.first.isEmpty())
    }

    @Test
    fun chooser_exception_and_resolve_exception_log_safe_op_class_and_fallback_upstream() {
        val targets = listOf(target("peer-a"))
        val showFail = coordinator(targets = { targets })
        val intercepted = showFail.first.intercept(
            episode(), { showFail.second.second += it }, { _, _ -> },
        ) { _, _ -> throw IllegalStateException("secret https://media.example/video.mp4") }
        assertFalse("show exception lets upstream default path run", intercepted)
        assertEquals(listOf("play-choice-show:IllegalStateException"), showFail.second.third)
        assertTrue(showFail.second.third.none { it.contains("secret") || it.contains("media.example") })
        assertTrue(showFail.second.second.isEmpty())

        val resolveFail = coordinator(targets = { targets }, phoneAction = { 11 })
        var finish: ((TvLinkPlayOutcome) -> Unit)? = null
        assertTrue(resolveFail.first.intercept(episode(), { resolveFail.second.second += it }, { _, _ ->
            throw IllegalStateException("secret token")
        }) { _, cb -> finish = cb })
        finish!!(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV"))
        assertEquals(listOf(11), resolveFail.second.second)
        assertEquals(listOf("play-choice-resolve:IllegalStateException"), resolveFail.second.third)
        assertTrue(resolveFail.second.third.none { it.contains("secret") || it.contains("token") })
    }

    @Test
    fun concurrent_clicks_cannot_consume_another_clicks_peer() {
        val targets = listOf(target("peer-a"), target("peer-b"))
        val sent = mutableListOf<Pair<String, SendToTvRequest>>()
        val pending = LinkedHashMap<String, (String, LinkLoadingResult) -> Unit>()
        val c = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { true },
            connectedTargets = { targets },
            sendToPeer = { peer, req -> sent += peer to req; true },
            phoneAction = { 1 },
            log = { _, _ -> },
        )
        val finishA = mutableListOf<(TvLinkPlayOutcome) -> Unit>()
        val finishB = mutableListOf<(TvLinkPlayOutcome) -> Unit>()
        val resolve: (String, (String, LinkLoadingResult) -> Unit) -> Unit = { peer, done ->
            pending[peer] = done
        }
        assertTrue(c.intercept(episode(), {}, resolve) { _, cb -> finishA += cb })
        assertTrue(c.intercept(episode(), {}, resolve) { _, cb -> finishB += cb })
        // Complete click B first, then click A; each retains its exact selected peer.
        finishB.single()(TvLinkPlayOutcome.Tv("peer-b", "Bedroom TV"))
        finishA.single()(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV"))
        pending["peer-b"]!!("peer-b", result())
        pending["peer-a"]!!("peer-a", result())
        assertEquals(listOf("peer-b", "peer-a"), sent.map { it.first })
        assertTrue(sent[0].second.operationId != sent[1].second.operationId)
        assertEquals(setOf("peer-a", "peer-b"), pending.keys)
    }

    @Test
    fun choice_callback_then_show_throw_returns_completed_true_without_double_action() {
        val targets = listOf(target("peer-a"))
        // Phone choice then show throws: already handled => intercept true, no second dispatch.
        val phone = coordinator(targets = { targets }, phoneAction = { 77 })
        var phoneShown = false
        val phoneIntercepted = phone.first.intercept(
            episode(), { phone.second.second += it }, { _, _ -> error("no resolve") },
        ) { _, finish ->
            phoneShown = true
            finish(TvLinkPlayOutcome.Phone)
            throw IllegalStateException("secret after phone choice")
        }
        assertTrue("completed chooser outcome must not run upstream path again", phoneIntercepted)
        assertTrue(phoneShown)
        assertEquals(listOf(77), phone.second.second)
        assertEquals(listOf("play-choice-show:IllegalStateException"), phone.second.third)
        assertTrue(phone.second.third.none { it.contains("secret") })

        // Cancelled then show throws: still handled, no fallback.
        val cancelled = coordinator(targets = { targets }, phoneAction = { 99 })
        val cancelIntercepted = cancelled.first.intercept(
            episode(), { cancelled.second.second += it }, { _, _ -> error("no resolve") },
        ) { _, finish ->
            finish(TvLinkPlayOutcome.Cancelled)
            throw IllegalStateException("after cancel")
        }
        assertTrue(cancelIntercepted)
        assertTrue(cancelled.second.first.isEmpty())
        assertTrue(cancelled.second.second.isEmpty())

        // TV then show throws: one TV send, never phone fallback/upstream duplicate.
        val tv = coordinator(targets = { targets }, phoneAction = { 55 })
        val tvIntercepted = tv.first.intercept(
            episode(), { tv.second.second += it },
            { peer, done -> done(peer, result()) },
        ) { _, finish ->
            finish(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV"))
            throw IllegalStateException("after tv choice")
        }
        assertTrue(tvIntercepted)
        assertEquals(1, tv.second.first.size)
        assertEquals("peer-a", tv.second.first.single().first)
        assertTrue(tv.second.second.isEmpty())
        assertEquals(listOf("play-choice-show:IllegalStateException"), tv.second.third)
    }

    @Test
    fun duplicate_resolve_callback_sends_only_one_tv_request() {
        val targets = listOf(target("peer-a"))
        val (c, out) = coordinator(targets = { targets }, phoneAction = { 3 })
        val intercepted = c.intercept(
            episode(), { out.second += it },
            { peer, done ->
                done(peer, result())
                done(peer, result())
                done(peer, result())
            },
        ) { _, finish -> finish(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV")) }
        assertTrue(intercepted)
        assertEquals(1, out.first.size)
        assertEquals("peer-a", out.first.single().first)
        assertTrue(out.second.isEmpty())
        assertTrue(out.third.isEmpty())
    }

    @Test
    fun resolve_callback_then_throw_keeps_tv_and_never_falls_back_phone() {
        val targets = listOf(target("peer-a"))
        val (c, out) = coordinator(targets = { targets }, phoneAction = { 8 })
        val intercepted = c.intercept(
            episode(), { out.second += it },
            { peer, done ->
                done(peer, result())
                throw IllegalStateException("secret after resolve callback")
            },
        ) { _, finish -> finish(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV")) }
        assertTrue(intercepted)
        assertEquals(1, out.first.size)
        assertEquals("peer-a", out.first.single().first)
        assertTrue("TV callback already settled; no phone fallback", out.second.isEmpty())
        assertEquals(listOf("play-choice-resolve:IllegalStateException"), out.third)
        assertTrue(out.third.none { it.contains("secret") })
    }

    @Test
    fun resolve_throw_before_callback_falls_back_once_and_late_callback_is_ignored() {
        val targets = listOf(target("peer-a"))
        val (c, out) = coordinator(targets = { targets }, phoneAction = { 21 })
        var lateDone: ((String, LinkLoadingResult) -> Unit)? = null
        val intercepted = c.intercept(
            episode(), { out.second += it },
            { _, done ->
                lateDone = done
                throw IllegalStateException("secret before callback")
            },
        ) { _, finish -> finish(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV")) }
        assertTrue(intercepted)
        assertTrue(out.first.isEmpty())
        assertEquals(listOf(21), out.second)
        assertEquals(listOf("play-choice-resolve:IllegalStateException"), out.third)
        assertTrue(out.third.none { it.contains("secret") })
        // Late callback after fallback is dropped once; no TV send appears.
        lateDone!!("peer-a", result())
        lateDone!!("peer-a", result())
        assertTrue(out.first.isEmpty())
        assertEquals(listOf(21), out.second)
    }

    @Test
    fun chooser_labels_are_sanitized_and_bounded_with_phone_row_last() {
        val raw = "Living\nRoom\u202ETV " + "x".repeat(200)
        val labels = tvLinkPlayChoiceLabels(listOf(target("peer-a", raw)))
        assertEquals(2, labels.size)
        assertEquals("Play on this phone", labels.last())
        assertTrue(labels.first().startsWith("Play on "))
        assertFalse(labels.first().contains("\n"))
        assertFalse(labels.first().contains("\u202E"))
        assertEquals("Play on ".length + 64, labels.first().length)
        assertEquals(HandoffText.safeTvName(raw), HandoffText.safeTvName(raw))
    }

    @Test
    fun safe_exit_logs_have_fixed_reason_and_counts_only() {
        val noConnected = listOf(
            TvTarget("peer-secret", "Living Room TV", ready = false, playGranted = false, paired = true),
            TvTarget("peer-other", "Bedroom TV", ready = true, playGranted = false, paired = true),
            TvTarget("peer-third", "Kitchen TV", ready = false, playGranted = true, paired = false),
        )
        val exitLogs = mutableListOf<String>()
        val noTarget = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { true },
            connectedTargets = { noConnected },
            sendToPeer = { _, _ -> error("no send") },
            phoneAction = { error("no fallback") },
            log = { _, _ -> error("no error expected") },
            exitLog = { reason, paired, ready, granted ->
                exitLogs += tvLinkPlayChoiceExitLog(reason, paired, ready, granted)
            },
        )
        assertFalse(noTarget.intercept(episode(), {}, { _, _ -> error("no resolve") }) { _, _ -> error("no show") })
        assertEquals(
            listOf("playchoice step=exit reason=no-connected-target paired=2 ready=1 granted=1"),
            exitLogs,
        )
        assertTrue(exitLogs.none { it.contains("peer-") || it.contains("Living") || it.contains("Bedroom") })

        val connected = listOf(
            target("peer-secret", "Living Room TV"),
            target("peer-other", "Bedroom TV", grant = false),
        )
        val launcherLogs = mutableListOf<String>()
        val noLauncher = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { false },
            connectedTargets = { connected },
            sendToPeer = { _, _ -> error("no send") },
            phoneAction = { error("no fallback") },
            log = { _, _ -> error("no error expected") },
            exitLog = { reason, paired, ready, granted ->
                launcherLogs += tvLinkPlayChoiceExitLog(reason, paired, ready, granted)
            },
        )
        assertFalse(noLauncher.intercept(episode(), {}, { _, _ -> error("no resolve") }) { _, _ -> error("no show") })
        assertEquals(
            listOf("playchoice step=exit reason=launcher-unavailable paired=2 ready=2 granted=1"),
            launcherLogs,
        )

        val shownLogs = mutableListOf<String>()
        val shown = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { true },
            connectedTargets = { connected },
            sendToPeer = { _, _ -> error("no send") },
            phoneAction = { error("no fallback") },
            log = { _, _ -> error("no error expected") },
            exitLog = { reason, paired, ready, granted ->
                shownLogs += tvLinkPlayChoiceExitLog(reason, paired, ready, granted)
            },
        )
        assertTrue(shown.intercept(episode(), {}, { _, _ -> error("no resolve") }) { _, _ -> })
        assertEquals(
            listOf("playchoice step=exit reason=shown paired=2 ready=2 granted=1"),
            shownLogs,
        )

        val errorLogs = mutableListOf<String>()
        val errorExits = mutableListOf<String>()
        val targetsError = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { true },
            connectedTargets = { throw IllegalStateException("secret https://media.example/video.mp4") },
            sendToPeer = { _, _ -> error("no send") },
            phoneAction = { error("no fallback") },
            log = { op, e -> errorLogs += "$op:${e.javaClass.simpleName}" },
            exitLog = { reason, paired, ready, granted ->
                errorExits += tvLinkPlayChoiceExitLog(reason, paired, ready, granted)
            },
        )
        assertFalse(targetsError.intercept(episode(), {}, { _, _ -> error("no resolve") }) { _, _ -> error("no show") })
        assertEquals(listOf("play-choice-targets:IllegalStateException"), errorLogs)
        assertEquals(listOf("playchoice step=exit reason=targets-error paired=0 ready=0 granted=0"), errorExits)
        assertTrue((errorLogs + errorExits).none { it.contains("secret") || it.contains("media.example") })
        assertEquals(
            "playchoice step=exit reason=tv-role paired=2 ready=2 granted=1",
            tvLinkPlayChoiceExitLog("tv-role", connected),
        )
    }

    @Test
    fun fresh_play_default_entry_connected_notconnected_tvrole_exception_contract() {
        assertEntryGateMatrix()
        val connected = listOf(target("peer-a"))
        val exitLogs = mutableListOf<String>()
        val shown = coordinator(targets = { connected }, exitLogs = exitLogs)
        assertTrue(shown.first.intercept(episode(), {}, { _, _ -> error("no resolve") }) { _, _ -> })
        assertEquals(listOf("playchoice step=exit reason=shown paired=1 ready=1 granted=1"), exitLogs)
        val noTargetLogs = mutableListOf<String>()
        val notConnected = coordinator(targets = { listOf(target("peer-a", ready = false)) }, exitLogs = noTargetLogs)
        assertFalse(notConnected.first.intercept(episode(), {}, { _, _ -> error("no resolve") }) { _, _ -> error("no show") })
        assertEquals(
            listOf("playchoice step=exit reason=no-connected-target paired=1 ready=0 granted=1"),
            noTargetLogs,
        )
        val clickDefault = resultSource("ResultViewModel2.kt")
            .substringAfter("ACTION_CLICK_DEFAULT ->")
            .substringBefore("ACTION_SHOW_DESCRIPTION ->")
        assertTrue(clickDefault.contains("TvLinkPlayChoice.intercept(ctx, click.data,"))
    }

    @Test
    fun resume_entry_connected_notconnected_tvrole_exception_contract() {
        assertEntryGateMatrix()
        val phone = resultSource("ResultFragmentPhone.kt")
        val resume = phone.substringAfter("private fun resumeAction(").substringBefore("override fun onPause()")
        assertTrue(phone.contains("import com.lagradost.cloudstream3.tvlink.TvLinkPlayChoice"))
        assertTrue(
            resume.contains("val action = if (TvLinkPlayChoice.hasConnectedTarget()) ACTION_CLICK_DEFAULT else storedData.playerAction"),
        )
        assertTrue(resume.contains("EpisodeClickEvent(\n                action,"))
    }

    @Test
    fun phone_continue_watching_autostart_resume_latest_entry_contract() {
        assertEntryGateMatrix()
        val viewModel = resultSource("ResultViewModel2.kt")
        val autoStart = viewModel.substringAfter("private fun handleAutoStart(").substringBefore("data class LoadResponseFromSearch")
        val latest = autoStart.substringAfter("START_ACTION_RESUME_LATEST").substringBefore("START_ACTION_LOAD_EP")
        assertTrue(
            latest.contains("if (TvLinkPlayChoice.hasConnectedTarget()) ACTION_CLICK_DEFAULT else getPlayerAction(activity)"),
        )
    }

    @Test
    fun autostart_load_ep_entry_contract() {
        assertEntryGateMatrix()
        val viewModel = resultSource("ResultViewModel2.kt")
        val autoStart = viewModel.substringAfter("private fun handleAutoStart(").substringBefore("data class LoadResponseFromSearch")
        val loadEp = autoStart.substringAfter("START_ACTION_LOAD_EP")
        assertTrue(
            loadEp.contains("if (TvLinkPlayChoice.hasConnectedTarget()) ACTION_CLICK_DEFAULT else getPlayerAction(activity)"),
        )
        assertTrue(autoStart.contains("// region TvLink"))
        assertTrue(autoStart.contains("// endregion TvLink"))
        assertFalse(resultSource("ResultFragmentTv.kt").contains("TvLinkPlayChoice"))
    }

    @Test
    fun tap_reports_finding_before_resolve_and_ends_on_phone_fallback_or_cancel() {
        val events = mutableListOf<String>()
        fun coord(sendOk: Boolean) = TvLinkPlayChoiceCoordinator(
            launcherAvailable = { true },
            connectedTargets = { listOf(target("peer-a", "Living Room TV")) },
            sendToPeer = { _, _ -> events += "send"; sendOk },
            phoneAction = { 7 },
            onFinding = { events += "finding:$it" },
            onFindingEnded = { events += "ended" },
        )
        var finish: (TvLinkPlayOutcome) -> Unit = {}
        coord(true).intercept(episode(), { events += "dispatch" }, { _, cb -> events += "resolve"; cb("peer-a", result()) }) { _, f -> finish = f }
        finish(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV"))
        assertEquals(listOf("finding:Living Room TV", "resolve", "send"), events) // the send result ends it

        events.clear()
        coord(false).intercept(episode(), { events += "dispatch" }, { _, cb -> cb("peer-a", result()) }) { _, f -> finish = f }
        finish(TvLinkPlayOutcome.Tv("peer-a", "Living Room TV"))
        assertTrue("phone fallback ends the search", events.contains("ended") && events.contains("dispatch"))

        events.clear()
        coord(true).intercept(episode(), { events += "dispatch" }, { _, _ -> error("no") }) { _, f -> finish = f }
        finish(TvLinkPlayOutcome.Cancelled)
        assertEquals(listOf("ended"), events)
    }
}
