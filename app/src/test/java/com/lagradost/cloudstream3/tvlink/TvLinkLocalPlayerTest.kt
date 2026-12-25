package com.lagradost.cloudstream3.tvlink

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkLocalPlayerTest {
    private val host = Any()
    private val player = Any()

    @After
    fun tearDown() = TvLinkLocalPlayer.resetForTest()

    @Test
    fun local_player_presence_is_owned_per_activity_and_returns_when_closed() {
        assertFalse(TvLinkLocalPlayer.open.value)
        TvLinkLocalPlayer.onPlayerOpened(host, player)
        assertTrue(TvLinkLocalPlayer.open.value)
        TvLinkLocalPlayer.onPlayerClosed(host, player)
        assertFalse(TvLinkLocalPlayer.open.value)
        TvLinkLocalPlayer.onPlayerOpened(host, player)
        TvLinkLocalPlayer.clearHost(host)
        assertFalse(TvLinkLocalPlayer.open.value)
    }
}
