package com.lagradost.cloudstream3.lanlink.progress

import java.util.Random
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reference model written independently from the implementation: plain maps and its own merge
 * functions. Each seed drives both the real pure model (with paging, duplicates and dropped pages)
 * and this reference model with the same local operations.
 */
class ProgressSyncRandomizedTest {
    private data class RefCard(val episodeKey: String?, val timeMs: Long, val finishedRemoved: Boolean)
    private data class RefPos(val positionMs: Long, val durationMs: Long, val timeMs: Long, val dated: Boolean)

    private class RefDevice(var skewMs: Long) {
        val cards = HashMap<String, RefCard>()
        val positions = HashMap<String, RefPos>()
        val manualRemoved = HashMap<String, Long>()
        val deferredCards = HashMap<String, RefCard>()
        val deferredPositions = HashMap<String, RefPos>()
        var activeCard: String? = null
        var activeEpisode: String? = null

        fun localNow(trueNow: Long): Long = trueNow + skewMs

        fun localPosition(ep: String, pos: Long, dur: Long, now: Long, dated: Boolean) {
            positions[ep] = mergePos(positions[ep], RefPos(pos, dur, if (dated) now else 0L, dated))!!
        }

        fun localResume(card: String, ep: String, now: Long) {
            cards[card] = mergeCard(cards[card], RefCard(ep, now, false))!!
            manualRemoved.remove(card)
        }

        fun localFinishRemove(card: String, now: Long) {
            cards[card] = mergeCard(cards[card], RefCard(null, now, true))!!
            manualRemoved.remove(card)
        }

        fun localManualRemove(card: String, now: Long) {
            cards.remove(card)
            manualRemoved[card] = now
        }

        fun applyCard(card: String, value: RefCard) {
            if (card == activeCard || (value.episodeKey != null && value.episodeKey == activeEpisode)) {
                deferredCards[card] = mergeCard(deferredCards[card], value)!!
                return
            }
            val removed = manualRemoved[card]
            if (removed != null) {
                if (value.timeMs <= removed) return
                manualRemoved.remove(card)
            }
            cards[card] = mergeCard(cards[card], value)!!
        }

        fun applyPos(ep: String, value: RefPos) {
            if (ep == activeEpisode) {
                deferredPositions[ep] = mergePos(deferredPositions[ep], value)!!
                return
            }
            positions[ep] = mergePos(positions[ep], value)!!
        }

        fun clearActive() {
            activeCard = null
            activeEpisode = null
            val cardsPending = deferredCards.toMap()
            val posPending = deferredPositions.toMap()
            deferredCards.clear()
            deferredPositions.clear()
            cardsPending.forEach { (k, v) -> applyCard(k, v) }
            posPending.forEach { (k, v) -> applyPos(k, v) }
        }

        fun remoteTime(remoteSkew: Long, timeMs: Long, trueNow: Long): Long =
            minOf(localNow(trueNow), timeMs - (remoteSkew - skewMs))

        fun mergePos(local: RefPos?, incoming: RefPos): RefPos? {
            if (local == null) return incoming
            if (!incoming.dated) {
                if (local.dated) return local
                val farther = incoming.positionMs > local.positionMs ||
                    (incoming.positionMs == local.positionMs && incoming.durationMs > local.durationMs)
                return if (farther) incoming else local
            }
            if (!local.dated) {
                val finished = local.durationMs > 0L && local.positionMs * 100L / local.durationMs >= 90L
                return if (!finished && local.positionMs > incoming.positionMs) local else incoming
            }
            val diff = incoming.timeMs - local.timeMs
            if (abs(diff) <= 2_000L) {
                val farther = incoming.positionMs > local.positionMs ||
                    (incoming.positionMs == local.positionMs && incoming.durationMs > local.durationMs)
                return if (farther) incoming else local
            }
            return if (diff > 0L) incoming else local
        }

        fun mergeCard(local: RefCard?, incoming: RefCard): RefCard? {
            if (local == null) return incoming
            val diff = incoming.timeMs - local.timeMs
            if (abs(diff) > 2_000L) return if (diff > 0L) incoming else local
            if (incoming.finishedRemoved == local.finishedRemoved && incoming.episodeKey == local.episodeKey) return local
            if (incoming.finishedRemoved != local.finishedRemoved) {
                return if (!incoming.finishedRemoved) incoming else local
            }
            val cmp = (incoming.episodeKey ?: "").compareTo(local.episodeKey ?: "")
            return if (cmp > 0) incoming else local
        }
    }

    private class ImplDevice(var skewMs: Long, var state: ProgressSyncState = ProgressSyncState()) {
        fun localNow(trueNow: Long): Long = trueNow + skewMs
        fun visibleCards() = state.cards.values
            .filter { !it.finishedRemoved }
            .associate { it.cardKey to it.episodeKey }
        fun visiblePositions() = state.positions.mapValues { (_, p) -> p.positionMs to p.durationMs }
    }

    private fun convertEntry(entry: ProgressRemoteEntry, offset: Long, localNow: Long): ProgressRemoteEntry =
        when (entry) {
            is ProgressRemoteEntry.Card -> ProgressRemoteEntry.Card(
                entry.record.copy(
                    timeMs = progressConvertRemoteTime(entry.record.timeMs, offset, localNow),
                )
            )
            is ProgressRemoteEntry.Position -> ProgressRemoteEntry.Position(
                if (!entry.record.dated) entry.record else entry.record.copy(
                    timeMs = progressConvertRemoteTime(entry.record.timeMs, offset, localNow),
                )
            )
        }

    private val limits = ProgressScopeLimits(
        maxCards = 100,
        maxPositions = 300,
        syncInstalledAtMs = Long.MIN_VALUE,
    )

    private fun implSync(
        a: ImplDevice,
        b: ImplDevice,
        trueNow: Long,
        rng: Random,
        dirtyPages: Boolean,
    ) {
        val aNow = a.localNow(trueNow)
        val bNow = b.localNow(trueNow)
        // One clock exchange per session.
        val bOnA = progressClockOffset(peerSentAtMs = bNow, localReceivedAtMs = aNow)
        val aOnB = progressClockOffset(peerSentAtMs = aNow, localReceivedAtMs = bNow)
        repeat(3) {
            val aSnapshot = a.state.snapshot(limits)
            val bSnapshot = b.state.snapshot(limits)
            val aSummary = ProgressSync.summary(aSnapshot)
            val bSummary = ProgressSync.summary(bSnapshot)
            val aRequests = ProgressSync.requests(aSnapshot, bSummary, bOnA, aNow)
            val bRequests = ProgressSync.requests(bSnapshot, aSummary, aOnB, bNow)
            val toA = ProgressSync.entriesForHashes(bSnapshot, aRequests)
            val toB = ProgressSync.entriesForHashes(aSnapshot, bRequests)
            fun deliver(device: ImplDevice, entries: List<ProgressRemoteEntry>, offset: Long, localNow: Long) {
                val pages = ProgressSync.entryPages(entries, 2)
                pages.shuffled(rng).forEach { page ->
                    if (dirtyPages && rng.nextInt(5) == 0) return@forEach // lost page
                    page.shuffled(rng).forEach { entry ->
                        val converted = convertEntry(entry, offset, localNow)
                        device.state = device.state.applyRemote(converted)
                        if (dirtyPages && rng.nextInt(6) == 0) {
                            device.state = device.state.applyRemote(converted) // duplicate
                        }
                    }
                }
            }
            deliver(a, toA, bOnA, aNow)
            deliver(b, toB, aOnB, bNow)
        }
    }

    // Mirrors ProgressSync.requests: a dated entry is asked for only when missing, against an undated local
    // value, or clearly newer than the local one (beyond the 2 s conversion tolerance).
    private fun RefDevice.takeCard(k: String, v: RefCard, from: RefDevice, trueNow: Long) {
        val t = remoteTime(from.skewMs, v.timeMs, trueNow)
        val local = cards[k]
        if (local == null || t > local.timeMs + 2_000L) applyCard(k, v.copy(timeMs = t))
    }

    private fun RefDevice.takePos(k: String, v: RefPos, from: RefDevice, trueNow: Long) {
        val local = positions[k]
        val t = if (v.dated) remoteTime(from.skewMs, v.timeMs, trueNow) else 0L
        val ask = when {
            local == null -> true
            !v.dated -> !local.dated
            !local.dated -> true
            else -> t > local.timeMs + 2_000L
        }
        if (ask) applyPos(k, v.copy(timeMs = t))
    }

    private fun refSync(a: RefDevice, b: RefDevice, trueNow: Long) {
        val cardsA = a.cards.toMap()
        val posA = a.positions.toMap()
        val cardsB = b.cards.toMap()
        val posB = b.positions.toMap()
        cardsB.forEach { (k, v) -> a.takeCard(k, v, b, trueNow) }
        posB.forEach { (k, v) -> a.takePos(k, v, b, trueNow) }
        cardsA.forEach { (k, v) -> b.takeCard(k, v, a, trueNow) }
        posA.forEach { (k, v) -> b.takePos(k, v, a, trueNow) }
    }

    @Test
    fun randomized_two_device_model_converges_and_preserves_latest_and_undated_rules() {
        val cardsPool = listOf("C0", "C1", "C2", "C3")
        val episodePool = listOf("E0", "E1", "E2", "E3", "E4", "E5")
        val legacyUndatedPool = listOf("U0", "U1")
        var seedsRun = 0
        val started = System.nanoTime()
        for (seed in 0 until 2000) {
            val rng = Random(seed.toLong() * 7919L + 17L)
            val skewA = rng.nextInt(2_400_001).toLong() - 1_200_000L // includes >10 min offsets
            val skewB = rng.nextInt(2_400_001).toLong() - 1_200_000L
            val a = ImplDevice(skewA)
            val b = ImplDevice(skewB)
            val refA = RefDevice(skewA)
            val refB = RefDevice(skewB)
            var trueNow = 10_000_000L
            val initTrue = trueNow - 5_000L
            // Anchor legacy episodes to cards so their undated positions stay in the 100-card scope.
            a.state = a.state.localResume("UCard0", "U0", a.localNow(initTrue))
                .localResume("UCard1", "U1", a.localNow(initTrue))
            b.state = b.state.localResume("UCard0", "U0", b.localNow(initTrue))
                .localResume("UCard1", "U1", b.localNow(initTrue))
            refA.localResume("UCard0", "U0", refA.localNow(initTrue))
            refA.localResume("UCard1", "U1", refA.localNow(initTrue))
            refB.localResume("UCard0", "U0", refB.localNow(initTrue))
            refB.localResume("UCard1", "U1", refB.localNow(initTrue))
            val latestDated = HashMap<String, Pair<Long, Long>>()
            val maxUndated = HashMap<String, Long>()
            val manualByDevice = listOf(HashMap<String, Long>(), HashMap<String, Long>())
            val manualEver = HashSet<String>()
            val latestViewingByCard = HashMap<String, Long>()
            repeat(14) { step ->
                trueNow += 3_000L + rng.nextInt(2_500)
                val deviceIndex = rng.nextInt(2)
                val dev = if (deviceIndex == 0) a else b
                val ref = if (deviceIndex == 0) refA else refB
                val now = dev.localNow(trueNow)
                when (rng.nextInt(7)) {
                    0, 1 -> {
                        val dur = 300_000L
                        val pos = rng.nextInt(290_000).toLong()
                        val useUndated = rng.nextInt(4) == 0
                        if (useUndated) {
                            val ep = legacyUndatedPool[rng.nextInt(legacyUndatedPool.size)]
                            dev.state = dev.state.localPosition(ep, pos, dur, 0L, dated = false)
                            ref.localPosition(ep, pos, dur, 0L, dated = false)
                            maxUndated[ep] = maxOf(maxUndated[ep] ?: 0L, pos)
                        } else {
                            val ep = episodePool[rng.nextInt(episodePool.size)]
                            dev.state = dev.state.localPosition(ep, pos, dur, now, dated = true)
                            ref.localPosition(ep, pos, dur, now, dated = true)
                            latestDated[ep] = pos to dur
                        }
                    }
                    2, 3, 4 -> {
                        val card = cardsPool[rng.nextInt(cardsPool.size)]
                        val ep = episodePool[rng.nextInt(episodePool.size)]
                        dev.state = dev.state.localResume(card, ep, now)
                        ref.localResume(card, ep, now)
                        latestViewingByCard[card] = trueNow
                    }
                    5 -> {
                        val card = cardsPool[rng.nextInt(cardsPool.size)]
                        dev.state = dev.state.localFinishRemove(card, now)
                        ref.localFinishRemove(card, now)
                    }
                    6 -> {
                        val card = cardsPool[rng.nextInt(cardsPool.size)]
                        dev.state = dev.state.localManualRemove(card, now)
                        ref.localManualRemove(card, now)
                        manualByDevice[deviceIndex][card] = trueNow
                        manualEver += card
                    }
                }
                if (rng.nextInt(6) == 0) {
                    val card = cardsPool[rng.nextInt(cardsPool.size)]
                    val ep = episodePool[rng.nextInt(episodePool.size)]
                    dev.state = dev.state.setActive(card, ep)
                    ref.activeCard = card
                    ref.activeEpisode = ep
                    if (rng.nextInt(2) == 0) {
                        dev.state = dev.state.clearActive()
                        ref.clearActive()
                    }
                }
                if (step == 6) {
                    // Clock jump mid-session: both devices get fresh offsets on the next summary.
                    a.skewMs += 300_000L + rng.nextInt(900_001)
                    refA.skewMs = a.skewMs
                    b.skewMs += 300_000L + rng.nextInt(900_001)
                    refB.skewMs = b.skewMs
                    // A wall-clock jump starts a new epoch; latest-viewing assertions apply to
                    // saves recorded in the new epoch (convergence/reference still cover all).
                    latestDated.clear()
                    manualByDevice.forEach { it.clear() }
                }
                if (step == 4 || step == 9) {
                    implSync(a, b, trueNow, rng, dirtyPages = false)
                    refSync(refA, refB, trueNow)
                }
            }
            a.state = a.state.clearActive()
            b.state = b.state.clearActive()
            refA.clearActive()
            refB.clearActive()
            implSync(a, b, trueNow + 1000L, rng, dirtyPages = true)
            implSync(a, b, trueNow + 2000L, rng, dirtyPages = false)
            refSync(refA, refB, trueNow + 2000L)
            refSync(refA, refB, trueNow + 2000L)

            // Hand-removal is deliberately local-only, so a removed card may differ across
            // devices; every non-tombstoned card and every position must converge.
            val aCards = a.visibleCards()
            val bCards = b.visibleCards()
            for (card in (aCards.keys + bCards.keys)) {
                val manuallyRemoved = card in manualEver
                // Two viewings of one card within the 2 s clock tolerance are not told apart by a time-only
                // summary (idle devices must exchange nothing), so they may legitimately stay different.
                val ta = a.state.cards[card]?.timeMs?.minus(a.skewMs)
                val tb = b.state.cards[card]?.timeMs?.minus(b.skewMs)
                val withinTolerance = ta != null && tb != null && abs(ta - tb) <= 2_500L
                if (!manuallyRemoved && !withinTolerance) {
                    assertEquals("card converges seed=$seed card=$card", aCards[card], bCards[card])
                }
            }
            val tolEps = a.state.positions.keys.filter { ep ->
                val x = a.state.positions[ep]; val y = b.state.positions[ep]
                x != null && y != null && x.dated && y.dated && abs((x.timeMs - a.skewMs) - (y.timeMs - b.skewMs)) <= 2_500L
            }.toSet()
            assertEquals(
                "positions converge seed=$seed",
                a.visiblePositions().filterKeys { it !in tolEps },
                b.visiblePositions().filterKeys { it !in tolEps },
            )
            val refACards = refA.cards.filterValues { !it.finishedRemoved }.mapValues { it.value.episodeKey }
            val refBCards = refB.cards.filterValues { !it.finishedRemoved }.mapValues { it.value.episodeKey }
            assertEquals("cards match reference A seed=$seed", aCards, refACards)
            assertEquals("cards match reference B seed=$seed", bCards, refBCards)
            assertEquals("positions match reference seed=$seed", a.visiblePositions(), refA.positions.mapValues { it.value.positionMs to it.value.durationMs })
            assertEquals("ref positions converge seed=$seed", refA.positions.filterKeys { it !in tolEps }.mapValues { it.value.positionMs to it.value.durationMs }, refB.positions.filterKeys { it !in tolEps }.mapValues { it.value.positionMs to it.value.durationMs })
            for ((ep, expected) in latestDated) {
                if (ep in tolEps) continue
                assertEquals(
                    "latest dated viewing survives seed=$seed ep=$ep",
                    expected,
                    a.visiblePositions()[ep],
                )
            }
            for ((ep, expectedPos) in maxUndated) {
                assertEquals(
                    "farthest undated survives seed=$seed ep=$ep",
                    expectedPos,
                    a.visiblePositions()[ep]?.first,
                )
                assertFalse("undated stays undated seed=$seed ep=$ep", a.state.positions[ep]!!.dated)
            }
            for ((deviceIndex, dev) in listOf(a, b).withIndex()) {
                manualByDevice[deviceIndex].forEach { (card, removedAt) ->
                    val latestViewing = latestViewingByCard[card] ?: Long.MIN_VALUE
                    if (latestViewing <= removedAt) {
                        assertFalse(
                            "manual remove stays absent seed=$seed dev=$deviceIndex card=$card",
                            dev.visibleCards().containsKey(card),
                        )
                    }
                }
            }
            seedsRun++
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(2000, seedsRun)
        assertTrue("2000 seeds must finish in <20s (took ${elapsedMs}ms)", elapsedMs < 20_000L)
    }

    @Test
    fun equal_within_two_seconds_keeps_farther_position_and_dated_never_replaces_farther_undated() {
        val base = 5_000_000L
        val local = ProgressSyncState().localPosition("E", 10_000L, 300_000L, base, dated = true)
        val near = local.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("E", 50_000L, 300_000L, base + 2_000L, true)),
        )
        assertEquals(50_000L, near.positions["E"]?.positionMs)
        val far = local.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("E", 80_000L, 300_000L, base + 500L, true)),
        )
        assertEquals(80_000L, far.positions["E"]?.positionMs)
        val rewind = local.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("E", 0L, 300_000L, base + 2_001L, true)),
        )
        assertEquals("newer dated rewinding to 0 wins", 0L, rewind.positions["E"]?.positionMs)

        val undatedFar = ProgressSyncState().localPosition("U", 120_000L, 300_000L, 0L, dated = false)
        val datedNear = undatedFar.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("U", 10_000L, 300_000L, base, true)),
        )
        assertEquals("dated never replaces farther undated", 120_000L, datedNear.positions["U"]?.positionMs)
        assertFalse(datedNear.positions["U"]!!.dated)
        val dated = ProgressSyncState().localPosition("D", 10_000L, 300_000L, base, dated = true)
        val undatedFarther = dated.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("D", 90_000L, 300_000L, 0L, false)),
        )
        assertEquals("undated never replaces dated", 10_000L, undatedFarther.positions["D"]?.positionMs)
    }

    @Test
    fun duplicate_or_out_of_order_pages_are_idempotent_and_manual_remove_needs_newer_viewing() {
        val base = 8_000_000L
        val source = ProgressSyncState()
            .localResume("C", "E", base)
            .localPosition("E", 40_000L, 300_000L, base)
            .localFinishRemove("F", base)
        val snapshot = source.snapshot(limits)
        val entries = ProgressSync.entriesForHashes(
            snapshot,
            ProgressSync.summary(snapshot).map { it.keyHash }.toSet(),
        )
        val pages = ProgressSync.entryPages(entries, 1)
        var target = ProgressSyncState()
        for (page in pages + pages.reversed()) {
            for (entry in page) target = target.applyRemote(entry)
        }
        assertEquals(source.cards, target.cards)
        assertEquals(source.positions, target.positions)

        var manual = ProgressSyncState().localResume("C", "E", base)
        manual = manual.localManualRemove("C", base + 100L)
        val oldViewing = manual.applyRemote(ProgressRemoteEntry.Card(CardRecord("C", "E2", base + 50L)))
        assertFalse("old remote viewing does not resurrect hand-removed card", oldViewing.cards.containsKey("C"))
        val newerViewing = oldViewing.applyRemote(ProgressRemoteEntry.Card(CardRecord("C", "E3", base + 200L)))
        assertEquals("E3", newerViewing.cards["C"]?.episodeKey)
    }

    @Test
    fun active_player_defers_remote_title_until_close_then_compares_again() {
        val base = 9_000_000L
        var state = ProgressSyncState().localResume("C", "E", base)
            .localPosition("E", 10_000L, 300_000L, base)
            .setActive("C", "E")
        state = state.applyRemote(ProgressRemoteEntry.Card(CardRecord("C", "E2", base + 5_000L)))
        state = state.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("E", 80_000L, 300_000L, base + 5_000L, true)),
        )
        assertEquals("remote does not touch active card", "E", state.cards["C"]?.episodeKey)
        assertEquals("remote does not touch active position", 10_000L, state.positions["E"]?.positionMs)
        state = state.localPosition("E", 20_000L, 300_000L, base + 8_000L)
        state = state.clearActive()
        assertEquals("E2", state.cards["C"]?.episodeKey)
        assertEquals("newer local save on active episode survives", 20_000L, state.positions["E"]?.positionMs)
        var localNewer = ProgressSyncState().localResume("C", "E", base).setActive("C", "E")
        localNewer = localNewer.applyRemote(ProgressRemoteEntry.Card(CardRecord("C", "E2", base + 5_000L)))
        localNewer = localNewer.localResume("C", "E", base + 9_000L).clearActive()
        assertEquals("newer local viewing survives close", "E", localNewer.cards["C"]?.episodeKey)
    }

    @Test
    fun clock_conversion_uses_measured_offset_and_clamps_future() {
        val localNow = 1_000_000L
        val offsetAhead = progressClockOffset(peerSentAtMs = localNow + 600_000L, localReceivedAtMs = localNow)
        assertEquals(600_000L, offsetAhead)
        assertEquals(localNow, progressConvertRemoteTime(localNow + 600_000L, offsetAhead, localNow))
        assertEquals(
            "future after conversion clamps to local now, never rejected",
            localNow,
            progressConvertRemoteTime(localNow + 5_000_000L, offsetAhead, localNow),
        )
        val offsetBehind = progressClockOffset(peerSentAtMs = localNow - 600_000L, localReceivedAtMs = localNow)
        assertEquals(-600_000L, offsetBehind)
        assertEquals(localNow, progressConvertRemoteTime(localNow - 600_000L, offsetBehind, localNow))
    }
    @Test
    fun legacy_untracked_position_is_seeded_undated_and_never_replaced_by_newer_dated_remote() {
        val base = 6_000_000L
        // The adapter seeds a legacy PosDur (farther) as an undated record before merging.
        val seeded = ProgressSyncState().applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("Legacy", 2_400_000L, 3_000_000L, 0L, dated = false)),
        )
        val merged = seeded.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("Legacy", 120_000L, 300_000L, base, dated = true)),
        )
        assertEquals(2_400_000L, merged.positions["Legacy"]?.positionMs)
        assertFalse("legacy untracked position stays undated", merged.positions["Legacy"]!!.dated)
        // An undated incoming value also cannot replace the farther legacy position.
        val second = merged.applyRemote(
            ProgressRemoteEntry.Position(PositionRecord("Legacy", 10_000L, 300_000L, 0L, dated = false)),
        )
        assertEquals(2_400_000L, second.positions["Legacy"]?.positionMs)
    }

    @Test
    fun clock_offset_can_change_mid_session_without_rejecting_or_losing_newer_viewing() {
        val base = 7_000_000L
        val offsetBefore = progressClockOffset(peerSentAtMs = base, localReceivedAtMs = base)
        val oldLocal = base
        val afterJump = base + 500_000L
        val offsetAfter = progressClockOffset(peerSentAtMs = afterJump, localReceivedAtMs = base + 500_000L)
        assertEquals(0L, offsetBefore)
        assertEquals(0L, offsetAfter)
        val converted = progressConvertRemoteTime(afterJump + 10_000L, offsetAfter, base + 500_000L)
        assertEquals(base + 500_000L, converted)
        val clean = ProgressSyncState().localPosition("E", 50_000L, 300_000L, oldLocal, dated = true)
            .applyRemote(
                ProgressRemoteEntry.Position(
                    PositionRecord("E", 30_000L, 300_000L, converted, dated = true),
                ),
            )
        assertEquals(30_000L, clean.positions["E"]?.positionMs)
    }


    @Test
    fun a_finished_undated_position_yields_to_any_dated_one_while_an_unfinished_farther_one_is_kept() {
        // Direct case: watched to the end before sync existed (undated), then rewatched to 1:57 today.
        val finished = ProgressSyncState().localPosition("E", 694_000L, 694_000L, 0L, dated = false)
        val after = finished.applyRemote(ProgressRemoteEntry.Position(PositionRecord("E", 117_000L, 694_000L, 5_000L, true)))
        assertEquals(117_000L, after.positions["E"]?.positionMs)
        assertTrue(after.positions["E"]!!.dated)
        val unfinished = ProgressSyncState().localPosition("E", 400_000L, 694_000L, 0L, dated = false)
        val kept = unfinished.applyRemote(ProgressRemoteEntry.Position(PositionRecord("E", 117_000L, 694_000L, 5_000L, true)))
        assertEquals(400_000L, kept.positions["E"]?.positionMs)
        // Random: implementation and reference model agree for every undated-vs-dated pairing.
        val rng = Random(99)
        repeat(1_000) {
            val dur = 100_000L
            val localPos = rng.nextInt(100_001).toLong()
            val incPos = rng.nextInt(100_001).toLong()
            val impl = ProgressSyncState().localPosition("E", localPos, dur, 0L, dated = false)
                .applyRemote(ProgressRemoteEntry.Position(PositionRecord("E", incPos, dur, 9_000L, true)))
            val ref = RefDevice(0L)
            ref.localPosition("E", localPos, dur, 0L, dated = false)
            ref.applyPos("E", RefPos(incPos, dur, 9_000L, true))
            assertEquals("local=$localPos incoming=$incPos", ref.positions["E"]!!.positionMs, impl.positions["E"]!!.positionMs)
            if (localPos * 100L / dur >= 90L) assertEquals(incPos, impl.positions["E"]!!.positionMs)
        }
    }
}
