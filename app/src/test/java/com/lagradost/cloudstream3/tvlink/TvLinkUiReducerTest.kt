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
        assertEquals(TvLinkUiStatus.IDLE, rejected.state.status)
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
    fun pairing_failures_map_to_plain_phone_copy() {
        val pending = DefaultTvLinkUiReducer.reduce(
            TvLinkUiState(TvLinkUiRole.PHONE),
            TvLinkUiEvent.SubmitPairUri("cstvlink://pair?fixture"),
        ).state
        val unreachable = DefaultTvLinkUiReducer.reduce(
            pending, TvLinkUiEvent.PairingFinished(null, TvLinkPairingFailure.CANNOT_REACH),
        ).state
        assertEquals("Can't reach TV. Open CloudStream on the TV and try again.", unreachable.error)
        val expired = DefaultTvLinkUiReducer.reduce(
            pending, TvLinkUiEvent.PairingFinished(null, TvLinkPairingFailure.CODE_EXPIRED),
        ).state
        assertEquals("QR code expired. Show a new one on the TV and scan again.", expired.error)
        val other = DefaultTvLinkUiReducer.reduce(
            pending, TvLinkUiEvent.PairingFinished(null, TvLinkPairingFailure.OTHER),
        ).state
        assertEquals("Pairing failed. Try again.", other.error)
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
    fun blank_pair_entry_is_a_silent_no_op_and_scan_messages_are_plain() {
        val phone = TvLinkUiState(TvLinkUiRole.PHONE)
        val blank = DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.SubmitPairUri("  "))
        assertEquals(phone, blank.state)
        assertNull(blank.effect)
        val down = DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.ScanUnavailable(true)).state
        assertTrue(down.error!!.contains("downloading"))
        val gone = DefaultTvLinkUiReducer.reduce(phone, TvLinkUiEvent.ScanUnavailable(false)).state
        assertTrue(gone.error!!.contains("not available"))
        val tv = TvLinkUiState(TvLinkUiRole.TV)
        assertEquals(tv, DefaultTvLinkUiReducer.reduce(tv, TvLinkUiEvent.ScanUnavailable(true)).state)
    }

    @Test
    fun runtime_failed_clears_tv_offer_and_ignores_late_phone_state() {
        val issued = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.IssueQr).state
        val shown = DefaultTvLinkUiReducer.reduce(issued, TvLinkUiEvent.QrIssued(1, TvLinkQrPayload("link"))).state
        val failed = DefaultTvLinkUiReducer.reduce(shown, TvLinkUiEvent.RuntimeFailed)
        assertTrue(failed.state.runtimeFailed)
        assertNull(failed.state.qr)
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
        assertEquals(listOf("pair-phone"), tvLinkControls(shown).map { it.id })
        var s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.PeersLoaded(peers)).state
        assertEquals(
            listOf("scan-qr", "reconnect:tv-1", "forget:tv-1", "paste-toggle", "address", "connect-address"),
            tvLinkControls(s).map { it.id },
        )
        s = s.copy(pending = TvLinkUiPending.PAIR)
        assertTrue(tvLinkControls(s).filter { it.id != "forget:tv-1" && it.id != "paste-toggle" }.none { it.enabled })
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
        assertTrue(tvLinkControls(done).first { it.id == "pair-phone" }.enabled)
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

class TvLinkPairingModelTest {
    private val tv = listOf(TvLinkUiPeer("tv-1", "Living Room TV"))
    private fun phone(peers: List<TvLinkUiPeer> = emptyList()) =
        DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.PHONE), TvLinkUiEvent.PeersLoaded(peers)).state

    @Test
    fun empty_phone_state_leads_with_scan_and_paste_pair_needs_text() {
        val s = phone()
        assertEquals(listOf("scan-qr", "paste-toggle"), tvLinkControls(s).map { it.id })
        assertTrue(tvLinkControls(s).first().enabled)
        assertEquals("No saved TV", tvLinkStatusText(s))
        val open = tvLinkControls(s, pasteOpen = true, linkText = "").associate { it.id to it.enabled }
        assertFalse(open.getValue("pair-link"))
        val filled = tvLinkControls(s, pasteOpen = true, linkText = "x").associate { it.id to it.enabled }
        assertTrue(filled.getValue("pair-link"))
        assertEquals(null, s.error)
    }

    @Test
    fun busy_phone_disables_scan_and_pair() {
        val s = phone(tv).copy(pending = TvLinkUiPending.PAIR)
        val c = tvLinkControls(s, true, "x").associate { it.id to it.enabled }
        assertFalse(c.getValue("scan-qr"))
        assertFalse(c.getValue("pair-link"))
    }

    @Test
    fun tv_paired_list_duplicates_get_short_suffix_and_fit_status_labels() {
        val peers = listOf(
            TvLinkUiPeer("p-1", "Pixel 9"),
            TvLinkUiPeer("p-2", "Pixel 9"),
            TvLinkUiPeer("p-3", "Other Phone"),
            TvLinkUiPeer("p-4", "x".repeat(500)),
        )
        val labels = tvLinkPairedNames(peers)
        assertEquals(listOf("Pixel 9 (1)", "Pixel 9 (2)", "Other Phone", "x".repeat(64)), labels)
        assertTrue(labels.all { it.codePointCount(0, it.length) <= BindingConsentText.MAX_NAME_CHARS })
        val state = TvLinkUiState(TvLinkUiRole.TV, peers = peers, connectedPeerIds = setOf("p-1"))
        assertEquals("Connected", tvLinkPhoneReadiness(state, peers[0]))
        assertEquals("Not connected", tvLinkPhoneReadiness(state, peers[1]))

        var changed = DefaultTvLinkUiReducer.reduce(state, TvLinkUiEvent.ConnectedPeersChanged(setOf("p-2"))).state
        assertEquals(setOf("p-2"), changed.connectedPeerIds)
        assertEquals("Not connected", tvLinkPhoneReadiness(changed, peers[0]))
        assertEquals("Connected", tvLinkPhoneReadiness(changed, peers[1]))
        val renamed = DefaultTvLinkUiReducer.reduce(
            changed,
            TvLinkUiEvent.PeersLoaded(listOf(TvLinkUiPeer("p-1", "Pixel 9 Pro"), TvLinkUiPeer("p-2", "Pixel 9"))),
        ).state
        assertEquals(listOf("Pixel 9 Pro", "Pixel 9"), renamed.peers.map { it.name })
        changed = DefaultTvLinkUiReducer.reduce(
            renamed.copy(pairedPhoneId = "p-2", pairedPhoneName = "Pixel 9"),
            TvLinkUiEvent.PeersLoaded(listOf(TvLinkUiPeer("p-1", "Pixel 9 Pro"), TvLinkUiPeer("p-2", "Renamed"))),
        ).state
        assertEquals("Renamed", changed.pairedPhoneName)
    }

    @Test
    fun tv_paired_list_is_full_focusable_and_has_no_link_control() {
        val many = (1..9).map { TvLinkUiPeer("p$it", "Phone $it") }
        assertEquals((1..9).map { "Phone $it" }, tvLinkPairedNames(many))
        assertEquals(emptyList<String>(), tvLinkPairedNames(emptyList()))
        assertEquals(listOf("pair-phone"), tvLinkControls(TvLinkUiState(TvLinkUiRole.TV, qr = TvLinkQrPayload("x"))).map { it.id })
        val withPeers = TvLinkUiState(TvLinkUiRole.TV, peers = many)
        assertEquals(listOf("pair-phone") + many.map { "forget:${it.id}" }, tvLinkControls(withPeers).map { it.id })
        assertTrue(tvLinkControls(withPeers).first { it.id == "pair-phone" }.enabled)
        assertTrue(tvLinkControls(withPeers).all { it.enabled })
    }

    @Test
    fun tv_forget_requires_exact_explicit_confirmation_and_cancel_is_noop() {
        val phones = listOf(TvLinkUiPeer("p-1", "Pixel 9"), TvLinkUiPeer("p-2", "Tab\nSpoof"))
        var s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.PeersLoaded(phones)).state
        val opened = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.RequestForget("p-1"))
        assertEquals("p-1", opened.state.forgetConfirmPeerId)
        assertNull(opened.effect)
        val cancelled = DefaultTvLinkUiReducer.reduce(opened.state, TvLinkUiEvent.CancelForget)
        assertNull(cancelled.state.forgetConfirmPeerId)
        assertNull(cancelled.effect)
        assertEquals(phones, cancelled.state.peers)
        // Confirmation can never delete another peer/name.
        val openedAgain = DefaultTvLinkUiReducer.reduce(cancelled.state, TvLinkUiEvent.RequestForget("p-1")).state
        val wrong = DefaultTvLinkUiReducer.reduce(openedAgain, TvLinkUiEvent.ConfirmForget("p-2"))
        assertNull(wrong.effect)
        assertEquals(TvLinkUiPending.NONE, wrong.state.pending)
        assertEquals(phones, wrong.state.peers)
        // Focus order exposes confirm + cancel while confirmation is open.
        val confirmControls = tvLinkControls(openedAgain)
        assertEquals(listOf("pair-phone", "confirm-forget:p-1", "cancel-forget"), confirmControls.map { it.id })
        // Modal confirmation disables background pairing control; confirm/cancel stay enabled.
        assertEquals(listOf(false, true, true), confirmControls.map { it.enabled })
        // Explicit confirmation dispatches exact peer effect.
        val confirmed = DefaultTvLinkUiReducer.reduce(openedAgain, TvLinkUiEvent.ConfirmForget("p-1"))
        assertEquals(TvLinkUiPending.FORGET, confirmed.state.pending)
        assertEquals("p-1", (confirmed.effect as TvLinkUiEffect.ForgetPeer).peerId)
    }

    @Test
    fun tv_forget_failure_preserves_peers_and_success_removes_only_exact_peer() {
        val phones = listOf(TvLinkUiPeer("p-1", "Pixel 9"), TvLinkUiPeer("p-2", "Tab"))
        var s = DefaultTvLinkUiReducer.reduce(TvLinkUiState(TvLinkUiRole.TV), TvLinkUiEvent.PeersLoaded(phones)).state
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.RequestForget("p-1")).state
        s = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.ConfirmForget("p-1")).state
        val failed = DefaultTvLinkUiReducer.reduce(s, TvLinkUiEvent.ForgetFinished("p-1", ok = false)).state
        assertEquals(phones, failed.peers)
        assertEquals(TvLinkUiStatus.ERROR, failed.status)
        assertTrue(failed.error!!.contains("phone"))
        assertEquals(TvLinkUiPending.NONE, failed.pending)
        assertNull(failed.forgetConfirmPeerId)
        // Retry confirmation succeeds: only p-1 gone, p-2 stays and remains controllable.
        var retry = DefaultTvLinkUiReducer.reduce(failed, TvLinkUiEvent.RequestForget("p-1")).state
        retry = DefaultTvLinkUiReducer.reduce(retry, TvLinkUiEvent.ConfirmForget("p-1")).state
        val ok = DefaultTvLinkUiReducer.reduce(retry, TvLinkUiEvent.ForgetFinished("p-1", ok = true)).state
        assertEquals(listOf("p-2"), ok.peers.map { it.id })
        assertEquals(TvLinkUiPending.NONE, ok.pending)
        assertNull(ok.error)
        assertEquals(listOf("pair-phone", "forget:p-2"), tvLinkControls(ok).map { it.id })
    }

    @Test
    fun scan_failures_use_documented_codes_not_message_text() {
        assertTrue(classifyScanErrorCode(com.google.mlkit.common.MlKitException.CODE_SCANNER_CANCELLED) is TvLinkScanResult.Cancelled)
        assertTrue(classifyScanErrorCode(com.google.mlkit.common.MlKitException.CANCELLED) is TvLinkScanResult.Cancelled)
        assertTrue(classifyScanErrorCode(200) is TvLinkScanResult.Downloading)
        assertTrue(classifyScanErrorCode(com.google.mlkit.common.MlKitException.CODE_SCANNER_UNAVAILABLE) is TvLinkScanResult.Downloading)
        assertTrue(classifyScanErrorCode(com.google.mlkit.common.MlKitException.UNAVAILABLE) is TvLinkScanResult.Unavailable)
        assertTrue(classifyScanErrorCode(com.google.mlkit.common.MlKitException.NETWORK_ISSUE) is TvLinkScanResult.Unavailable)
        assertTrue(classifyScanErrorCode(com.google.mlkit.common.MlKitException.CODE_SCANNER_GOOGLE_PLAY_SERVICES_VERSION_TOO_OLD) is TvLinkScanResult.Unavailable)
        assertTrue(classifyScanErrorCode(null) is TvLinkScanResult.Unavailable)
        // Message text that merely mentions downloading must not change the outcome.
        assertTrue(classifyScanFailure(RuntimeException("module download")) is TvLinkScanResult.Unavailable)
    }
}
