package com.lagradost.cloudstream3.tvlink.remote

import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec
import com.lagradost.cloudstream3.lanlink.wire.RemoteEdit
import com.lagradost.cloudstream3.lanlink.wire.RemoteKeyCode
import com.lagradost.cloudstream3.lanlink.wire.RemoteStatus
import com.lagradost.cloudstream3.tvlink.TvLinkPhoneTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteUnitTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @After fun tearDown() = scope.cancel()

    @Test fun key_mapping_matches_the_physical_remote_and_app_level_keys_are_not_android_keys() {
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, RemoteKeyMap.androidKeyCode(RemoteKeyCode.ok))
        assertEquals(KeyEvent.KEYCODE_BACK, RemoteKeyMap.androidKeyCode(RemoteKeyCode.back))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, RemoteKeyMap.androidKeyCode(RemoteKeyCode.playPause))
        for (k in listOf(RemoteKeyCode.home, RemoteKeyCode.volumeUp, RemoteKeyCode.volumeDown)) {
            assertNull(RemoteKeyMap.androidKeyCode(k))
        }
        assertEquals(View.FOCUS_LEFT, RemoteKeyMap.focusDirection(KeyEvent.KEYCODE_DPAD_LEFT))
        assertNull(RemoteKeyMap.focusDirection(KeyEvent.KEYCODE_BACK))
    }

    @Test fun long_press_flag_only_on_the_first_repeat() {
        val first = RemoteKeySpec(true, RemoteKeyCode.ok, 1, true)
        val later = RemoteKeySpec(true, RemoteKeyCode.ok, 2, false)
        assertTrue(RemoteKeyMap.flags(first) and KeyEvent.FLAG_LONG_PRESS != 0)
        assertEquals(0, RemoteKeyMap.flags(later) and KeyEvent.FLAG_LONG_PRESS)
    }

    @Test fun password_fields_are_detected_by_type_and_by_transformation() {
        assertTrue(TvEditClassifier.isPassword(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, false))
        assertTrue(TvEditClassifier.isPassword(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, false))
        assertTrue(TvEditClassifier.isPassword(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, false))
        assertTrue(TvEditClassifier.isPassword(InputType.TYPE_CLASS_TEXT, true))
        assertFalse(TvEditClassifier.isPassword(InputType.TYPE_CLASS_TEXT, false))
        assertEquals("search", TvEditClassifier.actionName(EditorInfo.IME_ACTION_SEARCH))
        assertEquals("done", TvEditClassifier.actionName(EditorInfo.IME_ACTION_UNSPECIFIED))
        assertEquals(EditorInfo.IME_ACTION_DONE, TvEditClassifier.actionId(EditorInfo.IME_ACTION_NONE))
    }

    @Test fun screen_status_is_truthful_for_every_state() {
        val base = PhoneRemoteState(linked = true, supported = true, front = true)
        assertEquals(RemoteScreenText.READY, RemoteScreenText.status(base, true))
        assertEquals(RemoteScreenText.OPEN_APP, RemoteScreenText.status(base.copy(front = false), true))
        assertEquals(8_000L, RemoteScreenText.LINK_LOST_GRACE_MS)
        val lost = PhoneRemoteState()
        assertEquals(RemoteScreenText.WAITING, RemoteScreenText.status(lost, false))
        assertEquals(RemoteScreenText.OPEN_APP, RemoteScreenText.status(lost, true))
        assertEquals(
            RemoteScreenText.WAITING,
            RemoteScreenText.status(lost, waitedForStatus = true, waitedForLink = false),
        )
        assertEquals(RemoteScreenText.OPEN_APP, RemoteScreenText.status(base.copy(linked = false), true))
        assertEquals(RemoteScreenText.NEEDS_UPDATE, RemoteScreenText.status(base.copy(supported = false), true))
        assertTrue(RemoteScreenText.status(base.copy(supported = false), false).contains("Connecting"))
        assertEquals("Search", RemoteScreenText.submitLabel("search"))
    }

    private val tvA = TvLinkPhoneTarget("tv", "TV", "tok-a", 1L)
    private val tvB = TvLinkPhoneTarget("tv", "TV", "tok-b", 2L)

    private fun controller(
        targets: MutableStateFlow<List<TvLinkPhoneTarget>>,
        sent: MutableList<Any>,
        now: () -> Long = { 0L },
    ) = PhoneRemoteController(scope, targets, { p, _ -> sent += p; true }, nowMs = now, debounceMs = 1, beatMs = 10_000).also { it.start() }

    @Test fun no_link_means_keys_are_dropped_not_queued() {
        val targets = MutableStateFlow<List<TvLinkPhoneTarget>>(emptyList())
        val sent = ArrayList<Any>()
        val c = controller(targets, sent)
        c.tap(RemoteKeyCode.ok)
        targets.value = listOf(tvA)
        Thread.sleep(50)
        assertTrue("nothing fires after the link appears: $sent", sent.isEmpty())
    }

    @Test fun status_from_a_stale_session_or_older_sq_is_ignored() {
        val targets = MutableStateFlow(listOf(tvA))
        val c = controller(targets, ArrayList())
        c.onStatus(tvA, RemoteStatus(5, front = false))
        assertFalse(c.state.value.front)
        c.onStatus(tvA, RemoteStatus(4, front = true)) // older
        assertFalse(c.state.value.front)
        c.onStatus(tvB, RemoteStatus(9, front = true)) // other session
        assertFalse(c.state.value.front)
    }

    @Test fun tv_text_is_adopted_on_a_new_field_but_not_over_what_the_user_is_typing() {
        var t = 0L
        val targets = MutableStateFlow(listOf(tvA))
        val c = controller(targets, ArrayList(), now = { t })
        c.onStatus(tvA, RemoteStatus(1, true, edit = RemoteEdit(1, text = "abc", hint = "Search")))
        assertEquals("abc", c.state.value.text)
        c.setText("abcd"); t += 100
        c.onStatus(tvA, RemoteStatus(2, true, edit = RemoteEdit(1, text = "abc")))
        assertEquals("abcd", c.state.value.text) // typing wins while recent
        t += 5_000
        c.onStatus(tvA, RemoteStatus(3, true, edit = RemoteEdit(1, text = "zz")))
        assertEquals("zz", c.state.value.text) // TV-side edit adopted after quiet period
        c.onStatus(tvA, RemoteStatus(4, true, edit = RemoteEdit(2, text = "other")))
        assertEquals("other", c.state.value.text) // new field
        c.onStatus(tvA, RemoteStatus(5, true, edit = null))
        assertEquals("", c.state.value.text)
    }

    @Test fun new_session_resets_remote_state_and_releases_the_held_key() {
        val targets = MutableStateFlow(listOf(tvA))
        val sent = ArrayList<Any>()
        val c = controller(targets, sent)
        c.onStatus(tvA, RemoteStatus(1, true, edit = RemoteEdit(1, text = "x")))
        c.keyDown(RemoteKeyCode.right)
        assertEquals(RemoteKeyCode.right, c.state.value.heldKey)
        targets.value = emptyList()
        assertNull(c.state.value.heldKey)
        assertNull(c.state.value.edit)
        assertFalse(c.state.value.linked)
    }

    @Test fun status_that_races_ahead_of_the_attach_is_replayed() {
        val targets = MutableStateFlow<List<TvLinkPhoneTarget>>(emptyList())
        val c = controller(targets, ArrayList())
        c.onInbound(tvA, RemoteStatus(3, front = true, volume = true)) // arrives before the target is attached
        assertFalse(c.state.value.supported)
        targets.value = listOf(tvA)
        assertTrue(c.state.value.supported)
        assertTrue(c.state.value.volume)
        // a buffered status of another session is never applied
        val c2 = controller(MutableStateFlow(emptyList()), ArrayList())
        c2.onInbound(tvB, RemoteStatus(3, front = true))
        val t2 = MutableStateFlow(listOf(tvA))
        val c3 = controller(t2, ArrayList())
        c3.onInbound(tvB, RemoteStatus(9, front = true))
        assertFalse(c3.state.value.supported)
    }

    @Test fun silence_alone_says_update_but_any_recent_tv_message_says_waiting() {
        val base = PhoneRemoteState(linked = true, supported = false)
        assertEquals(RemoteScreenText.NEEDS_UPDATE, RemoteScreenText.status(base, true, tvHeardRecently = false))
        assertEquals(RemoteScreenText.WAITING, RemoteScreenText.status(base, true, tvHeardRecently = true))
        assertTrue(RemoteScreenText.status(base, false, tvHeardRecently = true).contains("Connecting"))
        var t = 0L
        val targets = MutableStateFlow(listOf(tvA))
        val c = controller(targets, ArrayList(), now = { t })
        assertFalse(c.heardRecently())
        c.onInbound(tvA, "any player snapshot")
        assertTrue(c.heardRecently())
        t += 11_000
        assertFalse(c.heardRecently())
    }

    @Test fun focused_view_resolution_covers_search_view_wrapper_and_single_edit_group() {
        assertEquals(EditPick.Self, TvEditResolver.pick(isEdit = true, isSearchView = false, editDescendants = 0))
        assertEquals(EditPick.SearchInner, TvEditResolver.pick(false, true, 1))
        assertEquals(EditPick.OnlyDescendant, TvEditResolver.pick(false, false, 1))
        assertEquals(EditPick.None, TvEditResolver.pick(false, false, 2))
        assertEquals(EditPick.None, TvEditResolver.pick(false, false, 0))
    }

    private fun <T> waitFor(what: String, ms: Long = 3_000, f: () -> T?): T {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { f()?.let { return it }; Thread.sleep(5) }
        throw AssertionError("timeout: $what")
    }

    @Test fun every_phone_send_runs_off_the_caller_thread_in_order_and_dispose_releases_the_key() {
        val caller = Thread.currentThread()
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "send-lane") }
        val targets = MutableStateFlow(listOf(tvA))
        val c = PhoneRemoteController(
            scope, targets, { p, _ -> threads += Thread.currentThread(); sent += p; true },
            debounceMs = 1, beatMs = 10_000,
            sendContext = worker.asCoroutineDispatcher(),
        ).also { it.start() }
        c.onStatus(tvA, RemoteStatus(1, true, edit = RemoteEdit(1, text = "")))
        c.keyDown(RemoteKeyCode.right)
        c.releaseHeld() // what closing the screen does
        c.setText("hi"); c.submit()
        waitFor("all sent") { if (sent.size >= 4) true else null }
        assertTrue(threads.none { it === caller })
        assertTrue(threads.all { it.name == "send-lane" })
        assertEquals(listOf("down", "up"), sent.filterIsInstance<com.lagradost.cloudstream3.lanlink.wire.RemoteKey>().map { it.phase.name })
        assertTrue(sent[0] is com.lagradost.cloudstream3.lanlink.wire.RemoteKey)
        assertEquals(null, c.state.value.heldKey)
        worker.shutdownNow()
    }

    @Test fun tv_status_sender_is_off_thread_latest_wins() {
        val caller = Thread.currentThread()
        val gate = java.util.concurrent.CountDownLatch(1)
        val got = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val s = LatestWinsSender<Int>()
        s.offer("k", 1) { threads += Thread.currentThread(); gate.await(); got += it; true }
        waitFor("worker started") { if (threads.isNotEmpty()) true else null }
        s.offer("k", 2) { got += it; true }
        s.offer("k", 3) { got += it; true }
        gate.countDown()
        waitFor("delivered") { if (got.size >= 2) true else null }
        assertTrue(threads.none { it === caller })
        assertEquals(listOf(1, 3), got.toList()) // in order, the stale 2 replaced by 3
    }
    @Test fun remote_visibility_depends_only_on_user_open_and_tvlink_availability() {
        assertFalse(TvLinkRemoteVisibility.visible(userRequestedOpen = false, tvLinkAvailable = true))
        assertFalse(TvLinkRemoteVisibility.visible(userRequestedOpen = true, tvLinkAvailable = false))
        assertTrue(TvLinkRemoteVisibility.visible(userRequestedOpen = true, tvLinkAvailable = true))
    }

    @Test fun losing_and_regaining_the_link_shows_waiting_while_reconnecting() {
        val targets = MutableStateFlow(listOf(tvA))
        val c = controller(targets, ArrayList())
        c.onStatus(tvA, RemoteStatus(1, front = true))
        assertTrue(c.state.value.linked)
        targets.value = emptyList()
        assertTrue(c.state.value.reconnecting)
        assertEquals(RemoteScreenText.WAITING, RemoteScreenText.status(c.state.value, false))
        assertEquals(
            RemoteScreenText.OPEN_APP,
            RemoteScreenText.status(c.state.value, waitedForStatus = true, waitedForLink = true),
        )
        targets.value = listOf(tvB)
        assertTrue(c.state.value.linked)
        assertFalse(c.state.value.reconnecting)
    }

}
