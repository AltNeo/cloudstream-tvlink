package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.tvlink.handoff.HandoffFailure
import com.lagradost.cloudstream3.tvlink.handoff.HandoffUiState
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvAction
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvController
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffUpdate
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkHandoffBackend
import com.lagradost.cloudstream3.tvlink.handoff.TvPicker
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkHandoffHostTest {
    private val tvPrompt = ProfileConsentPrompt("req-1", "Alex", "Living Room TV", "Family", ProfileConsentRole.TV)
    private val phonePrompt = ProfileConsentPrompt("req-2", "Alex", "Living Room TV", "Family", ProfileConsentRole.PHONE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun prompt_shows_only_for_own_role_when_resumed_and_eligible() {
        val tv = ProfileBindingConsentUiState.Prompt(tvPrompt)
        val shown = consentPromptToShow(tv, BindingConsentRole.TV, resumed = true, eligible = true)
        assertEquals("Play as Alex on Living Room TV, profile Family?", shown!!.text)
        assertEquals("req-1", shown.requestId)
        // Background, account selector (not eligible) and wrong role never show.
        assertNull(consentPromptToShow(tv, BindingConsentRole.TV, resumed = false, eligible = true))
        assertNull(consentPromptToShow(tv, BindingConsentRole.TV, resumed = true, eligible = false))
        assertNull(consentPromptToShow(tv, BindingConsentRole.PHONE, resumed = true, eligible = true))
        val phone = ProfileBindingConsentUiState.Prompt(phonePrompt)
        assertEquals("req-2", consentPromptToShow(phone, BindingConsentRole.PHONE, true, true)!!.requestId)
        // Only a pending Prompt is modal.
        for (other in listOf(
            ProfileBindingConsentUiState.Idle,
            ProfileBindingConsentUiState.WaitingForQuote("req-1"),
            ProfileBindingConsentUiState.Sending("req-1", "Living Room TV"),
            ProfileBindingConsentUiState.Status("Profile binding declined", "req-1"),
        )) {
            assertNull(consentPromptToShow(other, BindingConsentRole.TV, true, true))
        }
    }

    @Test
    fun rendered_is_reported_only_after_layout_and_resumed() {
        assertNull(renderReport(laidOut = false, resumed = true))
        assertNull(renderReport(laidOut = false, resumed = false))
        assertEquals(true, renderReport(laidOut = true, resumed = true))
        assertEquals(false, renderReport(laidOut = true, resumed = false))
    }

    @Test
    fun consent_callbacks_run_on_the_io_owner_not_the_caller() {
        val callerThread = Thread.currentThread()
        val ran = CopyOnWriteArrayList<Pair<String, Thread>>()
        val latch = CountDownLatch(3)
        val executor = Executors.newSingleThreadExecutor { Thread(it, "test-io-owner") }
        val port = ExecutorConsentPort<String>(
            state = MutableStateFlow(ProfileBindingConsentUiState.Prompt(tvPrompt)),
            executor = executor,
            ownerOf = { it },
            onRendered = { id, resumed -> ran += "rendered:$id:$resumed" to Thread.currentThread(); latch.countDown() },
            onAllow = { id -> ran += "allow:$id" to Thread.currentThread(); latch.countDown() },
            onCancel = { id -> ran += "cancel:$id" to Thread.currentThread(); latch.countDown() },
        )
        port.promptRendered("req-1", true)
        port.allow("req-1")
        port.cancel("req-1")
        assertTrue(latch.await(3, TimeUnit.SECONDS))
        executor.shutdown()
        assertEquals(listOf("rendered:req-1:true", "allow:req-1", "cancel:req-1"), ran.map { it.first })
        assertTrue(ran.all { it.second !== callerThread && it.second.name == "test-io-owner" })
    }

    private fun <T> withLog(block: (MutableList<String>) -> T): T {
        val lines = CopyOnWriteArrayList<String>()
        val old = TvLinkLog.sink
        TvLinkLog.sink = { lines += it }
        try { return block(lines) } finally { TvLinkLog.sink = old }
    }

    private val promptState = MutableStateFlow<ProfileBindingConsentUiState>(ProfileBindingConsentUiState.Prompt(tvPrompt))

    @Test
    fun executor_rejection_logs_safely_dismisses_and_cleans_up_exact_owner() = withLog { log ->
        val closed = Executors.newSingleThreadExecutor().also { it.shutdown() }
        val cleaned = CopyOnWriteArrayList<String>()
        val port = ExecutorConsentPort<String>(
            state = promptState, executor = closed, ownerOf = { it },
            onAllow = { }, onCancel = { },
            onFailed = { owner, op -> cleaned += "$owner:$op" },
        )
        assertTrue(port.visible(promptState.value) is ProfileBindingConsentUiState.Prompt)
        port.allow("req-1") // must not throw
        assertEquals(listOf("req-1:allow"), cleaned)
        assertEquals(ProfileBindingConsentUiState.Idle, port.visible(promptState.value))
        assertEquals(1, port.revision.value)
        assertEquals(listOf("consent-host op=allow error=RejectedExecutionException"), log)
        assertTrue(log.none { it.contains("req-1") })
    }

    @Test
    fun runtime_failure_logs_class_only_no_message_and_dismisses() = withLog { log ->
        val port = ExecutorConsentPort<String>(
            state = promptState, executor = { it.run() }, ownerOf = { it },
            onAllow = { throw IllegalStateException("secret-payload req-1") }, onCancel = { },
        )
        port.allow("req-1")
        assertEquals(ProfileBindingConsentUiState.Idle, port.visible(promptState.value))
        assertEquals(listOf("consent-host op=allow error=IllegalStateException"), log)
        assertTrue(log.none { it.contains("secret") || it.contains("req-1") })
    }

    @Test
    fun failing_cleanup_is_logged_and_never_throws() = withLog { log ->
        val port = ExecutorConsentPort<String>(
            state = promptState, executor = { it.run() }, ownerOf = { it },
            onAllow = { error("x") }, onCancel = { },
            onFailed = { _, _ -> throw UnsupportedOperationException("nope") },
        )
        port.allow("req-1")
        assertEquals(
            listOf("consent-host op=allow error=IllegalStateException", "consent-host op=allow-cleanup error=UnsupportedOperationException"),
            log,
        )
    }

    @Test
    fun prompt_collision_same_request_id_other_owner_is_not_dismissed_or_acted_on() = withLog { _ ->
        data class Owner(val token: String, val generation: Long)
        var current = Owner("tokA", 1)
        val acted = CopyOnWriteArrayList<Owner>()
        val port = ExecutorConsentPort<Owner>(
            state = promptState, executor = { it.run() }, ownerOf = { current },
            onAllow = { acted += it; error("boom") }, onCancel = { acted += it },
        )
        port.allow("req-1") // session A fails -> A dismissed
        assertEquals(ProfileBindingConsentUiState.Idle, port.visible(promptState.value))
        current = Owner("tokB", 2) // a different session shows the same request id
        assertTrue(port.visible(promptState.value) is ProfileBindingConsentUiState.Prompt)
        port.cancel("req-1")
        assertEquals(listOf(Owner("tokA", 1), Owner("tokB", 2)), acted)
        current = Owner("tokA", 3) // same token, new generation is also a distinct owner
        assertTrue(port.visible(promptState.value) is ProfileBindingConsentUiState.Prompt)
    }

    @Test
    fun stale_callback_without_current_owner_is_dropped_silently() = withLog { log ->
        val acted = CopyOnWriteArrayList<String>()
        val port = ExecutorConsentPort<String>(
            state = promptState, executor = { it.run() }, ownerOf = { null },
            onAllow = { acted += it }, onCancel = { acted += it },
        )
        port.allow("req-1"); port.cancel("req-1"); port.promptRendered("req-1", true)
        assertTrue(acted.isEmpty())
        assertTrue(log.isEmpty())
        assertEquals(0, port.revision.value)
    }

    @Test
    fun owned_prompt_mapping_never_prints_ids_or_names() {
        val ui = tvPrompt.toUi()
        assertFalse(ui.toString().contains("req-1"))
        assertFalse(ui.toString().contains("Alex"))
        assertEquals(BindingConsentRole.TV, ui.role)
    }

    @Test
    fun registration_adds_one_send_to_tv_action_across_recreation() {
        val backend = FakeBackend()
        val first = SendToTvAction(SendToTvController(backend, scope) {})
        val second = SendToTvAction(SendToTvController(backend, scope) {})
        val actions = mutableListOf<VideoClickAction>()
        assertTrue(registerOnce(actions, first))
        assertFalse(registerOnce(actions, second))
        assertEquals(1, actions.size)
        assertTrue(actions[0] === first)
        assertTrue(first.isPlayer && !first.oneSource)
    }

    @Test
    fun session_end_clears_settled_cards_but_not_sending_or_offered_fallback() {
        fun ui(status: TvHandoffStatus, picker: TvPicker? = null) = HandoffUiState(picker, status)
        assertFalse(shouldClearOnSessionEnd(HandoffUiState())) // nothing to clear
        assertTrue(shouldClearOnSessionEnd(ui(TvHandoffStatus.Playing("TV"))))
        assertTrue(shouldClearOnSessionEnd(ui(TvHandoffStatus.Declined)))
        assertFalse(shouldClearOnSessionEnd(ui(TvHandoffStatus.CantPlay("TV", HandoffFailure.BUSY))))
        assertFalse(shouldClearOnSessionEnd(ui(TvHandoffStatus.CantPlay("TV", HandoffFailure.NOT_READY))))
        assertFalse(shouldClearOnSessionEnd(ui(TvHandoffStatus.CantPlay("TV", HandoffFailure.TIMEOUT))))
        assertTrue(shouldClearOnSessionEnd(ui(TvHandoffStatus.Idle, TvPicker(emptyList()))))
        // The backend resolves these into the explicit "play here?" offer.
        assertFalse(shouldClearOnSessionEnd(ui(TvHandoffStatus.Sending("TV"))))
        assertFalse(
            shouldClearOnSessionEnd(
                ui(TvHandoffStatus.CantPlay("TV", HandoffFailure.DISCONNECTED, canPlayHere = true)),
            ),
        )
    }

    @Test
    fun terminal_cant_play_card_stays_until_dismiss_retry_or_next_send() {
        val backend = FakeBackend()
        backend.targets.value = listOf(TvTarget("peer-a", "Living Room TV", ready = true, playGranted = true))
        val controller = SendToTvController(backend, scope) {}
        val first = SendToTvRequest(episode = fixtureEpisode(), links = listOf(fixtureLink()), subtitles = emptyList(), operationId = "op-terminal-1")
        controller.begin(first)
        val op1 = backend.lastOp!!
        backend.status.value = TvHandoffUpdate(op1, TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.NOT_READY))
        assertTrue(controller.state.value.visible)
        assertFalse(shouldClearOnSessionEnd(controller.state.value))
        assertEquals(HandoffFailure.NOT_READY, (controller.state.value.status as TvHandoffStatus.CantPlay).failure)

        // Explicit Dismiss clears the retained terminal card.
        controller.clear()
        assertFalse(controller.state.value.visible)

        // Next send resets terminal state and never retains the previous operation's card.
        val second = SendToTvRequest(episode = fixtureEpisode(), links = listOf(fixtureLink()), subtitles = emptyList(), operationId = "op-terminal-2")
        controller.begin(second)
        val op2 = backend.lastOp!!
        assertNotEquals(op1, op2)
        backend.status.value = TvHandoffUpdate(op2, TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.TIMEOUT))
        assertTrue(controller.state.value.visible)
        assertFalse(shouldClearOnSessionEnd(controller.state.value))
        assertEquals(HandoffFailure.TIMEOUT, (controller.state.value.status as TvHandoffStatus.CantPlay).failure)
        controller.begin(first)
        assertEquals("op-terminal-1", backend.lastOp)
        assertTrue(controller.state.value.visible)
        assertNotEquals(TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.TIMEOUT), controller.state.value.status)
    }

    @Test
    fun playing_success_card_auto_hides_after_timeout() {
        val backend = FakeBackend()
        backend.targets.value = listOf(TvTarget("peer-a", "Living Room TV", ready = true, playGranted = true))
        val controller = SendToTvController(backend, scope, playingCardMs = 20L) {}
        controller.begin(
            SendToTvRequest(
                episode = fixtureEpisode(),
                links = listOf(fixtureLink()),
                subtitles = emptyList(),
                operationId = "op-playing-hide",
            ),
        )
        val op = backend.lastOp!!
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.Playing("Living Room TV"))
        assertTrue(controller.state.value.visible)
        val deadline = System.currentTimeMillis() + 2_000L
        while (controller.state.value.visible && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertFalse("success card auto-hides", controller.state.value.visible)
        assertEquals(TvHandoffStatus.Idle, controller.state.value.status)
    }

    @Test
    fun send_started_in_local_player_keeps_only_its_failure_text() {
        val backend = FakeBackend()
        backend.targets.value = listOf(TvTarget("peer-a", "Living Room TV", ready = true, playGranted = true))
        val controller = SendToTvController(backend, scope, localPlayerOpen = { true }) {}
        controller.begin(
            SendToTvRequest(
                episode = fixtureEpisode(),
                links = listOf(fixtureLink()),
                subtitles = emptyList(),
                operationId = "op-local-send",
            ),
        )
        val op = backend.lastOp!!
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY))
        val failed = controller.state.value
        assertTrue(failed.startedInLocalPlayer)
        assertTrue(handoffOverlayVisible(failed, localPlayerOpen = true))
        assertFalse(
            "success from local player is still hidden",
            handoffOverlayVisible(
                failed.copy(status = TvHandoffStatus.Playing("Living Room TV")),
                localPlayerOpen = true,
            ),
        )
    }

    @Test
    fun session_end_clear_leaves_no_stale_overlay_and_late_status_cannot_revive_it() {
        val backend = FakeBackend()
        backend.targets.value = listOf(TvTarget("peer-a", "Living Room TV", ready = true, playGranted = true))
        val controller = SendToTvController(backend, scope) {}
        controller.begin(SendToTvRequest(episode = fixtureEpisode(), links = listOf(fixtureLink()), subtitles = emptyList()))
        val op = backend.lastOp!!
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.Playing("Living Room TV"))
        assertTrue(shouldClearOnSessionEnd(controller.state.value))
        controller.clear()
        assertFalse(controller.state.value.visible)
        backend.status.value = TvHandoffUpdate(op, TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY))
        assertFalse(controller.state.value.visible)
        assertNotEquals(null, op)
    }

    private fun fixtureEpisode() = com.lagradost.cloudstream3.ui.result.ResultEpisode(
        headerName = "Placeholder Show", name = "Placeholder Episode", poster = null, episode = 1,
        seasonIndex = 0, season = 1, data = "https://media.example/episode/data", apiName = "PlaceholderProvider",
        id = 6001, index = 0, position = 0L, duration = 0L, score = null, description = null, isFiller = null,
        tvType = com.lagradost.cloudstream3.TvType.Movie, parentId = 2001,
        videoWatchState = com.lagradost.cloudstream3.ui.result.VideoWatchState.None,
        totalEpisodeIndex = null, airDate = null, runTime = null,
    )

    @Suppress("DEPRECATION")
    private fun fixtureLink() = com.lagradost.cloudstream3.utils.ExtractorLink(
        source = "PlaceholderSource", name = "Placeholder Direct", url = "https://media.example/video.mp4",
        referer = "https://media.example/watch", quality = 720, headers = emptyMap(), extractorData = null,
        type = com.lagradost.cloudstream3.utils.ExtractorLinkType.VIDEO, audioTracks = emptyList(),
    )

    private class FakeBackend : TvLinkHandoffBackend {
        override val targets = MutableStateFlow<List<TvTarget>>(emptyList())
        override val status = MutableStateFlow(TvHandoffUpdate(null, TvHandoffStatus.Idle))
        var lastOp: String? = null
        override fun isSendable(peerId: String) = true
        override suspend fun send(peerId: String, request: SendToTvRequest) {
            lastOp = request.operationId
        }
    }

    @Test
    fun host_state_notifier_fires_only_on_real_change() {
        var calls = 0
        val n = HostStateNotifier { calls++; true }
        n.onChanged(true, true); n.onChanged(true, true)
        assertEquals(1, calls)
        n.onChanged(false, true); n.onChanged(false, false); n.onChanged(true, true)
        assertEquals(4, calls)
    }

    @Test
    fun host_state_notifier_logs_rejection_and_failure_safely() = withLog { log ->
        HostStateNotifier { false }.onChanged(true, true)
        HostStateNotifier { throw IllegalStateException("secret") }.onChanged(true, true)
        assertEquals(
            listOf("consent-host op=hostStateChanged error=NotAccepted", "consent-host op=hostStateChanged error=IllegalStateException"),
            log,
        )
    }
}
