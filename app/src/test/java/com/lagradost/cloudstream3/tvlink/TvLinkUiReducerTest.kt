package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkUiReducerTest {
    @Test
    fun tv_pairing_qr_state() {
        val first = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.IssueQr)
        assertEquals(1, (first.effect as TvLinkUiEffect.RequestQr).generation)
        val ready = DefaultTvLinkUiReducer.reduce(first.state, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("first")))
        assertEquals("first", ready.state.qr?.value)
        assertFalse(ready.state.status == TvLinkUiStatus.READY)
        assertFalse(ready.state.toString().contains("first"))
        val reissued = DefaultTvLinkUiReducer.reduce(ready.state, TvLinkUiEvent.IssueQr)
        assertNull(reissued.state.qr)
        assertEquals(2, (reissued.effect as TvLinkUiEffect.RequestQr).generation)
        val stale = DefaultTvLinkUiReducer.reduce(reissued.state, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("old")))
        assertNull(stale.state.qr)
        val latest = DefaultTvLinkUiReducer.reduce(stale.state, TvLinkUiEvent.QrIssued(2, TvLinkQrPayload("second")))
        assertEquals("second", latest.state.qr?.value)
    }

    @Test
    fun phone_pairing_requires_success() {
        val state = TvLinkUiState(TvLinkUiRole.PHONE)
        val unsolicited = DefaultTvLinkUiReducer.reduce(state, TvLinkUiEvent.PairingFinished("tv-1"))
        assertFalse(unsolicited.state.status == TvLinkUiStatus.READY)
        assertNull(unsolicited.state.pairedPeerId)
        val rejected = DefaultTvLinkUiReducer.reduce(state, TvLinkUiEvent.SubmitPairUri(" "))
        assertEquals(TvLinkUiStatus.ERROR, rejected.state.status)
        assertNull(rejected.effect)
        val pending = DefaultTvLinkUiReducer.reduce(state, TvLinkUiEvent.SubmitPairUri("fixture invite"))
        assertEquals(TvLinkUiStatus.CONNECTING, pending.state.status)
        assertEquals("fixture invite", (pending.effect as TvLinkUiEffect.PairUri).uri)
        val failed = DefaultTvLinkUiReducer.reduce(pending.state, TvLinkUiEvent.PairingFinished(null))
        assertEquals(TvLinkUiStatus.ERROR, failed.state.status)
        val success = DefaultTvLinkUiReducer.reduce(pending.state, TvLinkUiEvent.PairingFinished("tv-1"))
        assertEquals(TvLinkUiStatus.READY, success.state.status)
        assertEquals("tv-1", success.state.pairedPeerId)
    }

    @Test
    fun manual_connect_requires_saved_peer() {
        val phone = TvLinkUiState(TvLinkUiRole.PHONE)
        assertFalse(DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.ReconnectFinished(true)).state.status == TvLinkUiStatus.READY)
        val withoutPeer = DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.ConnectManual("192.0.2.3"))
        assertEquals(TvLinkUiStatus.ERROR, withoutPeer.state.status)
        assertNull(withoutPeer.effect)
        val saved = DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.RestorePeer("tv-1"))
        val bad = DefaultTvLinkUiReducer.reduce(saved.state, TvLinkUiEvent.ConnectManual("tv.example"))
        assertEquals(TvLinkUiStatus.ERROR, bad.state.status)
        assertNull(bad.effect)
        val connecting = DefaultTvLinkUiReducer.reduce(saved.state, TvLinkUiEvent.ConnectManual("192.0.2.3:1234"))
        assertEquals(TvLinkUiStatus.CONNECTING, connecting.state.status)
        assertFalse(DefaultTvLinkUiReducer.reduce(connecting.state, TvLinkUiEvent.PairingFinished("other")).state.status == TvLinkUiStatus.READY)
        val effect = connecting.effect as TvLinkUiEffect.Reconnect
        assertEquals("tv-1", effect.peerId)
        assertEquals(ManualEndpoint("192.0.2.3", 1234), effect.endpoint)
        assertTrue(DefaultTvLinkUiReducer.reduce(connecting.state, TvLinkUiEvent.ReconnectFinished(true)).state.status == TvLinkUiStatus.READY)
    }
}

class TvLinkUiReducerPhase3Test {
    private val peers = listOf(TvLinkUiPeer("tv-1", "Living Room TV"))

    @Test
    fun expired_offer_clears_qr_and_ignores_stale_generation() {
        val issued = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.IssueQr).state
        val shown = DefaultTvLinkUiReducer.reduce(issued, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("a"))).state
        val reissued = DefaultTvLinkUiReducer.reduce(shown, TvLinkUiEvent.IssueQr).state
        val staleExpiry = DefaultTvLinkUiReducer.reduce(reissued, TvLinkUiEvent.QrExpired(1))
        assertEquals(reissued, staleExpiry.state)
        val second = DefaultTvLinkUiReducer.reduce(reissued, TvLinkUiEvent.QrIssued(2, TvLinkQrPayload("b"))).state
        val expired = DefaultTvLinkUiReducer.reduce(second, TvLinkUiEvent.QrExpired(2))
        assertNull(expired.state.qr)
        assertTrue(expired.state.qrExpired)
        assertTrue(expired.effect === TvLinkUiEffect.InvalidateOffer)
        val again = DefaultTvLinkUiReducer.reduce(expired.state, TvLinkUiEvent.IssueQr)
        assertFalse(again.state.qrExpired)
    }

    @Test
    fun hidden_clears_qr_invalidates_and_discards_in_flight_issue() {
        val issued = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.IssueQr).state
        val hidden = DefaultTvLinkUiReducer.reduce(issued, TvLinkUiEvent.Hidden)
        assertTrue(hidden.effect === TvLinkUiEffect.InvalidateOffer)
        val late = DefaultTvLinkUiReducer.reduce(hidden.state, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("late")))
        assertNull(late.state.qr)
    }

    @Test
    fun peers_and_live_state_drive_truthful_status() {
        var s = TvLinkUiState(TvLinkUiRole.PHONE)
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.PeersLoaded(peers)).state
        assertEquals("tv-1", s.pairedPeerId)
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.PhoneStateChanged(TvLinkPhoneStatus.READY, "tv-1")).state
        assertEquals(TvLinkUiStatus.READY, s.status)
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.PhoneStateChanged(TvLinkPhoneStatus.UNAVAILABLE, "tv-1")).state
        assertEquals(TvLinkUiStatus.IDLE, s.status)
    }

    @Test
    fun forget_and_reconnect_saved_require_known_peer_and_idle() {
        val s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.PeersLoaded(peers)).state
        assertNull(DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.ForgetPeer("other")).effect)
        val forgetting = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.ForgetPeer("tv-1"))
        assertEquals(TvLinkUiPending.FORGET, forgetting.state.pending)
        assertNull(DefaultTvLinkUiReducer.reduce(forgetting.state, TvLinkUiEvent.ReconnectSaved("tv-1")).effect)
        val done = DefaultTvLinkUiReducer.reduce(forgetting.state, TvLinkUiEvent.ForgetFinished("tv-1", true)).state
        assertTrue(done.peers.isEmpty())
        assertNull(done.pairedPeerId)
    }

    @Test
    fun manual_address_only_targets_saved_peer_and_busy_blocks_duplicates() {
        val s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.PeersLoaded(peers)).state
        val first = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.ConnectManual("192.0.2.3"))
        assertEquals("tv-1", (first.effect as TvLinkUiEffect.Reconnect).peerId)
        assertNull(DefaultTvLinkUiReducer.reduce(first.state, TvLinkUiEvent.ConnectManual("192.0.2.4")).effect)
        val pair = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.SubmitPairUri("x"))
        assertNull(DefaultTvLinkUiReducer.reduce(pair.state, TvLinkUiEvent.SubmitPairUri("y")).effect)
    }

    @Test
    fun invite_text_toggle_requires_current_qr_and_clears_on_expire_hidden() {
        val idle = TvLinkUiState(TvLinkUiRole.TV)
        assertEquals(idle, DefaultTvLinkUiReducer.reduce(idle, TvLinkUiEvent.ToggleInviteText).state)
        val issued = DefaultTvLinkUiReducer.reduce(idle, TvLinkUiEvent.IssueQr).state
        val shown = DefaultTvLinkUiReducer.reduce(issued, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("link"))).state
        val toggled = DefaultTvLinkUiReducer.reduce(shown, TvLinkUiEvent.ToggleInviteText).state
        assertTrue(toggled.showInviteText)
        assertFalse(DefaultTvLinkUiReducer.reduce(toggled, TvLinkUiEvent.ToggleInviteText).state.showInviteText)
        val expired = DefaultTvLinkUiReducer.reduce(toggled, TvLinkUiEvent.QrExpired(1)).state
        assertFalse(expired.showInviteText)
        val hidden = DefaultTvLinkUiReducer.reduce(toggled, TvLinkUiEvent.Hidden).state
        assertFalse(hidden.showInviteText)
        val reissued = DefaultTvLinkUiReducer.reduce(toggled, TvLinkUiEvent.IssueQr).state
        assertFalse(reissued.showInviteText)
    }

    @Test
    fun runtime_failed_clears_tv_offer_and_ignores_late_phone_state() {
        val issued = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.IssueQr).state
        val shown = DefaultTvLinkUiReducer.reduce(issued, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("link"))).state
        val revealed = DefaultTvLinkUiReducer.reduce(shown, TvLinkUiEvent.ToggleInviteText).state
        val failed = DefaultTvLinkUiReducer.reduce(revealed, TvLinkUiEvent.RuntimeFailed)
        assertTrue(failed.state.runtimeFailed)
        assertNull(failed.state.qr)
        assertFalse(failed.state.showInviteText)
        assertTrue(failed.effect === TvLinkUiEffect.InvalidateOffer)

        val phone = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.RuntimeFailed).state
        val late = DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.PhoneStateChanged(TvLinkPhoneStatus.READY, "tv-1")).state
        assertEquals(TvLinkUiStatus.ERROR, late.status)
        assertEquals(TvLinkPhoneStatus.UNAVAILABLE, late.liveStatus)
    }

    @Test
    fun forget_non_live_peer_preserves_live_ready_status() {
        val two = listOf(TvLinkUiPeer("tv-1", "Living Room TV"), TvLinkUiPeer("tv-2", "Bedroom TV"))
        var s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.PeersLoaded(two)).state
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.PhoneStateChanged(TvLinkPhoneStatus.READY, "tv-1")).state
        val forgetting = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.ForgetPeer("tv-2")).state
        val done = DefaultTvLinkUiReducer.reduce(forgetting, TvLinkUiEvent.ForgetFinished("tv-2", true)).state
        assertEquals(TvLinkUiStatus.READY, done.status)
        assertEquals(TvLinkPhoneStatus.READY, done.liveStatus)
        assertEquals("tv-1", done.livePeerId)
        assertEquals("tv-1", done.pairedPeerId)
        assertEquals(listOf("tv-1"), done.peers.map { it.id })
    }

    @Test
    fun focus_order_and_enabled_flags() {
        assertEquals(listOf("pair-phone"), tvLinkControls(TvLinkUiState(TvLinkUiRole.TV)).map { it.id })
        val shown = DefaultTvLinkUiReducer.reduce(
            DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.IssueQr).state,
            TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("link")),
        ).state
        assertEquals(listOf("pair-phone", "show-link"), tvLinkControls(shown).map { it.id })
        var s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.PeersLoaded(peers)).state
        assertEquals(
            listOf("reconnect:tv-1", "forget:tv-1", "pair-uri", "pair-tv", "address", "connect-address"),
            tvLinkControls(s).map { it.id },
        )
        s = s.copy(pending = TvLinkUiPending.PAIR)
        assertTrue(tvLinkControls(s).filter { it.id != "forget:tv-1" }.none { it.enabled })
        val failed = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.RuntimeFailed).state
        assertTrue(tvLinkControls(failed).none { it.enabled })
    }
}

class TvLinkUiReducerTvSuccessTest {
    private val phone = TvLinkUiPeer("p-1", "Pixel 9")

    private fun shown(peers: List<TvLinkUiPeer> = emptyList()): TvLinkUiState {
        var s = TvLinkUiState(TvLinkUiRole.TV)
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.PeersLoaded(peers)).state
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.IssueQr).state
        return DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("offer"))).state
    }

    @Test
    fun pairing_success_shows_existing_peer_re_pair_without_count_change() {
        val update = DefaultTvLinkUiReducer.reduce(
            shown(listOf(phone)),
            TvLinkUiEvent.PairingSucceeded("p-1", "Pixel 9"),
        )
        val s = update.state
        assertNull(s.qr)
        assertEquals(TvLinkUiStatus.READY, s.status)
        assertEquals("Paired with Pixel 9", tvLinkStatusText(s))
        assertEquals(listOf(phone), s.peers)
        assertTrue(update.effect === TvLinkUiEffect.InvalidateOffer)
    }

    @Test
    fun pairing_success_for_new_peer_adds_it_to_the_visible_list() {
        val update = DefaultTvLinkUiReducer.reduce(
            shown(),
            TvLinkUiEvent.PairingSucceeded("p-2", "Tab"),
        )
        val s = update.state
        assertEquals("Paired with Tab", tvLinkStatusText(s))
        assertEquals(listOf("p-2" to "Tab"), s.peers.map { it.id to it.name })
        assertTrue(update.effect === TvLinkUiEffect.InvalidateOffer)
    }

    @Test
    fun peers_loaded_alone_never_fakes_pairing_success() {
        val first = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.PeersLoaded(listOf(phone)))
        assertNull(first.state.pairedPhoneName)
        assertNull(first.effect)
        val noOffer = DefaultTvLinkUiReducer.reduce(
            first.state,
            TvLinkUiEvent.PeersLoaded(listOf(phone, TvLinkUiPeer("p-2", "Tab"))),
        )
        assertNull(noOffer.state.pairedPhoneName)
        assertNull(noOffer.effect)
        val offered = shown(emptyList())
        val loaded = DefaultTvLinkUiReducer.reduce(offered, TvLinkUiEvent.PeersLoaded(listOf(phone)))
        assertNull(loaded.state.pairedPhoneName)
        assertNull(loaded.effect)
        assertEquals("offer", loaded.state.qr?.value)
    }

    @Test
    fun pair_another_resets_success_and_primary_control_stays_enabled() {
        val done = DefaultTvLinkUiReducer.reduce(
            shown(listOf(phone)),
            TvLinkUiEvent.PairingSucceeded("p-1", "Pixel 9"),
        ).state
        assertTrue(tvLinkControls(done).single().enabled)
        val again = DefaultTvLinkUiReducer.reduce(done, TvLinkUiEvent.IssueQr).state
        assertNull(again.pairedPhoneName)
        assertEquals(2, again.qrGeneration)
    }

    @Test
    fun pairing_success_is_ignored_for_phone_role_or_failed_runtime() {
        val phoneState = TvLinkUiState(TvLinkUiRole.PHONE)
        assertEquals(
            phoneState,
            DefaultTvLinkUiReducer.reduce(phoneState, TvLinkUiEvent.PairingSucceeded("p-1", "Pixel 9")).state,
        )
        val failed = DefaultTvLinkUiReducer.reduce(shown(), TvLinkUiEvent.RuntimeFailed).state
        val late = DefaultTvLinkUiReducer.reduce(failed, TvLinkUiEvent.PairingSucceeded("p-1", "Pixel 9")).state
        assertNull(late.pairedPhoneName)
        assertEquals(TvLinkUiStatus.ERROR, late.status)
    }
}
