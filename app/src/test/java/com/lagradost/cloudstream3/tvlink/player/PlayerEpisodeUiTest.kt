package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerEpisodeUiTest {
    @Test
    fun episode_nav_line_prefers_notice_finding_then_countdown() {
        val base = PlayerRemoteView(visible = true, active = true)
        assertNull(PlayerMediaText.episodeNavLine(base))
        assertEquals(
            "Next: S1:E3 in 7",
            PlayerMediaText.episodeNavLine(base.copy(nextTitle = "S1:E3", countdownSeconds = 7)),
        )
        assertEquals(
            "Next: E3 in 10",
            PlayerMediaText.episodeNavLine(base.copy(nextTitle = "E3", countdownSeconds = 10)),
        )
        assertEquals(
            "Next: next episode in 2",
            PlayerMediaText.episodeNavLine(base.copy(countdownSeconds = 2)),
        )
        assertEquals(
            "Finding S1:E3...",
            PlayerMediaText.episodeNavLine(base.copy(findingTitle = "Finding S1:E3...", countdownSeconds = 9)),
        )
        assertEquals(
            EPISODE_UNREACHABLE_TEXT,
            PlayerMediaText.episodeNavLine(base.copy(episodeNotice = EPISODE_UNREACHABLE_TEXT)),
        )
        // Cancel/Play now hides the countdown row and line immediately on the phone.
        val countdown = base.copy(countdownSeconds = 9, pendingEpisodeAction = null)
        assertTrue(PlayerMediaText.showCountdownRow(countdown))
        assertFalse(PlayerMediaText.showCountdownRow(
            countdown.copy(pendingEpisodeAction = com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.cancel),
        ))
        assertFalse(PlayerMediaText.showCountdownRow(
            countdown.copy(pendingEpisodeAction = com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.playNow),
        ))
        assertNull(PlayerMediaText.episodeNavLine(
            countdown.copy(pendingEpisodeAction = com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.cancel),
        ))
    }

    @Test
    fun episode_actions_are_gated_and_labels_match_sheet() {
        val base = PlayerRemoteView(visible = true, active = true)
        assertTrue(PlayerMediaText.canEpisodeAction(base))
        assertFalse(PlayerMediaText.canEpisodeAction(base.copy(reconnecting = true)))
        assertFalse(PlayerMediaText.canEpisodeAction(base.copy(pendingEpisodeAction = com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction.next)))
        assertEquals("Play now", PlayerMediaText.PLAY_NOW)
        assertEquals("Cancel", PlayerMediaText.CANCEL)
        assertEquals("Previous", PlayerMediaText.PREVIOUS)
        assertEquals("Next", PlayerMediaText.NEXT)
    }
}
