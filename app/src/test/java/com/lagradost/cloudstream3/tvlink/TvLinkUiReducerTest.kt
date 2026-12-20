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
