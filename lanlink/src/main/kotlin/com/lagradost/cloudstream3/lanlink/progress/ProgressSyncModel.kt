package com.lagradost.cloudstream3.lanlink.progress

import kotlin.math.abs
import kotlinx.serialization.Serializable

/**
 * Pure sync model for Continue Watching cards and episode positions. No Android/CloudStream
 * dependencies; the app adapts DataStore rows and exact identity matching into these records.
 * Keys are opaque stable identities owned by the adapter and are never logged.
 */
@Serializable
data class CardRecord(
    val cardKey: String,
    val episodeKey: String?,
    val timeMs: Long,
    val finishedRemoved: Boolean = false,
) {
    override fun toString(): String =
        "CardRecord(hasCardKey=${cardKey.isNotEmpty()}, hasEpisodeKey=${episodeKey != null}, " +
            "timeMs=$timeMs, finishedRemoved=$finishedRemoved)"
}

@Serializable
data class PositionRecord(
    val episodeKey: String,
    val positionMs: Long,
    val durationMs: Long,
    val timeMs: Long,
    val dated: Boolean = true,
) {
    override fun toString(): String =
        "PositionRecord(hasEpisodeKey=${episodeKey.isNotEmpty()}, positionMs=$positionMs, " +
            "durationMs=$durationMs, timed=$dated)"
}

sealed interface ProgressRemoteEntry {
    data class Card(val record: CardRecord) : ProgressRemoteEntry
    data class Position(val record: PositionRecord) : ProgressRemoteEntry
}

data class ProgressSummaryItem(
    val keyHash: Long,
    val timeMs: Long,
)

data class ProgressScopeLimits(
    val maxCards: Int = 100,
    val maxPositions: Int = 300,
    val syncInstalledAtMs: Long = 0L,
)

data class ProgressSnapshot(
    val cards: List<CardRecord> = emptyList(),
    val positions: List<PositionRecord> = emptyList(),
)

/** Measured peer clock offset: peerClock - localClock at the same instant. */
fun progressClockOffset(peerSentAtMs: Long, localReceivedAtMs: Long): Long =
    peerSentAtMs - localReceivedAtMs

/** Converts a remote timestamp by subtracting the measured offset; future times clamp to now. */
fun progressConvertRemoteTime(remoteTimeMs: Long, peerOffsetMs: Long, localNowMs: Long): Long =
    (remoteTimeMs - peerOffsetMs).coerceAtMost(localNowMs)

@Serializable
data class ProgressSyncState(
    val cards: Map<String, CardRecord> = emptyMap(),
    val positions: Map<String, PositionRecord> = emptyMap(),
    /** Hand-removed cards: local only, never sent. Value is local wall-clock removal time. */
    val manualRemoved: Map<String, Long> = emptyMap(),
    val deferredCards: Map<String, CardRecord> = emptyMap(),
    val deferredPositions: Map<String, PositionRecord> = emptyMap(),
    val activeCardKey: String? = null,
    val activeEpisodeKey: String? = null,
) {
    override fun toString(): String =
        "ProgressSyncState(cards=${cards.size}, positions=${positions.size}, " +
            "manualRemoved=${manualRemoved.size}, deferredCards=${deferredCards.size}, " +
            "deferredPositions=${deferredPositions.size}, active=${activeCardKey != null || activeEpisodeKey != null})"

    fun setActive(cardKey: String?, episodeKey: String?): ProgressSyncState =
        copy(activeCardKey = cardKey, activeEpisodeKey = episodeKey)

    /** Applies deferred remote entries now that the local player for that title closed. */
    fun clearActive(): ProgressSyncState {
        if (activeCardKey == null && activeEpisodeKey == null &&
            deferredCards.isEmpty() && deferredPositions.isEmpty()
        ) return this
        var next = copy(
            activeCardKey = null,
            activeEpisodeKey = null,
            deferredCards = emptyMap(),
            deferredPositions = emptyMap(),
        )
        deferredCards.values.forEach { next = next.applyCardInternal(it) }
        deferredPositions.values.forEach { next = next.applyPositionInternal(it) }
        return next
    }

    fun localPosition(
        episodeKey: String,
        positionMs: Long,
        durationMs: Long,
        timeMs: Long,
        dated: Boolean = true,
    ): ProgressSyncState {
        val incoming = PositionRecord(
            episodeKey = episodeKey,
            positionMs = positionMs.coerceAtLeast(0L),
            durationMs = durationMs.coerceAtLeast(0L),
            timeMs = if (dated) timeMs else 0L,
            dated = dated,
        )
        val next = if (dated) incoming else (mergePosition(positions[episodeKey], incoming) ?: incoming)
        return copy(positions = positions + (episodeKey to next))
    }

    fun localResume(cardKey: String, episodeKey: String, timeMs: Long): ProgressSyncState {
        val incoming = CardRecord(cardKey, episodeKey, timeMs, finishedRemoved = false)
        return copy(
            cards = cards + (cardKey to incoming),
            manualRemoved = manualRemoved - cardKey,
        )
    }

    fun localFinishRemove(cardKey: String, timeMs: Long): ProgressSyncState {
        val incoming = CardRecord(cardKey, null, timeMs, finishedRemoved = true)
        return copy(
            cards = cards + (cardKey to incoming),
            manualRemoved = manualRemoved - cardKey,
        )
    }

    fun localManualRemove(cardKey: String, timeMs: Long): ProgressSyncState =
        copy(
            cards = cards - cardKey,
            manualRemoved = manualRemoved + (cardKey to timeMs),
        )

    fun localManualRemoveAll(cardKeys: Collection<String>, timeMs: Long): ProgressSyncState {
        if (cardKeys.isEmpty()) return this
        return copy(
            cards = cards - cardKeys.toSet(),
            manualRemoved = manualRemoved + cardKeys.associateWith { timeMs },
        )
    }

    fun applyRemote(entry: ProgressRemoteEntry): ProgressSyncState = when (entry) {
        is ProgressRemoteEntry.Card -> applyCard(entry.record)
        is ProgressRemoteEntry.Position -> applyPosition(entry.record)
    }

    fun applyRemote(entries: Iterable<ProgressRemoteEntry>): ProgressSyncState {
        var next = this
        for (entry in entries) next = next.applyRemote(entry)
        return next
    }

    private fun applyCard(record: CardRecord): ProgressSyncState {
        if (record.cardKey == activeCardKey ||
            (record.episodeKey != null && record.episodeKey == activeEpisodeKey)
        ) {
            val merged = mergeCard(deferredCards[record.cardKey], record) ?: return this
            return copy(deferredCards = deferredCards + (record.cardKey to merged))
        }
        return applyCardInternal(record)
    }

    private fun applyCardInternal(record: CardRecord): ProgressSyncState {
        var manual = manualRemoved
        val removedAt = manual[record.cardKey]
        if (removedAt != null) {
            if (record.timeMs <= removedAt) return this
            manual = manual - record.cardKey
        }
        val merged = mergeCard(cards[record.cardKey], record) ?: return this
        return copy(
            cards = cards + (record.cardKey to merged),
            manualRemoved = manual,
        )
    }

    private fun applyPosition(record: PositionRecord): ProgressSyncState {
        if (record.episodeKey == activeEpisodeKey) {
            val merged = mergePosition(deferredPositions[record.episodeKey], record) ?: return this
            return copy(deferredPositions = deferredPositions + (record.episodeKey to merged))
        }
        return applyPositionInternal(record)
    }

    private fun applyPositionInternal(record: PositionRecord): ProgressSyncState {
        val merged = mergePosition(positions[record.episodeKey], record) ?: return this
        return copy(positions = positions + (record.episodeKey to merged))
    }

    fun snapshot(limits: ProgressScopeLimits): ProgressSnapshot {
        val selectedCards = cards.values
            .sortedWith(compareByDescending<CardRecord> { it.timeMs }.thenBy { it.cardKey })
            .take(limits.maxCards.coerceAtLeast(0))
        val cardEpisodes = selectedCards
            .asSequence()
            .filter { !it.finishedRemoved }
            .mapNotNull { it.episodeKey }
            .distinct()
            .toList()
        val cardPositions = cardEpisodes.mapNotNull { positions[it] }
        val remaining = (limits.maxPositions - cardPositions.size).coerceAtLeast(0)
        val cardEpisodeSet = cardEpisodes.toHashSet()
        val recentDated = positions.values
            .asSequence()
            .filter { it.dated && it.timeMs >= limits.syncInstalledAtMs && it.episodeKey !in cardEpisodeSet }
            .sortedWith(compareByDescending<PositionRecord> { it.timeMs }.thenBy { it.episodeKey })
            .take(remaining)
            .toList()
        val selectedPositions = (cardPositions + recentDated)
            .sortedWith(
                compareByDescending<PositionRecord> { if (it.dated) it.timeMs else Long.MIN_VALUE }
                    .thenBy { it.episodeKey },
            )
            .take(limits.maxPositions.coerceAtLeast(0))
        return ProgressSnapshot(selectedCards, selectedPositions)
    }

    private fun mergePosition(local: PositionRecord?, incoming: PositionRecord): PositionRecord? {
        if (local == null) return incoming
        if (!incoming.dated) {
            if (local.dated) return local
            val farther = incoming.positionMs > local.positionMs ||
                (incoming.positionMs == local.positionMs && incoming.durationMs > local.durationMs)
            return if (farther) incoming else local
        }
        if (!local.dated) {
            // A finished undated value (upstream's next-episode threshold) yields to any dated viewing.
            val finished = local.durationMs > 0L && local.positionMs * 100L / local.durationMs >= FINISHED_PERCENT
            return if (!finished && local.positionMs > incoming.positionMs) local else incoming
        }
        val diff = incoming.timeMs - local.timeMs
        if (abs(diff) <= EQUAL_WINDOW_MS) {
            val farther = incoming.positionMs > local.positionMs ||
                (incoming.positionMs == local.positionMs && incoming.durationMs > local.durationMs)
            return if (farther) incoming else local
        }
        return if (diff > 0L) incoming else local
    }

    private fun mergeCard(local: CardRecord?, incoming: CardRecord): CardRecord? {
        if (local == null) return incoming
        val diff = incoming.timeMs - local.timeMs
        // Within the tolerance the times only differ by clock-conversion error: same content keeps the
        // local record untouched (no time rewrite, so no ping-pong); other content uses the tie-break.
        if (abs(diff) > EQUAL_WINDOW_MS) return if (diff > 0L) incoming else local
        if (incoming.finishedRemoved == local.finishedRemoved && incoming.episodeKey == local.episodeKey) return local
        if (incoming.finishedRemoved != local.finishedRemoved) {
            return if (!incoming.finishedRemoved) incoming else local
        }
        val incomingKey = incoming.episodeKey ?: ""
        val localKey = local.episodeKey ?: ""
        return if (incomingKey.compareTo(localKey) > 0) incoming else local
    }

    companion object {
        const val EQUAL_WINDOW_MS = 2_000L
        const val FINISHED_PERCENT = 90L // = upstream NEXT_WATCH_EPISODE_PERCENTAGE
    }
}

object ProgressSync {
    fun keyHash(kind: String, key: String): Long =
        hash64(kind + "|" + key)

    fun cardKeyHash(cardKey: String): Long = keyHash("C", cardKey)
    fun positionKeyHash(episodeKey: String): Long = keyHash("P", episodeKey)

    private fun hash64(value: String): Long {
        var hash = -0x340d631b7bdddcdbL // FNV offset basis 0xcbf29ce484222325
        val bytes = value.toByteArray(Charsets.UTF_8)
        for (byte in bytes) {
            hash = hash xor (byte.toLong() and 0xffL)
            hash *= 0x100000001b3L
        }
        return hash
    }

    fun summary(snapshot: ProgressSnapshot): List<ProgressSummaryItem> {
        val items = ArrayList<ProgressSummaryItem>(snapshot.cards.size + snapshot.positions.size)
        snapshot.cards.forEach { card ->
            items += ProgressSummaryItem(cardKeyHash(card.cardKey), card.timeMs)
        }
        snapshot.positions.forEach { pos ->
            items += ProgressSummaryItem(positionKeyHash(pos.episodeKey), if (pos.dated) pos.timeMs else -1L)
        }
        items.sortBy { it.keyHash }
        return items
    }

    /**
     * Key hashes the receiver wants the peer to send (newer, missing, or needing a farther
     * compare). [peerOffsetMs] was measured by the session clock exchange; remote summary times
     * are converted before comparing.
     */
    fun requests(
        localSnapshot: ProgressSnapshot,
        remoteSummary: List<ProgressSummaryItem>,
        peerOffsetMs: Long,
        localNowMs: Long,
    ): Set<Long> {
        val localTimes = HashMap<Long, Long>(localSnapshot.cards.size + localSnapshot.positions.size)
        localSnapshot.cards.forEach { localTimes[cardKeyHash(it.cardKey)] = it.timeMs }
        localSnapshot.positions.forEach {
            localTimes[positionKeyHash(it.episodeKey)] = if (it.dated) it.timeMs else -1L
        }
        val requests = LinkedHashSet<Long>()
        for (remote in remoteSummary) {
            val localTime = localTimes[remote.keyHash]
            if (localTime == null) {
                requests += remote.keyHash
                continue
            }
            if (remote.timeMs < 0L) {
                // Undated remote: only ask against another undated value to compare which is farther.
                if (localTime < 0L) requests += remote.keyHash
                continue
            }
            val remoteTime = progressConvertRemoteTime(remote.timeMs, peerOffsetMs, localNowMs)
            if (localTime < 0L) {
                // Remote is dated against local undated: need value to apply farther-undated safety.
                requests += remote.keyHash
                continue
            }
            // Only clearly newer (beyond the conversion tolerance) needs the value: idle devices exchange nothing.
            if (remoteTime > localTime + ProgressSyncState.EQUAL_WINDOW_MS) {
                requests += remote.keyHash
            }
        }
        return requests
    }

    fun entriesForHashes(snapshot: ProgressSnapshot, hashes: Set<Long>): List<ProgressRemoteEntry> {
        if (hashes.isEmpty()) return emptyList()
        val out = ArrayList<ProgressRemoteEntry>()
        snapshot.cards.forEach { card ->
            if (cardKeyHash(card.cardKey) in hashes) out += ProgressRemoteEntry.Card(card)
        }
        snapshot.positions.forEach { pos ->
            if (positionKeyHash(pos.episodeKey) in hashes) out += ProgressRemoteEntry.Position(pos)
        }
        return out
    }

    fun summaryPages(items: List<ProgressSummaryItem>, maxItems: Int): List<List<ProgressSummaryItem>> {
        require(maxItems > 0) { "maxItems must be positive" }
        return items.chunked(maxItems)
    }

    fun entryPages(
        entries: List<ProgressRemoteEntry>,
        maxEntries: Int,
    ): List<List<ProgressRemoteEntry>> {
        require(maxEntries > 0) { "maxEntries must be positive" }
        return entries.chunked(maxEntries)
    }
}
