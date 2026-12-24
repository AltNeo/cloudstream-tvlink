package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingCoreTest {
    private val profile = ProfileSnapshot(1, "Phone Profile")
    private val phoneA = CwLivePhone("peer-a", "token-a", 1L, "Phone A", 10L, true)
    private val phoneB = CwLivePhone("peer-b", "token-b", 2L, "Phone B", 20L, true)
    private val phoneAnew = CwLivePhone("peer-a", "token-a2", 3L, "Phone A", 30L, true)

    private fun request(id: String = "cw-1", parentId: Int = 2001, episode: Int = 2) =
        ContinueWatchingRequest(
            requestId = id,
            apiName = "Provider",
            url = "https://media.example/watch/show",
            name = "Show",
            type = WireMediaType.TvSeries,
            parentId = parentId,
            episodeId = 3000 + episode,
            episode = episode,
            season = 1,
            positionMs = 10_000L,
            durationMs = 300_000L,
        )

    private fun receipt(
        core: ContinueWatchingCore,
        req: ContinueWatchingRequest,
        handoffId: String,
        peer: String = "peer-a",
        token: String = "token-a",
        gen: Long = 1L,
        profileSnapshot: ProfileSnapshot? = profile,
        headerId: Int = req.parentId,
        episodeParentId: Int = req.parentId,
        episodeId: Int = req.episodeId,
        episode: Int = req.episode,
        season: Int? = req.season,
    ): Boolean = core.acceptHandoffReceipt(
        peer, token, gen, handoffId, req.requestId,
        headerId, episodeParentId, episodeId, episode, season, profileSnapshot,
    )

    private fun beforeWrite(
        core: ContinueWatchingCore,
        req: ContinueWatchingRequest,
        handoffId: String,
        peer: String = "peer-a",
        token: String = "token-a",
        gen: Long = 1L,
        profileSnapshot: ProfileSnapshot? = profile,
        headerId: Int = req.parentId,
        episodeParentId: Int = req.parentId,
        episodeId: Int = req.episodeId,
        episode: Int = req.episode,
        season: Int? = req.season,
    ): Boolean = core.checkBeforeWrite(
        peer, token, gen, handoffId, req.requestId,
        headerId, episodeParentId, episodeId, episode, season, profileSnapshot,
    )

    private fun claim(
        core: ContinueWatchingCore,
        req: ContinueWatchingRequest,
        handoffId: String,
        peer: String = "peer-a",
        token: String = "token-a",
        gen: Long = 1L,
        profileSnapshot: ProfileSnapshot? = profile,
        headerId: Int = req.parentId,
        episodeParentId: Int = req.parentId,
        episodeId: Int = req.episodeId,
        episode: Int = req.episode,
        season: Int? = req.season,
    ): Boolean = core.claimNavigation(
        peer, token, gen, handoffId, req.requestId,
        headerId, episodeParentId, episodeId, episode, season, profileSnapshot,
    )

    @Test
    fun selection_prefers_last_sender_if_connected_else_most_recent_deterministic() {
        val core = ContinueWatchingCore()
        assertEquals(phoneB, core.selectPhone(2001, listOf(phoneA, phoneB)))
        core.noteAcceptedSender(2001, "peer-a")
        assertEquals(phoneA, core.selectPhone(2001, listOf(phoneA, phoneB)))
        assertEquals(phoneAnew, core.selectPhone(2001, listOf(phoneA, phoneAnew, phoneB)))
        assertNull(core.selectPhone(2001, listOf(phoneB.copy(playGranted = false))))
        val tie1 = CwLivePhone("peer-z", "token-z", 1L, "Z", 5L, true)
        val tie2 = CwLivePhone("peer-a", "token-a", 1L, "A", 5L, true)
        assertEquals(tie1, ContinueWatchingCore().selectPhone(2001, listOf(tie2, tie1)))
    }

    @Test
    fun receipt_beforewrite_and_claim_fences_reject_cancel_replace_profile_and_replay() {
        val core = ContinueWatchingCore()
        val req = request()
        core.begin(req, phoneA, profile, 1_000L)
        assertFalse(receipt(core, req, "h-1", profileSnapshot = profile.copy(profileName = "Other")))
        assertFalse(receipt(core, req, "h-1", peer = "peer-b", token = "token-b", gen = 2L))
        assertFalse(receipt(core, req, "h-1", headerId = 9999))
        assertFalse(receipt(core, req, "h-1", episodeParentId = 9999))
        assertFalse(receipt(core, req, "h-1", episodeId = 3999))
        assertFalse(receipt(core, req, "h-1", episode = 9))
        assertFalse(receipt(core, req, "h-1", season = 9))
        assertTrue(receipt(core, req, "h-1"))
        // Duplicate/new Handoff id with same correlation cannot bind or launch again.
        assertFalse(receipt(core, req, "h-2"))
        assertTrue(beforeWrite(core, req, "h-1"))
        assertFalse(beforeWrite(core, req, "h-2"))
        assertFalse(beforeWrite(core, req, "h-1", episodeId = 3999))

        // Cancel before final navigation stops before-write and final claim/launch.
        val cancelled = core.cancelUser("cw-1")
        assertNotNull(cancelled)
        assertFalse(beforeWrite(core, req, "h-1"))
        assertFalse(claim(core, req, "h-1"))
        assertNull(core.pendingForTest())
    }

    @Test
    fun replacement_cancels_old_and_claim_is_atomic_once() {
        val core = ContinueWatchingCore()
        val old = request(id = "cw-old")
        val new = request(id = "cw-new")
        core.begin(old, phoneA, profile, 0L)
        assertTrue(receipt(core, old, "h-old"))
        val start = core.begin(new, phoneB, profile, 10L)
        assertEquals("cw-old", start.replaced?.requestId)
        assertFalse(claim(core, old, "h-old"))
        assertFalse(receipt(core, old, "h-old"))
        assertTrue(receipt(core, new, "h-new", peer = "peer-b", token = "token-b", gen = 2L))
        assertTrue(claim(core, new, "h-new", peer = "peer-b", token = "token-b", gen = 2L))
        assertFalse(claim(core, new, "h-new", peer = "peer-b", token = "token-b", gen = 2L))
        assertTrue(core.isClosedForTest("cw-new"))
        assertFalse(receipt(core, new, "h-other", peer = "peer-b", token = "token-b", gen = 2L))
    }

    @Test
    fun timeout_old_phone_results_session_profile_and_text_are_exact() {
        val core = ContinueWatchingCore()
        val req = request()
        core.begin(req, phoneA, profile, 0L)
        assertNull(core.expire(59_999L))
        assertEquals("cw-1", core.expire(60_000L)?.requestId)
        assertFalse(claim(core, req, "h-1"))
        assertEquals(
            "Your phone didn't answer. Open CloudStream on your phone and try again.",
            ContinueWatchingText.forResult(ContinueWatchingResultCode.resolve_failed),
        )
        assertEquals("Your phone doesn't have the extension for this title", ContinueWatchingText.MISSING_EXTENSION)
        assertEquals("Couldn't find this episode on your phone", ContinueWatchingText.EPISODE_NOT_FOUND)
        assertEquals("Asking Phone A to open this…", ContinueWatchingText.asking("Phone A"))

        val req2 = request(id = "cw-2")
        core.begin(req2, phoneA, profile, 0L)
        val outcome = core.recordResult("peer-a", "token-a", 1L, ContinueWatchingResult("cw-2", ContinueWatchingResultCode.missing_extension))
        assertEquals(ContinueWatchingResultCode.missing_extension, outcome?.code)
        assertNull(core.recordResult("peer-a", "token-a", 1L, ContinueWatchingResult("cw-2", ContinueWatchingResultCode.missing_extension)))
        assertFalse(receipt(core, req2, "h-late"))

        core.begin(request(id = "cw-3"), phoneA, profile, 0L)
        assertNotNull(core.cancelForSession("peer-a", "token-a", 1L))
        core.begin(request(id = "cw-4"), phoneA, profile, 0L)
        assertNull(core.cancelForProfile("peer-a", "token-a", 1L, profile))
        assertNotNull(core.cancelForProfile("peer-a", "token-a", 1L, profile.copy(profileName = "Other")))
    }
}
