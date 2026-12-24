package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.tvlink.handoffCardText
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendToTvActionTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val backend = FakeBackend()
    private val localPlays = mutableListOf<SendToTvRequest>()
    private val controller = SendToTvController(backend, scope) { localPlays += it }
    private val action = SendToTvAction(controller)

    @After
    fun tearDown() = scope.cancel()

    private val tvA = TvTarget("peer-a", "Living Room TV", ready = true, playGranted = true)
    private val tvB = TvTarget("peer-b", "Bedroom TV", ready = true, playGranted = true)

    @Suppress("DEPRECATION")
    private fun link(source: String = "PlaceholderSource") = ExtractorLink(
        source = source, name = "Placeholder Direct", url = "https://media.example/video.mp4",
        referer = "https://media.example/watch", quality = 720, headers = mapOf("X-Test" to "secret-value"),
        extractorData = null, type = ExtractorLinkType.VIDEO, audioTracks = emptyList(),
    )

    private fun episode() = ResultEpisode(
        headerName = "Placeholder Show", name = "Placeholder Episode", poster = null, episode = 1,
        seasonIndex = 0, season = 1, data = "https://media.example/episode/data", apiName = "PlaceholderProvider",
        id = 6001, index = 0, position = 0L, duration = 0L, score = null, description = null, isFiller = null,
        tvType = TvType.Movie, parentId = 2001, videoWatchState = VideoWatchState.None,
        totalEpisodeIndex = null, airDate = null, runTime = null,
    )

    private fun click(links: List<ExtractorLink> = listOf(link())) = runBlocking {
        action.runAction(null, episode(), LinkLoadingResult(links, emptyList(), HashMap()), null)
    }

    @Test
    fun send_to_tv_action_visibility_grants_and_player_flags() {
        assertTrue(action.isPlayer)
        assertFalse(action.oneSource)
        assertFalse(action.shouldShow(null, null)) // no paired TVs
        backend.targets.value = listOf(tvA.copy(ready = false, paired = true))
        assertTrue(action.shouldShow(null, null)) // paired offline still visible
        backend.targets.value = listOf(tvA.copy(ready = true, playGranted = false, paired = true))
        assertTrue(action.shouldShow(null, null)) // paired live without play grant still visible
        assertFalse(controller.hasSendableTarget())
        backend.targets.value = listOf(tvA.copy(ready = false, paired = false))
        assertFalse(action.shouldShow(null, null)) // unpaired hidden
        backend.targets.value = listOf(tvA.copy(ready = false, paired = false), tvB)
        assertTrue(action.shouldShow(null, null))
        assertTrue(action.shouldShowSafe(null, null))
    }

    @Test
    fun single_ready_tv_sends_directly_and_multiple_show_picker() {
        backend.targets.value = listOf(tvA)
        click()
        assertEquals(listOf("peer-a"), backend.sent)
        assertNull(controller.state.value.picker)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        backend.status.value = TvHandoffUpdate(backend.lastOp, TvHandoffStatus.Playing("Living Room TV"))
        assertEquals(TvHandoffStatus.Playing("Living Room TV"), controller.state.value.status)

        backend.sent.clear()
        backend.targets.value = listOf(tvA, tvB)
        click()
        assertTrue(backend.sent.isEmpty())
        assertEquals(listOf("Living Room TV", "Bedroom TV"), controller.state.value.picker!!.rows.map { it.name })
        controller.choose("peer-b")
        assertEquals(listOf("peer-b"), backend.sent)
        assertNull(controller.state.value.picker)
        backend.status.value = TvHandoffUpdate(backend.lastOp, TvHandoffStatus.Playing("Bedroom TV"))
        controller.clear()

        // One ready plus one unavailable: still direct.
        backend.sent.clear()
        backend.targets.value = listOf(tvA, tvB.copy(ready = false, paired = false))
        click()
        assertEquals(listOf("peer-a"), backend.sent)
    }

    @Test
    fun disconnect_recheck_after_resolution_offers_explicit_local_fallback_only() {
        backend.targets.value = listOf(tvA)
        backend.targets.value = listOf(tvA.copy(paired = false)) // unpaired before core begin
        click()
        val status = controller.state.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.DISCONNECTED, status.failure)
        assertTrue(status.canPlayHere)
        assertEquals("TV disconnected \u2014 play here?", HandoffText.reason(status.failure))
        assertTrue(backend.sent.isEmpty())
        assertTrue("no automatic playback", localPlays.isEmpty())
        controller.playHere()
        assertEquals(1, localPlays.size)
        controller.playHere() // already consumed
        assertEquals(1, localPlays.size)
        assertEquals(HandoffUiState(), controller.state.value)
    }

    @Test
    fun all_targets_gone_at_click_time_is_disconnected_with_fallback() {
        backend.targets.value = listOf(tvA)
        controller.hasSendableTarget()
        backend.targets.value = listOf(tvA.copy(ready = false, paired = false))
        click()
        assertTrue((controller.state.value.status as TvHandoffStatus.CantPlay).canPlayHere)
        assertTrue(backend.sent.isEmpty())
    }

    @Test
    fun paired_offline_single_target_shows_connecting_retry_new_op_and_explicit_play_here() {
        backend.targets.value = listOf(tvA.copy(ready = false, paired = true, playGranted = true))
        val gate = CompletableDeferred<Unit>()
        backend.gates += gate
        click()
        val firstOp = requireNotNull(backend.lastOp)
        assertEquals(listOf("peer-a"), backend.sent)
        assertEquals("Living Room TV", controller.state.value.connecting)
        assertEquals(listOf("Connecting to Living Room TV..."), handoffCardText(controller.state.value.status, controller.state.value.connecting)!!.lines)
        // Actor runtime reports connect failure: card keeps held request and Retry.
        backend.status.value = TvHandoffUpdate(
            firstOp,
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.CONNECT_FAILED, "Living Room TV", canPlayHere = true),
        )
        assertTrue(controller.state.value.retryable)
        val card = handoffCardText(controller.state.value.status, controller.state.value.connecting, controller.state.value.retryable)!!
        assertEquals(
            listOf("Can't play on Living Room TV", "Can't reach Living Room TV. Open CloudStream on the TV and try again"),
            card.lines,
        )
        assertTrue(card.canPlayHere)
        // Retry starts a fresh operation id/deadline with the held request, not a recycled op.
        backend.gates += CompletableDeferred()
        controller.retry()
        val retryOp = requireNotNull(backend.lastOp)
        assertTrue(retryOp != firstOp)
        assertEquals(listOf("peer-a", "peer-a"), backend.sent)
        assertEquals("Retry cancels the old exact operation", listOf(firstOp), backend.cancelled)
        assertEquals("Living Room TV", controller.state.value.connecting)
        // Explicit Play here is user-only and consumes once while card is held.
        backend.status.value = TvHandoffUpdate(
            retryOp,
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.CONNECT_FAILED, "Living Room TV", canPlayHere = true),
        )
        assertTrue(controller.state.value.status is TvHandoffStatus.CantPlay)
        assertTrue("no automatic playback", localPlays.isEmpty())
        controller.playHere()
        assertEquals(1, localPlays.size)
        assertEquals(retryOp, localPlays.single().operationId)
        // Explicit Play here consumes the held callback locally and must not cancel the actor request.
        assertEquals(listOf(firstOp), backend.cancelled)
        controller.playHere()
        assertEquals(1, localPlays.size)
        assertFalse(controller.state.value.visible)
    }

    @Test
    fun next_send_cancels_old_exact_operation_and_play_here_does_not() {
        backend.targets.value = listOf(tvA)
        val gateA = CompletableDeferred<Unit>()
        backend.gates += gateA
        click()
        val opA = requireNotNull(backend.lastOp)
        backend.status.value = TvHandoffUpdate(
            opA,
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, canPlayHere = true),
        )
        // Explicit Play here consumes local callback only; backend.cancel must not be called for it.
        controller.playHere()
        assertEquals(1, localPlays.size)
        assertTrue("playHere must not cancel actor operation", backend.cancelled.isEmpty())
        controller.clear()
        assertTrue(backend.cancelled.isEmpty())

        // Next send from a terminal Playing card cancels old operation before starting new one.
        backend.targets.value = listOf(tvA)
        val gateB = CompletableDeferred<Unit>()
        backend.gates += gateB
        click()
        val opB = requireNotNull(backend.lastOp)
        backend.status.value = TvHandoffUpdate(opB, TvHandoffStatus.Playing("Living Room TV"))
        assertEquals(TvHandoffStatus.Playing("Living Room TV"), controller.state.value.status)
        backend.targets.value = listOf(tvA)
        val gateC = CompletableDeferred<Unit>()
        backend.gates += gateC
        click()
        val opC = requireNotNull(backend.lastOp)
        assertTrue(opC != opB)
        assertEquals(listOf(opB), backend.cancelled)
        controller.clear()
        assertEquals(listOf(opB, opC), backend.cancelled)
    }

    @Test
    fun live_no_play_grant_fails_immediately_without_reconnect_loop_or_backend_send() {
        backend.targets.value = listOf(tvA.copy(ready = true, playGranted = false, paired = true))
        click()
        val status = controller.state.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.NOT_READY, status.failure)
        assertTrue(status.canPlayHere)
        assertFalse(controller.state.value.retryable)
        assertTrue("no reconnect/send path", backend.sent.isEmpty())
        assertEquals("Can't play on Living Room TV", HandoffText.headline("Living Room TV"))
        assertEquals("TV isn't ready", HandoffText.reason(HandoffFailure.NOT_READY))
        controller.playHere()
        assertEquals(1, localPlays.size)
    }

    @Test
    fun multi_paired_picker_includes_offline_and_no_grant_rows_with_readiness() {
        val offline = tvB.copy(ready = false, paired = true, playGranted = true)
        val noGrant = TvTarget("peer-c", "Kitchen TV", ready = true, playGranted = false, paired = true)
        backend.targets.value = listOf(tvA, offline, noGrant)
        click()
        val rows = controller.state.value.picker!!.rows
        assertEquals(listOf("Living Room TV: Connected", "Bedroom TV: Not connected", "Kitchen TV: No play permission"), rows.map(::tvTargetLabel))
        assertTrue(rows.all { it.paired })
        // Selecting no-permission row fails immediately; no backend send.
        controller.choose("peer-c")
        assertEquals(HandoffFailure.NOT_READY, (controller.state.value.status as TvHandoffStatus.CantPlay).failure)
        assertTrue(backend.sent.isEmpty())
    }

    @Test
    fun no_links_clear_and_backend_status_flow_through_without_logging_secrets() {
        backend.targets.value = listOf(tvA)
        click(emptyList())
        assertEquals(HandoffFailure.NO_LINKS, (controller.state.value.status as TvHandoffStatus.CantPlay).failure)
        assertFalse((controller.state.value.status as TvHandoffStatus.CantPlay).canPlayHere)
        controller.clear()
        assertFalse(controller.state.value.visible)

        click()
        backend.status.value = TvHandoffUpdate(backend.lastOp, TvHandoffStatus.Playing("Living Room TV"))
        assertEquals(TvHandoffStatus.Playing("Living Room TV"), controller.state.value.status)
        assertTrue(localPlays.isEmpty()) // success never opens the phone player
        controller.clear()
        assertFalse(controller.state.value.visible)

        val request = SendToTvRequest(episode(), listOf(link()), emptyList())
        assertFalse(request.toString().contains("media.example"))
        assertFalse(request.toString().contains("secret-value"))
    }

    @Test
    fun send_failure_never_leaks_exception_text() {
        backend.targets.value = listOf(tvA)
        backend.failWith = IllegalStateException("https://media.example/video.mp4 secret-value")
        click()
        val status = controller.state.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.NOT_READY, status.failure)
        assertFalse(status.toString().contains("media.example"))
    }

    @Test
    fun partial_drop_report_uses_source_names_counts_only_without_note_copy() {
        val drops = HandoffText.dropsOf(
            mapOf(
                "SourceB" to WireMapperDropCounts.of(
                    HandoffDropRule.URL_LOCAL to 1,
                    HandoffDropRule.URL_INVALID to 1,
                ),
                "SourceA" to WireMapperDropCounts.of(HandoffDropRule.DRM to 2, HandoffDropRule.TORRENT to 1),
                "Healthy" to WireMapperDropCounts(),
            ),
        )
        assertEquals(listOf(DroppedSource("SourceA", 3), DroppedSource("SourceB", 2)), drops)
        assertTrue(HandoffText.dropsOf(emptyMap()).isEmpty())
        assertTrue(HandoffText.dropsOf(mapOf("SourceA" to WireMapperDropCounts())).isEmpty())
        val unsafeDrops = HandoffText.dropsOf(
            mapOf("Src\u202E" to WireMapperDropCounts.of(HandoffDropRule.DRM to 1)),
        )
        assertEquals(listOf(DroppedSource("Src\u202E", 1)), unsafeDrops)
        assertFalse(unsafeDrops.toString().contains("http"))
    }

    @Test
    fun backend_disconnect_after_actual_send_offers_play_here_once_with_the_same_request() {
        backend.targets.value = listOf(tvA)
        backend.gates += CompletableDeferred()
        click()
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        val op = backend.lastOp
        backend.status.value = TvHandoffUpdate(
            op, TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, canPlayHere = true),
        )
        val status = controller.state.value.status as TvHandoffStatus.CantPlay
        assertTrue(status.canPlayHere)
        assertTrue("no automatic playback", localPlays.isEmpty())
        controller.playHere()
        assertEquals(1, localPlays.size)
        assertEquals(op, localPlays[0].operationId)
        assertEquals(1, localPlays[0].links.size)
        controller.playHere()
        assertEquals(1, localPlays.size)
        assertFalse(controller.state.value.visible)
    }

    @Test
    fun backend_terminal_failure_without_fallback_drops_request_and_play_here_is_dead() {
        backend.targets.value = listOf(tvA)
        click()
        backend.status.value = TvHandoffUpdate(
            backend.lastOp, TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
        )
        controller.playHere()
        assertTrue(localPlays.isEmpty())
        assertEquals(HandoffFailure.BUSY, (controller.state.value.status as TvHandoffStatus.CantPlay).failure)
    }

    @Test
    fun clear_during_suspended_send_ignores_late_exception_and_status_and_cancellation() {
        backend.targets.value = listOf(tvA)
        val gate = CompletableDeferred<Unit>()
        backend.gates += gate
        backend.ignoreCancel = true
        click()
        val op = backend.lastOp
        controller.clear()
        assertFalse(controller.state.value.visible)
        gate.completeExceptionally(IllegalStateException("https://media.example/video.mp4"))
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.Playing("Living Room TV"))
        assertFalse("dismissed card must stay dismissed", controller.state.value.visible)
        assertTrue(localPlays.isEmpty())
    }

    @Test
    fun cancelled_send_never_becomes_cant_play() {
        backend.targets.value = listOf(tvA)
        backend.gates += CompletableDeferred()
        click()
        controller.clear()
        assertFalse(controller.state.value.visible)
        assertEquals(TvHandoffStatus.Idle, controller.state.value.status)
    }

    @Test
    fun second_send_during_active_op_is_rejected_without_hiding_first() {
        backend.targets.value = listOf(tvA)
        val gateA = CompletableDeferred<Unit>()
        backend.gates += gateA
        click()
        val opA = requireNotNull(backend.lastOp)
        assertEquals(listOf("peer-a"), backend.sent)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)

        // Second tap while active is rejected; first send job/state are not invalidated/hidden.
        click()
        assertEquals(listOf("peer-a"), backend.sent)
        assertEquals(opA, backend.lastOp)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        assertEquals("Already sending to TV", controller.state.value.notice)
        assertEquals("Already sending to TV", HandoffText.ALREADY_SENDING)

        // A busy status for the rejected second attempt cannot replace the first card.
        backend.status.value = TvHandoffUpdate(
            "second-op",
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
        )
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        assertTrue(controller.state.value.visible)

        gateA.complete(Unit)
        backend.status.value = TvHandoffUpdate(opA, TvHandoffStatus.Playing("Living Room TV"))
        assertEquals(TvHandoffStatus.Playing("Living Room TV"), controller.state.value.status)

        // Once the first op is terminal, a fresh explicit send is accepted.
        controller.clear()
        backend.gates += CompletableDeferred()
        click()
        val opB = requireNotNull(backend.lastOp)
        assertTrue(opB != opA)
        assertEquals(listOf("peer-a", "peer-a"), backend.sent)
    }

    @Test
    fun target_disappearing_while_picker_open_offers_fallback_once() {
        backend.targets.value = listOf(tvA, tvB)
        click()
        assertNotNull(controller.state.value.picker)
        backend.targets.value = listOf(tvA.copy(ready = false, paired = false), tvB.copy(ready = false, paired = false))
        controller.choose("peer-a")
        val status = controller.state.value.status as TvHandoffStatus.CantPlay
        assertEquals(HandoffFailure.DISCONNECTED, status.failure)
        assertNull(controller.state.value.picker)
        controller.playHere()
        controller.playHere()
        assertEquals(1, localPlays.size)
    }

    @Test
    fun repeated_uncorrelated_and_post_terminal_statuses_are_ignored() {
        backend.targets.value = listOf(tvA)
        backend.gates += CompletableDeferred()
        click()
        val op = backend.lastOp
        backend.status.value = TvHandoffUpdate(null, TvHandoffStatus.Playing("Living Room TV"))
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        backend.status.value = TvHandoffUpdate("other-op", TvHandoffStatus.Playing("Living Room TV"))
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.Playing("Living Room TV"))
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.Sending("Living Room TV")) // out of order
        assertEquals(TvHandoffStatus.Playing("Living Room TV"), controller.state.value.status)
        controller.clear()
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.Playing("Living Room TV, again"))
        assertFalse(controller.state.value.visible)
    }

    @Test
    fun controller_clear_cancels_exact_active_operation_and_stale_cancel_cannot_touch_next() {
        backend.targets.value = listOf(tvA)
        val gateA = CompletableDeferred<Unit>()
        backend.gates += gateA
        click()
        val opA = requireNotNull(backend.lastOp)
        assertTrue(backend.cancelled.isEmpty())
        controller.clear()
        assertEquals(listOf(opA), backend.cancelled)
        assertFalse(controller.state.value.visible)

        backend.targets.value = listOf(tvA)
        val gateB = CompletableDeferred<Unit>()
        backend.gates += gateB
        click()
        val opB = requireNotNull(backend.lastOp)
        assertTrue(opB != opA)
        assertEquals(listOf(opA), backend.cancelled)
        // Actor ignores a stale old-id cancel; controller projection stays on the new op.
        backend.cancel(opA)
        backend.status.value = TvHandoffUpdate(opB, TvHandoffStatus.Sending("Living Room TV"))
        assertTrue(controller.state.value.visible)
        assertEquals(TvHandoffStatus.Sending("Living Room TV"), controller.state.value.status)
        controller.clear()
        assertEquals(listOf(opA, opB), backend.cancelled)
    }

    private class FakeBackend : TvLinkHandoffBackend {
        override val targets = MutableStateFlow<List<TvTarget>>(emptyList())
        override val status = MutableStateFlow(TvHandoffUpdate(null, TvHandoffStatus.Idle))
        var sendable = true
        var failWith: Throwable? = null
        var ignoreCancel = false
        var lastOp: String? = null
        val cancelled = mutableListOf<String>()
        val gates = ArrayDeque<CompletableDeferred<Unit>>()
        val sent = mutableListOf<String>()
        override fun isSendable(peerId: String) = sendable
        override fun cancel(operationId: String) {
            if (lastOp == operationId) cancelled += operationId
        }
        override suspend fun send(peerId: String, request: SendToTvRequest) {
            lastOp = request.operationId
            sent += peerId
            val gate = gates.removeFirstOrNull()
            if (gate != null) {
                if (ignoreCancel) withContext(NonCancellable) { gate.await() } else gate.await()
            }
            failWith?.let { throw it }
        }
    }
}
