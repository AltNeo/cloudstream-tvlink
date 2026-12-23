package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvResumePositionTest {
    private class Store : TvResumePositionStore {
        data class Write(val account: Int, val episodeId: Int, val position: Long, val duration: Long)
        val entries = HashMap<Pair<Int, Int>, PosDur>()
        val writes = mutableListOf<Write>()
        var failRead = false
        var failWrite = false
        override fun read(accountKeyIndex: Int, episodeId: Int): PosDur? {
            if (failRead) throw IllegalStateException("storage read failed")
            return entries[accountKeyIndex to episodeId]
        }
        override fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
            if (failWrite) throw IllegalStateException("storage write failed")
            entries[accountKeyIndex to episodeId] = PosDur(position, duration)
            writes += Write(accountKeyIndex, episodeId, position, duration)
        }
        fun put(account: Int, episodeId: Int, position: Long, duration: Long) {
            entries[account to episodeId] = PosDur(position, duration)
        }
    }

    private fun handoff(start: Long?, duration: Long = 600_000L, episodeId: Int = 1001): Handoff = Handoff(
        id = "h-position",
        leaseGen = 0L,
        profile = ProfileBindingRef(2, 4, "0123456789abcdef0123456789abcdef"),
        header = WireHeader("PlaceholderProvider", "https://media.example/watch", WireMediaType.Movie, "Show", null, 2001),
        episode = WireEpisode(
            headerName = "Show", name = "Episode", poster = null, episode = 1,
            seasonIndex = null, season = null, data = "data", apiName = "PlaceholderProvider",
            id = episodeId, index = 0, position = 0L, duration = duration, isFiller = null,
            tvType = WireMediaType.Movie, parentId = 2001, videoWatchState = WireWatchState.None,
        ),
        links = listOf(WireLink.Direct(
            name = "Direct", source = "PlaceholderProvider", quality = 720,
            headers = emptyMap(), referer = "https://media.example/watch",
            url = "https://media.example/video.mp4", type = WireLinkType.VIDEO, audio = emptyList(),
        )),
        subs = emptyList(),
        preferredLink = 0,
        startPositionMs = start,
    )

    private fun writer(store: Store) = TvResumePositionWriter(store, Dispatchers.Unconfined)

    @Test
    fun phone_ahead_of_no_entry_zero_or_older_tv_position_is_saved_in_bound_profile() = runBlocking {
        val oldSink = TvLinkLog.sink
        val sourceLogs = mutableListOf<String>()
        TvLinkLog.sink = { sourceLogs += it }
        try {
            val none = Store()
            assertTrue(writer(none).apply(handoff(358_000L), 4) { })
            assertEquals(listOf(Store.Write(4, 1001, 358_000L, 600_000L)), none.writes)
            assertEquals(listOf("tvresume source=phone"), sourceLogs)
        } finally { TvLinkLog.sink = oldSink }

        val zero = Store().apply { put(4, 1001, 0L, 600_000L) }
        assertTrue(writer(zero).apply(handoff(358_000L), 4) { })
        assertEquals(358_000L, zero.entries[4 to 1001]?.position)

        val older = Store().apply { put(4, 1001, 100_000L, 600_000L) }
        assertTrue(writer(older).apply(handoff(358_000L), 4) { })
        assertEquals(358_000L, older.entries[4 to 1001]?.position)
        assertEquals(4, older.writes.single().account)
    }

    @Test
    fun tv_ahead_and_invalid_phone_positions_leave_tv_unchanged() = runBlocking {
        val oldSink = TvLinkLog.sink
        val sourceLogs = mutableListOf<String>()
        TvLinkLog.sink = { sourceLogs += it }
        try {
            val tvAhead = Store().apply { put(4, 1001, 566_000L, 600_000L) }
            assertFalse(writer(tvAhead).apply(handoff(358_000L), 4) { })
            assertTrue(tvAhead.writes.isEmpty())
            assertEquals(566_000L, tvAhead.entries[4 to 1001]?.position)
            assertEquals(listOf("tvresume source=tv"), sourceLogs)
            sourceLogs.clear()
            val none = Store()
            assertFalse(writer(none).apply(handoff(0L), 4) { })
            assertEquals(listOf("tvresume source=none"), sourceLogs)
        } finally { TvLinkLog.sink = oldSink }

        val invalid = listOf<Pair<Long?, Long>>(
            null to 600_000L,
            -1L to 600_000L,
            0L to 600_000L,
            600_001L to 600_000L,
            540_000L to 600_000L, // exactly 90%
            541_000L to 600_000L,
        )
        for ((position, duration) in invalid) {
            val store = Store().apply { put(4, 1001, 100_000L, 600_000L) }
            assertFalse("must ignore phone=$position duration=$duration", writer(store).apply(handoff(position, duration), 4) { })
            assertTrue(store.writes.isEmpty())
            assertEquals(100_000L, store.entries[4 to 1001]?.position)
        }
        val justUnder = Store()
        assertTrue(writer(justUnder).apply(handoff(539_999L), 4) { })
    }

    @Test
    fun storage_read_or_write_failure_is_best_effort_and_leaves_playback_usable() {
        val old = TvLinkLog.sink
        val logs = mutableListOf<String>()
        TvLinkLog.sink = { logs += it }
        try {
            val readFail = Store().apply { failRead = true }
            assertFalse(runBlocking { writer(readFail).apply(handoff(358_000L), 4) { } })
            assertTrue(readFail.writes.isEmpty())

            val writeFail = Store().apply { failWrite = true }
            assertFalse(runBlocking { writer(writeFail).apply(handoff(358_000L), 4) { } })
            assertTrue(writeFail.writes.isEmpty())
        } finally { TvLinkLog.sink = old }
        assertEquals(
            listOf(
                "tvresume step=read reason=failed",
                "tvresume source=none",
                "tvresume step=write reason=failed",
                "tvresume source=none",
            ),
            logs,
        )
        assertTrue(logs.none { it.contains("storage") || it.contains("failed") && it.contains("IllegalStateException") })
    }

    @Test
    fun stale_fence_before_write_prevents_save() {
        val store = Store()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                writer(store).apply(handoff(358_000L), 4) { throw IllegalStateException("stale") }
            }
        }
        assertTrue(store.writes.isEmpty())
    }
}
