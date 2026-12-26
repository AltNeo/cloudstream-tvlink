package com.lagradost.cloudstream3.tvlink.progress

import com.lagradost.cloudstream3.lanlink.progress.CardRecord
import com.lagradost.cloudstream3.lanlink.progress.PositionRecord
import com.lagradost.cloudstream3.lanlink.progress.ProgressRemoteEntry
import com.lagradost.cloudstream3.lanlink.progress.ProgressScopeLimits
import com.lagradost.cloudstream3.lanlink.progress.ProgressSnapshot
import com.lagradost.cloudstream3.lanlink.progress.ProgressSummaryItem
import com.lagradost.cloudstream3.lanlink.progress.ProgressSync
import com.lagradost.cloudstream3.lanlink.progress.ProgressSyncState
import com.lagradost.cloudstream3.lanlink.progress.progressClockOffset
import com.lagradost.cloudstream3.lanlink.progress.progressConvertRemoteTime
import com.lagradost.cloudstream3.lanlink.wire.ProgressCardMetaWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressCardWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressClock
import com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressPositionWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryItemWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressWirePager
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * App-side progress sync manager, built as ONE ACTOR: [actor] is a single-thread lane that owns all sync
 * state, persistence and every upstream read/write sync does. Upstream hooks and network callbacks only
 * enqueue primitive values and return; socket sends go to a second lane ([lane]) and never run while
 * state is being changed. Pure merge rules live in :lanlink; this class adapts exact identities,
 * clock exchange, paging, active-player deferral, local-only hand removal, finish syncing, settings
 * gating and local backups.
 */
internal class TvLinkProgressSyncManager(
    private val port: ProgressUpstreamPort,
    private val persistence: ProgressPersistence,
    private val transport: ProgressSyncTransport,
    private val authorizePeer: (String, String) -> Boolean,
    private val isSyncEnabled: (String) -> Boolean = { true },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val log: (String) -> Unit = { progressLog(it) },
    private val actor: ProgressExec = ThreadProgressExec("tvlink-progress-sync"),
    private val lane: ProgressExec = ThreadProgressExec("tvlink-progress-send"),
    private val debounceMs: Long = 2_000L,
    private val retryMs: Long = 5_000L,
    private val homeRefreshMs: Long = 1_500L,
    /** Runs on the actor; the production wiring posts the Home reload to the main thread. */
    private val refreshHome: () -> Unit = {},
) : ProgressHookListener, ProgressSyncTvHook, ProgressSyncPhoneHook {
    private data class SyncSession(
        val peerId: String,
        val token: String,
        val generation: Long,
        val profileKey: String,
        var offsetMs: Long? = null,
        var activated: Boolean = false,
        /** Changes announced per sync round (summary page request count), for the per-merge backup. */
        val announced: HashMap<String, Int> = HashMap(),
        val backedRounds: HashSet<String> = HashSet(),
    )

    private enum class ApplyOutcome { APPLIED, DEFERRED, SKIPPED, IGNORED }

    private data class CardApply(val data: PersistedProgress, val outcome: ApplyOutcome)
    private data class PositionApply(val data: PersistedProgress, val outcome: ApplyOutcome)
    private class PosEvent(val positionMs: Long, val durationMs: Long, val atMs: Long, val account: String?)
    private class RemovalEvent(val finished: Boolean, val atMs: Long, val account: String?)

    // ---- everything below is touched only on [actor] (hence no locks) ----
    private var data: PersistedProgress? = null
    private var loadedProfileKey: String? = null
    private val sessions = LinkedHashMap<String, SyncSession>()
    /** Every live transport session, authorized or not: approval/profile changes re-evaluate these. */
    private val links = LinkedHashMap<String, Triple<String, String, Long>>()
    private var activeRawEpisodeId: Int? = null
    @Volatile private var playerAttached = false
    private var lastPlayingSaveMs = Long.MIN_VALUE / 2
    private var restoreMode = false
    /** Set when a heal pass really wrote to the store (a card/position that was missing): Home refreshes once. */
    private var healWrote = false
    private companion object { const val PLAYING_SAVE_MS = 5_000L }
    @Volatile private var attachedEpisodeHint: Int? = null
    private var persistPending = false
    private var summaryPending = false
    private var flushTimer: ProgressTimer? = null
    private var homeTimer: ProgressTimer? = null
    private var homePending = false

    /** Coalesced per-episode position saves from the hooks: the only thing hooks share with the actor. */
    private val latestPos = ConcurrentHashMap<Int, PosEvent>()

    /** Removals the hooks reported but the actor has not processed yet (finish vs hand removal is decided here). */
    private val pendingRemovals = ConcurrentHashMap<Int, RemovalEvent>()

    /** True when [account] (captured on the caller) is the account the actor is working on now. */
    private fun mine(account: String?): Boolean = account == null || account == port.currentProfileKey()

    // ---- test/diagnostic accessors (no keys/titles) ----
    internal fun currentState(): ProgressSyncState? = actor.call { ensureDataLocked()?.state }
    internal fun currentCardInfoCount(): Int = actor.call { ensureDataLocked()?.cardInfos?.size ?: 0 }
    internal fun currentBackupCount(): Int = actor.call {
        loadedProfileKey?.let { persistence.backupCount(it) } ?: 0
    }
    internal fun currentPersisted(): PersistedProgress? = actor.call { ensureDataLocked() }

    private fun sessionKey(peerId: String, token: String, generation: Long): String =
        "$peerId\u0000$token\u0000$generation"

    /** Hash of which cards (and their episodes) exist upstream; changes on restore/account change. */
    private fun fingerprintNow(): String {
        val ids = try { port.readResumeIds().sorted() } catch (_: Throwable) { return "" }
        val sb = StringBuilder()
        for (id in ids) {
            val r = try { port.readResume(id) } catch (_: Throwable) { null } // one read per entry
            sb.append(id).append(':').append(r?.episodeId ?: 0).append('@').append(r?.updateTime ?: 0L).append(';')
        }
        return ids.size.toString() + "-" + sb.toString().hashCode().toString(16)
    }

    /** Writes the previous account's unsaved state under ITS key before anything else is loaded. */
    private fun flushOldAccountLocked() {
        val old = data
        val oldKey = loadedProfileKey
        if (old != null && oldKey != null && persistPending) persistence.save(oldKey, old)
        persistPending = false
        summaryPending = false
        flushTimer?.cancel(); flushTimer = null
        homeTimer?.cancel(); homeTimer = null
    }

    private fun ensureDataLocked(): PersistedProgress? {
        val key = port.currentProfileKey() ?: run {
            flushOldAccountLocked()
            sessions.clear()
            activeRawEpisodeId = null
            playerAttached = false
            loadedProfileKey = null
            data = null
            return null
        }
        if (loadedProfileKey == key && data != null) return data
        if (loadedProfileKey != null && loadedProfileKey != key) {
            flushOldAccountLocked()
            sessions.clear()
            activeRawEpisodeId = null
            if (links.isNotEmpty()) actor.execute { reevaluateLinksLocked() } // links outlive a profile switch
        }
        val loaded = persistence.load(key)
        val fingerprint = fingerprintNow()
        val resolved = when {
            loaded == null -> initializeFromUpstreamLocked().copy(fingerprint = fingerprint)
            loaded.fingerprint == fingerprint -> {
                val cleared = loaded.state.clearActive()
                if (cleared != loaded.state) {
                    val clearedData = loaded.copy(state = cleared)
                    syncUpstreamDiffLocked(loaded, clearedData)
                    clearedData
                } else {
                    loaded
                }
            }
            else -> reconcileLoadedLocked(key, loaded, fingerprint)
        }
        val healed = try { healLocked(resolved) } catch (_: Throwable) { resolved }
        if (healWrote) { healWrote = false; homePending = true; scheduleHomeRefreshLocked() }
        data = healed
        loadedProfileKey = key
        persistence.save(key, healed)
        return healed
    }

    /**
     * The saved state no longer matches upstream (a kill within the debounce, or a CloudStream restore).
     * Per key: equal stays dated, different becomes undated, a card that is gone is dropped but tombstones stay.
     * If most keys differ at once it was a real restore: rebuild undated so nothing old can overwrite it.
     */
    private fun reconcileLoadedLocked(key: String, loaded: PersistedProgress, fingerprint: String): PersistedProgress {
        var cur = loaded.copy(state = loaded.state.clearActive())
        if (cur.state != loaded.state) syncUpstreamDiffLocked(loaded, cur)
        val upstreamIds = try { port.readResumeIds() } catch (_: Throwable) { emptyList() }
        var differing = 0
        for ((epKey, info) in cur.episodeInfos) {
            val id = info.episodeId ?: continue
            val up = try { port.readPosition(id) } catch (_: Throwable) { null } ?: continue
            val rec = cur.state.positions[epKey]
            if (rec == null || rec.positionMs != up.positionMs || rec.durationMs != up.durationMs) differing++
        }
        val cardByParent = cur.rawParents
        for (id in upstreamIds) {
            val r = try { port.readResume(id) } catch (_: Throwable) { null } ?: continue
            val card = cardByParent[id]?.let { cur.state.cards[it] }
            if (card == null || card.timeMs != r.updateTime) differing++
        }
        for ((cardKey, card) in cur.state.cards) {
            if (card.finishedRemoved) continue
            val parent = cur.rawParents.entries.firstOrNull { it.value == cardKey }?.key
            if (parent == null || parent !in upstreamIds) differing++
        }
        val known = cur.state.cards.size + cur.state.positions.size
        if (differing > maxOf(10, known / 2)) {
            persistence.saveBackup(key, loaded)
            log("progress sync rebuild reason=upstream-restored differing=$differing")
            val rebuilt = initializeFromUpstreamLocked()
            val keepCards = loaded.state.manualRemoved.filterKeys { it !in rebuilt.state.cards }
            val keepRaw = loaded.rawManualRemoved.filterKeys { it !in rebuilt.rawParents }
            return rebuilt.copy(
                state = rebuilt.state.copy(manualRemoved = rebuilt.state.manualRemoved + keepCards),
                rawManualRemoved = rebuilt.rawManualRemoved + keepRaw,
                fingerprint = fingerprint,
            )
        }
        // Small drift: ingest per key, keep everything else (dates, tombstones) exactly as saved.
        val epKeys = cur.episodeInfos.keys.toList()
        cur = reconcileKeysLocked(cur, epKeys, emptyList())
        val now = clock()
        for (id in upstreamIds) {
            val r = try { port.readResume(id) } catch (_: Throwable) { null } ?: continue
            val card = cur.rawParents[id]?.let { cur.state.cards[it] }
            if (card == null || card.timeMs != r.updateTime) {
                resumeWriteLocked(cur, id, r.episodeId, r.episode, r.season, r.updateTime, now)?.let { cur = it }
            }
        }
        val dropped = cur.state.cards.filter { (cardKey, card) ->
            !card.finishedRemoved &&
                cur.rawParents.entries.none { it.value == cardKey && it.key in upstreamIds }
        }.keys
        for (cardKey in dropped) {
            // Gone upstream and the hook never told us (lost in a kill): leave a local tombstone, not a silent drop.
            // An entry that never reached the store is not a removal: keep it, the heal pass writes it.
            val card = cur.state.cards[cardKey] ?: continue
            if (existedUpstreamLocked(cur, cardKey, card)) {
                cur = cur.copy(state = cur.state.localManualRemove(cardKey, now))
            }
        }
        return cur.copy(fingerprint = fingerprint)
    }

    /** Fingerprint only describes the account the port is on right now. */
    private fun stamped(key: String, value: PersistedProgress): PersistedProgress =
        if (port.currentProfileKey() == key) value.copy(fingerprint = fingerprintNow()) else value

    /** Stores [updated] as the live state; disk write is debounced unless [now]. */
    private fun persistLocked(updated: PersistedProgress, now: Boolean = false, flushDelayMs: Long = debounceMs) {
        val key = loadedProfileKey ?: return
        data = updated
        if (now) {
            flushTimer?.cancel(); flushTimer = null // the pending trailing flush is covered by this save
            persistence.save(key, stamped(key, updated))
            persistPending = false
            if (summaryPending) scheduleFlushLocked() // the summary still goes out on its own timer
        } else {
            persistPending = true
            scheduleFlushLocked(flushDelayMs)
        }
    }

    private fun scheduleFlushLocked(delayMs: Long = debounceMs) {
        if (flushTimer != null) return
        flushTimer = actor.schedule(delayMs) { flushTimer = null; flushLocked(fromTimer = true) }
    }

    /** Writes pending state and sends the summary to live sessions; also called on player close. */
    private fun flushLocked(fromTimer: Boolean = false) {
        flushTimer?.cancel()
        flushTimer = null
        val current = data ?: return
        val key = loadedProfileKey ?: return
        if (persistPending) {
            val sinceSave = clock() - lastPlayingSaveMs
            if (fromTimer && playerAttached && sinceSave < PLAYING_SAVE_MS) {
                // Playing: the summary may go out, but the state is written at most every 5 s.
                scheduleFlushLocked((PLAYING_SAVE_MS - sinceSave).coerceAtLeast(1L))
            } else {
                persistPending = false
                lastPlayingSaveMs = clock()
                persistence.save(key, stamped(key, current))
            }
        }
        if (summaryPending) {
            summaryPending = false
            sendSummaryToLiveLocked(current)
        }
    }

    /** Debounced: marks the summary dirty. */
    private fun summaryDirtyLocked() {
        summaryPending = true
        scheduleFlushLocked()
    }

    private fun limits(data: PersistedProgress): ProgressScopeLimits =
        ProgressScopeLimits(maxCards = 100, maxPositions = 300, syncInstalledAtMs = data.installedAtMs)

    private fun snapshot(data: PersistedProgress): ProgressSnapshot {
        val raw = data.state.snapshot(limits(data))
        if (port.isTv) return raw
        // On the phone, cards/positions whose extension is missing are skipped entirely.
        return ProgressSnapshot(
            cards = raw.cards.filter { card ->
                val info = data.cardInfos[card.cardKey]
                info == null || port.hasExtension(info.apiName)
            },
            positions = raw.positions.filter { pos ->
                val info = data.episodeInfos[pos.episodeKey]
                info == null || port.hasExtension(info.apiName)
            },
        )
    }

    /** Dated local save time for an episode (used by P1 latest-viewing resume writer). */
    internal fun localPositionTimeMs(episodeId: Int): Long? = actor.call {
        val current = ensureDataLocked() ?: return@call null
        val epKey = current.rawEpisodes[episodeId] ?: return@call null
        val pos = current.state.positions[epKey] ?: return@call null
        if (pos.dated) pos.timeMs else null
    }

    private fun canonicalApi(raw: String): String =
        cleanProgressLabel(raw, 256).ifBlank { "Provider" }

    /**
     * Title url = opaque id (JSON, relative path, plain id or http url). Same rule as the handoff header /
     * ContinueWatchingRequest: not blank, <= 8 KiB, no control/format text. Rejected (never edited): editing
     * would change the key. Null = this one entry cannot sync.
     */
    private fun canonicalUrl(raw: String): String? {
        val key = normalizeProgressUrl(raw)
        if (key.isEmpty()) return null
        return try {
            com.lagradost.cloudstream3.lanlink.wire.HandoffValidation.validateText(
                "progressUrl", key, allowBlank = false,
                maxBytes = com.lagradost.cloudstream3.lanlink.wire.HandoffLimits.MAX_URL_UTF8_BYTES,
            )
            key
        } catch (_: Throwable) {
            null
        }
    }

    private fun canonicalPoster(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = cleanProgressLabel(raw.trim(), com.lagradost.cloudstream3.lanlink.wire.ProgressSyncLimits.MAX_POSTER_UTF8_BYTES)
        if (cleaned.isBlank()) return null
        return try {
            com.lagradost.cloudstream3.lanlink.wire.HandoffValidation.validateUrl("poster", cleaned)
            cleaned
        } catch (_: Throwable) {
            null
        }
    }

    private fun canonicalDub(raw: String?): String? =
        raw?.let { cleanProgressLabel(it, 64) }?.takeIf { it.isNotEmpty() }

    private fun headerInfo(header: ProgressStoredHeader, parentId: Int): PersistedCardInfo? {
        val api = canonicalApi(header.apiName)
        val url = canonicalUrl(header.url) ?: return null
        val name = cleanProgressLabel(header.name, 256).ifBlank { api }
        return PersistedCardInfo(
            apiName = api,
            url = url,
            parentId = parentId,
            localParentKnown = true,
            typeName = header.typeName,
            name = name,
            poster = canonicalPoster(header.poster),
            cacheTimeMs = header.cacheTimeMs.coerceAtLeast(0L),
        )
    }

    private fun readHeaderWithFallback(parentId: Int): ProgressStoredHeader? {
        val direct = try { port.readHeader(parentId) } catch (_: Throwable) { null }
        if (direct != null) return direct
        return try { port.readHeaderBackup(parentId) } catch (_: Throwable) { null }
    }

    private fun storedHeader(info: PersistedCardInfo): ProgressStoredHeader =
        ProgressStoredHeader(
            apiName = info.apiName,
            url = info.url,
            typeName = info.typeName,
            name = info.name,
            poster = info.poster,
            cacheTimeMs = info.cacheTimeMs,
        )

    private fun initializeFromUpstreamLocked(): PersistedProgress {
        val now = clock()
        val cardInfos = HashMap<String, PersistedCardInfo>()
        val episodeInfos = HashMap<String, PersistedEpisodeInfo>()
        val rawEpisodes = HashMap<Int, String>()
        val rawParents = HashMap<Int, String>()
        val cards = HashMap<String, CardRecord>()
        val positions = HashMap<String, PositionRecord>()
        val ids = try { port.readResumeIds() } catch (_: Throwable) { emptyList() }
        for (parentId in ids) {
            val resume = try { port.readResume(parentId) } catch (_: Throwable) { null } ?: continue
            val header = readHeaderWithFallback(parentId) ?: continue
            val info = headerInfo(header, parentId) ?: continue
            val cardKey = progressCardKey(info.apiName, info.url)
            cardInfos[cardKey] = info
            rawParents[parentId] = cardKey
            val episodeId = resume.episodeId ?: continue
            val episode = resume.episode ?: 0
            val dub = if (info.typeName == "Anime" || info.typeName == "AnimeMovie") {
                canonicalDub(port.dubKey(parentId))
            } else null
            val epKey = progressEpisodeKey(info.apiName, info.url, dub, resume.season, episode)
            val epInfo = PersistedEpisodeInfo(
                apiName = info.apiName,
                url = info.url,
                dubKey = dub,
                parentId = parentId,
                episodeId = episodeId,
                episode = episode,
                season = resume.season,
            )
            episodeInfos[epKey] = epInfo
            rawEpisodes[episodeId] = epKey
            cards[cardKey] = CardRecord(cardKey, epKey, resume.updateTime.coerceAtLeast(0L))
            val pos = try { port.readPosition(episodeId) } catch (_: Throwable) { null }
            if (pos != null) {
                positions[epKey] = PositionRecord(
                    episodeKey = epKey,
                    positionMs = pos.positionMs.coerceAtLeast(0L),
                    durationMs = pos.durationMs.coerceAtLeast(0L),
                    timeMs = 0L,
                    dated = false,
                )
            }
        }
        return PersistedProgress(
            state = ProgressSyncState(cards = cards, positions = positions),
            installedAtMs = now,
            firstSyncBackupDone = false,
            cardInfos = cardInfos,
            episodeInfos = episodeInfos,
            rawEpisodes = rawEpisodes,
            rawParents = rawParents,
        )
    }


    // ---- local hooks: callers only enqueue primitives; all work runs on the actor ----

    override fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long, accountKey: String?) {
        if (durationMs < 30_000L) return
        val previous = latestPos.put(episodeId, PosEvent(positionMs, durationMs, nowMs, accountKey))
        if (previous == null) actor.execute { drainPosLocked(episodeId) }
    }

    private fun drainPosLocked(episodeId: Int) {
        val event = latestPos.remove(episodeId) ?: return
        if (!mine(event.account)) return // saved under another account: never lands in this one
        val current = ensureDataLocked() ?: return
        // While a player is attached every tick is saved at once: pause/background/kill must not lose the viewing.
        val t = clock()
        val due = playerAttached && t - lastPlayingSaveMs >= PLAYING_SAVE_MS
        if (due) lastPlayingSaveMs = t
        persistLocked(
            posWriteLocked(current, episodeId, event), now = due,
            flushDelayMs = if (playerAttached) (PLAYING_SAVE_MS - (t - lastPlayingSaveMs)).coerceIn(0L, PLAYING_SAVE_MS) else debounceMs,
        )
        summaryDirtyLocked()
    }

    /**
     * CloudStream restored a backup: every value that differs from our state is taken as undated, so a
     * restored (older) position never inherits the newer date and is never pushed as "latest".
     */
    fun onUpstreamRestored() {
        if (!TvLinkProgressHooks.active) return
        actor.execute {
            flushLocked()
            val cur = ensureDataLocked() ?: return@execute
            restoreMode = true
            try {
                persistLocked(reconcileKeysLocked(cur, cur.episodeInfos.keys.toList(), cur.state.cards.keys.toList()), now = true)
                summaryDirtyLocked()
            } finally { restoreMode = false }
        }
    }

    /** App went to the background: write pending state now. */
    fun flushNow() { actor.execute { flushLocked() } }

    private fun posWriteLocked(current: PersistedProgress, episodeId: Int, event: PosEvent): PersistedProgress {
        val epKey = current.rawEpisodes[episodeId]
        val info = epKey?.let { current.episodeInfos[it] }
        if (epKey != null && info?.episodeId == episodeId) {
            val nextState = current.state.localPosition(
                epKey, event.positionMs.coerceAtLeast(0L), event.durationMs.coerceAtLeast(0L), event.atMs, dated = true,
            )
            val updated = current.copy(
                state = nextState,
                pendingPositions = current.pendingPositions - episodeId,
            )
            return markActiveLocked(updated, episodeId, epKey)
        }
        return current.copy(
            pendingPositions = current.pendingPositions + (
                episodeId to PendingPosition(
                    event.positionMs.coerceAtLeast(0L),
                    event.durationMs.coerceAtLeast(0L),
                    event.atMs,
                    dated = true,
                )
            ),
        )
    }

    override fun onLocalResumeWrite(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
        nowMs: Long,
        accountKey: String?,
    ) {
        actor.execute {
            if (!mine(accountKey)) return@execute
            val current = ensureDataLocked() ?: return@execute
            // The hook may not know the time upstream stored: read it back so a restart sees no false drift.
            val stored = updateTime ?: try { port.readResume(parentId)?.updateTime } catch (_: Throwable) { null }
            val updated = resumeWriteLocked(current, parentId, episodeId, episode, season, stored, nowMs)
                ?: return@execute
            persistLocked(updated)
            summaryDirtyLocked()
        }
    }

    /** Returns the new state, or null when nothing can/should change. */
    private fun resumeWriteLocked(
        current: PersistedProgress,
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
        nowMs: Long,
    ): PersistedProgress? {
        val header = readHeaderWithFallback(parentId) ?: return null
        val info = headerInfo(header, parentId) ?: return null
        val cardKey = progressCardKey(info.apiName, info.url)
        val dub = if (info.typeName == "Anime" || info.typeName == "AnimeMovie") {
            canonicalDub(port.dubKey(parentId))
        } else null
        var nextState = current.state
        var episodeInfos = current.episodeInfos
        var rawEpisodes = current.rawEpisodes
        var rawParents = current.rawParents
        var pending = current.pendingPositions
        val cardTime = (updateTime ?: nowMs).coerceAtLeast(0L)
        var epKey: String? = null
        var mappedUnresolved = false
        var replacedImported: PersistedEpisodeInfo? = null
        if (episodeId != null) {
            val episodeNumber = episode ?: 0
            val key = progressEpisodeKey(info.apiName, info.url, dub, season, episodeNumber)
            epKey = key
            val prior = current.episodeInfos[key]
            mappedUnresolved = prior != null && prior.episodeId == null
            if (prior != null && prior.episodeId != null && prior.episodeId != episodeId) {
                // Two different local ids for one exact identity. An id we imported from the peer is not
                // ours: the real local viewing wins. Anything else is ambiguous: never guess.
                if (!prior.imported) return null
                replacedImported = prior
                rawEpisodes = rawEpisodes - prior.episodeId
                if (prior.parentId != parentId) rawParents = rawParents - prior.parentId
            }
            val epInfo = PersistedEpisodeInfo(
                apiName = info.apiName,
                url = info.url,
                dubKey = dub,
                parentId = parentId,
                episodeId = episodeId,
                episode = episodeNumber,
                season = season,
                remoteEpisodeId = prior?.remoteEpisodeId,
            )
            episodeInfos = episodeInfos + (key to epInfo)
            rawEpisodes = rawEpisodes + (episodeId to key)
            // A save whose position hook is still queued belongs to this very identity: take it in now.
            latestPos.remove(episodeId)?.let { e ->
                pending = pending + (episodeId to PendingPosition(
                    e.positionMs.coerceAtLeast(0L), e.durationMs.coerceAtLeast(0L), e.atMs, dated = true,
                ))
            }
            pending[episodeId]?.let { p ->
                nextState = nextState.localPosition(key, p.positionMs, p.durationMs, p.timeMs, p.dated)
                pending = pending - episodeId
            }
            nextState = nextState.localResume(cardKey, key, cardTime)
        }
        var updated = current.copy(
            state = nextState,
            cardInfos = current.cardInfos + (cardKey to info),
            episodeInfos = episodeInfos,
            rawEpisodes = rawEpisodes,
            rawParents = rawParents + (parentId to cardKey),
            pendingPositions = pending,
        )
        replacedImported?.let { old ->
            // The imported copy lived under the peer's ids; drop that duplicate card, local ids carry on.
            if (old.parentId != parentId) {
                val stale = try { port.readResume(old.parentId) } catch (_: Throwable) { null }
                if (stale != null && stale.episodeId == old.episodeId) {
                    TvLinkProgressHooks.suppressHooks { port.removeResume(old.parentId) }
                }
            }
        }
        if (episodeId != null && epKey != null) {
            updated = markActiveLocked(updated, episodeId, epKey)
            if (mappedUnresolved) {
                val card = updated.state.cards[cardKey]
                if (card != null && !card.finishedRemoved) {
                    writeCardUpstreamLocked(updated, card)
                }
                updated.state.positions[epKey]?.let { pos ->
                    val upstream = try { port.readPosition(episodeId) } catch (_: Throwable) { null }
                    // Never replace what the user has here with something older or nearer.
                    val keepUpstream = upstream != null && !pos.dated && upstream.positionMs >= pos.positionMs ||
                        upstream != null && pos.dated && pos.timeMs <= 0L
                    if (!keepUpstream && (upstream == null || upstream.positionMs != pos.positionMs)) {
                        TvLinkProgressHooks.suppressHooks {
                            port.writePosition(episodeId, pos.positionMs, pos.durationMs)
                        }
                    }
                }
            }
        }
        return updated
    }

    /** While a player is attached, the card (and the episode) it saves for is protected from remote writes. */
    private fun markActiveLocked(data: PersistedProgress, episodeId: Int?, epKey: String): PersistedProgress {
        if (episodeId == null || !playerAttached) return data
        val info = data.episodeInfos[epKey] ?: return data
        val cardKey = progressCardKey(info.apiName, info.url)
        activeRawEpisodeId = episodeId
        if (data.state.activeCardKey == cardKey && data.state.activeEpisodeKey == epKey) return data
        return data.copy(state = data.state.setActive(cardKey, epKey))
    }

    override fun onLocalResumeRemoved(parentId: Int, finishedByPlayer: Boolean, nowMs: Long, accountKey: String?) {
        pendingRemovals[parentId] = RemovalEvent(finishedByPlayer, nowMs, accountKey)
        actor.execute {
            // Reconcile may already have consumed this event (it applies it the way the hook said).
            val event = pendingRemovals.remove(parentId) ?: return@execute
            applyRemovalLocked(parentId, event)
        }
    }

    private fun applyRemovalLocked(parentId: Int, event: RemovalEvent) {
        if (!mine(event.account)) return
        val current = ensureDataLocked() ?: return
        val updated = resumeRemovedLocked(current, parentId, event.finished, event.atMs) ?: return
        persistLocked(updated, now = true) // a removal must survive a kill right after it
        summaryDirtyLocked()
    }

    private fun resumeRemovedLocked(
        current: PersistedProgress,
        parentId: Int,
        finishedByPlayer: Boolean,
        nowMs: Long,
    ): PersistedProgress? {
        val header = try { readHeaderWithFallback(parentId) } catch (_: Throwable) { null }
        val at = nowMs.coerceAtLeast(0L)
        val cardKey = current.rawParents[parentId]
            ?: header?.let { headerInfo(it, parentId) }?.let { progressCardKey(it.apiName, it.url) }
        if (!finishedByPlayer) {
            val rawTombstones = current.rawManualRemoved + (parentId to at)
            if (cardKey == null) return current.copy(rawManualRemoved = rawTombstones)
            var updated = current.copy(rawManualRemoved = rawTombstones)
            if (updated.cardInfos[cardKey] == null && header != null) {
                val info = headerInfo(header, parentId)
                if (info != null) updated = updated.copy(cardInfos = updated.cardInfos + (cardKey to info))
            }
            return updated.copy(state = updated.state.localManualRemove(cardKey, at))
        }
        if (cardKey == null) return null
        var updated = current
        if (updated.cardInfos[cardKey] == null && header != null) {
            val info = headerInfo(header, parentId) ?: return null
            updated = updated.copy(cardInfos = updated.cardInfos + (cardKey to info))
        }
        return updated.copy(
            rawParents = updated.rawParents + (parentId to cardKey),
            state = updated.state.localFinishRemove(cardKey, at),
        )
    }

    override fun onLocalAllResumeRemoved(nowMs: Long, accountKey: String?) {
        actor.execute {
            if (!mine(accountKey)) return@execute
            val current = ensureDataLocked() ?: return@execute
            // Upstream already dropped the folder: the ids we know of are the ones that mattered.
            val keys = (current.rawParents.values + current.state.cards.keys).distinct()
            val at = nowMs.coerceAtLeast(0L)
            val rawTombstones = current.rawManualRemoved + current.rawParents.keys.associateWith { at }
            if (keys.isEmpty() && rawTombstones.isEmpty()) return@execute
            persistLocked(
                current.copy(
                    state = current.state.localManualRemoveAll(keys, at),
                    rawManualRemoved = rawTombstones,
                ),
                now = true,
            )
            summaryDirtyLocked()
        }
    }

    // ---- active player tracking ----

    /** A player attached. [episodeId] may be null/0 (unknown): the id then comes from the save hook. */
    fun onPlayerActive(episodeId: Int?) {
        if (!TvLinkProgressHooks.active) { // never paired: no state scan, no actor
            playerAttached = true
            attachedEpisodeHint = episodeId
            return
        }
        actor.execute {
            playerAttached = true
            val id = episodeId ?: 0
            if (id == 0) return@execute
            val current = ensureDataLocked() ?: return@execute
            val epKey = current.rawEpisodes[id] ?: run { activeRawEpisodeId = id; return@execute }
            persistLocked(markActiveLocked(current, id, epKey))
        }
    }

    fun onPlayerClosed() {
        if (!TvLinkProgressHooks.active) {
            playerAttached = false
            attachedEpisodeHint = null
            return
        }
        actor.execute {
            playerAttached = false
            activeRawEpisodeId = null
            val loaded = ensureDataLocked()
            // Saves that landed while the player was closing are taken in before deferred values are written.
            val current = loaded?.let {
                reconcileKeysLocked(it, it.state.deferredPositions.keys, it.state.deferredCards.keys)
            }
            if (current != null) {
                val before = current.state
                val after = before.clearActive()
                if (after != before) {
                    val updated = current.copy(state = after)
                    syncUpstreamDiffLocked(current, updated)
                    persistLocked(updated, now = true)
                    summaryPending = true
                }
            }
            flushLocked()
            if (homePending) scheduleHomeRefreshLocked()
        }
    }

    private fun scheduleHomeRefreshLocked() {
        homeTimer?.cancel()
        homeTimer = actor.schedule(homeRefreshMs) {
            homeTimer = null
            if (playerAttached) {
                homePending = true
            } else {
                homePending = false
                try { refreshHome() } catch (_: Throwable) {}
            }
        }
    }

    // ---- sync sessions / wire ----

    override fun onProgressSessionOpened(peerId: String, token: String, generation: Long) {
        actor.execute {
            links[sessionKey(peerId, token, generation)] = Triple(peerId, token, generation)
            openSessionLocked(peerId, token, generation)
        }
    }

    private fun openSessionLocked(peerId: String, token: String, generation: Long) {
        val profile = port.currentProfileKey() ?: return
        if (!authorizePeer(peerId, profile)) return
        TvLinkProgressHooks.active = true // from now on local saves are tracked
        var opened = ensureDataLocked() ?: return
        val key = loadedProfileKey ?: return
        val healedOnOpen = try { healLocked(opened) } catch (_: Throwable) { opened }
        if (healWrote) { healWrote = false; homePending = true; scheduleHomeRefreshLocked() }
        if (healedOnOpen != opened) { persistLocked(healedOnOpen, now = true); opened = healedOnOpen }
        attachedEpisodeHint?.takeIf { playerAttached && it != 0 }?.let { id ->
            activeRawEpisodeId = id
            opened.rawEpisodes[id]?.let { persistLocked(markActiveLocked(opened, id, it)) }
        }
        val session = SyncSession(peerId, token, generation, key)
        sessions[sessionKey(peerId, token, generation)] = session
        activateIfEnabledLocked(session)
    }

    /**
     * The approval (binding) or the profile changed while links are up: sessions that are no longer authorized
     * stop at once; links that now are authorized start syncing without a reconnect.
     */
    fun onAuthorizationChanged() {
        actor.execute { reevaluateLinksLocked() }
    }

    private fun reevaluateLinksLocked() {
        val profile = port.currentProfileKey()
        for ((k, link) in links.entries.toList()) {
            val ok = profile != null && authorizePeer(link.first, profile)
            val existing = sessions[k]
            if (!ok) {
                sessions.remove(k)
            } else if (existing == null || existing.profileKey != profile) {
                sessions.remove(k)
                openSessionLocked(link.first, link.second, link.third)
            } else {
                activateIfEnabledLocked(existing)
            }
        }
    }

    private fun activateIfEnabledLocked(session: SyncSession) {
        if (session.activated) return
        val key = loadedProfileKey ?: return
        if (!isSyncEnabled(session.peerId) || !authorizePeer(session.peerId, key)) return
        val current = ensureDataLocked() ?: return
        if (session.profileKey != loadedProfileKey) return
        val backed = ensureFirstSyncBackupLocked(current)
        session.activated = true
        sendSummaryLocked(session, backed)
    }

    private fun alive(session: SyncSession): Boolean =
        sessions[sessionKey(session.peerId, session.token, session.generation)] === session

    /**
     * Sends [send] on the socket lane. A failed send is retried (same frames: every page is safe to apply
     * twice) up to 3 tries, [retryMs] apart; after that the session is un-activated so the next trigger
     * restarts the round with a fresh summary.
     */
    private fun laneSend(session: SyncSession, attempt: Int = 0, send: () -> Boolean) {
        lane.execute {
            val ok = try { send() } catch (_: Throwable) { false }
            actor.execute {
                if (ok) return@execute
                if (!alive(session)) return@execute
                if (attempt >= 2) {
                    session.activated = false
                    log("progress sync send failed attempts=3")
                    return@execute
                }
                actor.schedule(retryMs) { if (alive(session)) laneSend(session, attempt + 1, send) }
            }
        }
    }

    override fun onProgressSessionClosed(peerId: String, token: String, generation: Long) {
        actor.execute {
            sessions.remove(sessionKey(peerId, token, generation))
            links.remove(sessionKey(peerId, token, generation))
        }
    }

    override fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean {
        val handled = payload is ProgressClock || payload is ProgressSummaryPage ||
            payload is ProgressRequestPage || payload is ProgressEntryPage
        if (!handled) return false
        actor.execute { payloadLocked(peerId, token, generation, payload) }
        return true
    }

    private fun payloadLocked(peerId: String, token: String, generation: Long, payload: Any) {
        val profile = port.currentProfileKey() ?: return
        val session = sessions[sessionKey(peerId, token, generation)] ?: return
        if (session.profileKey != profile) return
        if (!authorizePeer(peerId, profile) || !isSyncEnabled(peerId)) return
        val current = ensureDataLocked() ?: return
        if (loadedProfileKey != profile) return
        activateIfEnabledLocked(session)
        when (payload) {
            is ProgressClock -> session.offsetMs = progressClockOffset(payload.sentAtMs, clock())
            is ProgressSummaryPage -> handleSummaryLocked(session, payload, current)
            is ProgressRequestPage -> handleRequestLocked(session, payload, current)
            is ProgressEntryPage -> handleEntryLocked(session, payload, current)
        }
    }

    /** Called when the per-peer settings switch changes. */
    fun onSyncSettingChanged(peerId: String) {
        actor.execute {
            if (!isSyncEnabled(peerId)) return@execute
            sessions.values.filter { it.peerId == peerId }.forEach { activateIfEnabledLocked(it) }
        }
    }

    /** Real upstream values of everything sync can touch, so a restore returns exactly what the user had. */
    private fun upstreamSnapshotLocked(current: PersistedProgress): ProgressUpstreamSnapshot {
        val resumes = ArrayList<SnapshotResume>()
        val episodeIds = LinkedHashSet<Int>()
        for (id in (try { port.readResumeIds() } catch (_: Throwable) { emptyList() })) {
            val r = try { port.readResume(id) } catch (_: Throwable) { null } ?: continue
            resumes += SnapshotResume(r.parentId, r.episodeId, r.episode, r.season, r.updateTime, r.isFromDownload)
            r.episodeId?.let(episodeIds::add)
        }
        current.episodeInfos.values.mapNotNullTo(episodeIds) { it.episodeId }
        val positions = ArrayList<SnapshotPosition>()
        for (id in episodeIds.take(600)) {
            val p = try { port.readPosition(id) } catch (_: Throwable) { null } ?: continue
            positions += SnapshotPosition(id, p.positionMs, p.durationMs)
        }
        return ProgressUpstreamSnapshot(resumes, positions)
    }

    private fun backupLocked(current: PersistedProgress, reason: String) {
        val key = loadedProfileKey ?: return
        persistence.saveBackup(key, current.copy(upstream = upstreamSnapshotLocked(current)))
        log("progress sync backup cards=${current.state.cards.size} positions=${current.state.positions.size} reason=$reason")
    }

    private fun ensureFirstSyncBackupLocked(current: PersistedProgress): PersistedProgress {
        if (current.firstSyncBackupDone) return current
        val key = loadedProfileKey ?: return current
        persistence.saveFirstBackup(key, current.copy(upstream = upstreamSnapshotLocked(current)))
        val updated = current.copy(firstSyncBackupDone = true)
        persistLocked(updated, now = true)
        log("progress sync backup cards=${updated.state.cards.size} positions=${updated.state.positions.size} reason=first")
        return updated
    }

    private fun sendSummaryToLiveLocked(current: PersistedProgress) {
        val key = loadedProfileKey ?: return
        for (session in sessions.values.toList()) {
            if (session.profileKey != key || !authorizePeer(session.peerId, key) || !isSyncEnabled(session.peerId)) {
                continue
            }
            if (!session.activated) activateIfEnabledLocked(session) else sendSummaryLocked(session, current)
        }
    }

    /** Builds on the actor, sends on the socket lane. */
    private fun sendSummaryLocked(session: SyncSession, current: PersistedProgress) {
        val snapshot = snapshot(current)
        val items = ProgressSync.summary(snapshot).map { ProgressSummaryItemWire(it.keyHash, it.timeMs) }
        val pages = ProgressWirePager.summaryPages(newId(), items)
        val sentAt = clock()
        laneSend(session) {
            // Clock is exchanged before every summary so a mid-session clock jump is re-measured.
            var ok = transport.sendClock(session.peerId, session.token, session.generation, ProgressClock(sentAt))
            for (page in pages) {
                ok = transport.sendSummaryPage(session.peerId, session.token, session.generation, page) && ok
            }
            ok
        }
    }

    private fun handleSummaryLocked(
        session: SyncSession,
        page: ProgressSummaryPage,
        current: PersistedProgress,
    ) {
        val local = snapshot(current)
        val remoteItems = page.items.map { ProgressSummaryItem(it.keyHash, it.timeMs) }
        val requests = ProgressSync.requests(
            local,
            remoteItems,
            session.offsetMs ?: 0L,
            clock(),
        )
        if (requests.isEmpty()) return
        session.announced[page.syncId] = (session.announced[page.syncId] ?: 0) + requests.size
        if (session.announced.size > 8) session.announced.remove(session.announced.keys.first())
        val pages = ProgressWirePager.requestPages(page.syncId, requests)
        laneSend(session) {
            var ok = true
            for (requestPage in pages) {
                ok = transport.sendRequestPage(session.peerId, session.token, session.generation, requestPage) && ok
            }
            ok
        }
    }

    private fun handleRequestLocked(
        session: SyncSession,
        page: ProgressRequestPage,
        current: PersistedProgress,
    ) {
        val local = snapshot(current)
        val entries = ProgressSync.entriesForHashes(local, page.keyHashes.toSet())
        val cards = ArrayList<ProgressCardWire>()
        val positions = ArrayList<ProgressPositionWire>()
        var skipped = 0
        for (entry in entries) {
            when (entry) {
                is ProgressRemoteEntry.Card -> toWireCard(entry.record, current)?.let(cards::add) ?: skipped++
                is ProgressRemoteEntry.Position -> toWirePosition(entry.record, current)?.let(positions::add) ?: skipped++
            }
        }
        if (skipped > 0) log("progress sync skipped=$skipped reason=unsendable")
        if (cards.isEmpty() && positions.isEmpty()) return
        val pages = ProgressWirePager.entryPages(page.syncId, cards, positions)
        laneSend(session) {
            var ok = true
            for (entryPage in pages) {
                ok = transport.sendEntryPage(session.peerId, session.token, session.generation, entryPage) && ok
            }
            ok
        }
    }

    private fun handleEntryLocked(
        session: SyncSession,
        page: ProgressEntryPage,
        start: PersistedProgress,
    ) {
        // Local saves that raced ahead of the actor are ingested first, so an apply never clobbers them.
        val current = reconcileLocalLocked(start, page)
        if (current !== start) {
            persistLocked(current)
            summaryDirtyLocked()
        }
        val changing = countChangingEntriesLocked(page, session, current)
        if (changing > 0 && (session.announced[page.syncId] ?: 0) > 20 && session.backedRounds.add(page.syncId)) {
            backupLocked(current, "merge")
        }
        var next = current
        var appliedCards = 0
        var appliedPositions = 0
        var deferred = 0
        var skipped = 0
        for (wire in page.cards) {
            val result = applyRemoteCardLocked(next, wire, session)
            next = result.data
            when (result.outcome) {
                ApplyOutcome.APPLIED -> appliedCards++
                ApplyOutcome.DEFERRED -> deferred++
                ApplyOutcome.SKIPPED -> skipped++
                ApplyOutcome.IGNORED -> Unit
            }
        }
        for (wire in page.positions) {
            val result = applyRemotePositionLocked(next, wire, session)
            next = result.data
            when (result.outcome) {
                ApplyOutcome.APPLIED -> appliedPositions++
                ApplyOutcome.DEFERRED -> deferred++
                ApplyOutcome.SKIPPED -> skipped++
                ApplyOutcome.IGNORED -> Unit
            }
        }
        if (next != current) persistLocked(next, now = true)
        if (appliedCards + appliedPositions + deferred + skipped > 0) {
            log("progress sync cards=$appliedCards positions=$appliedPositions deferred=$deferred skipped=$skipped")
        }
        if (appliedCards + appliedPositions > 0) scheduleHomeRefreshLocked()
    }

    /**
     * Before an apply writes upstream: take in what upstream holds that the state has not seen yet
     * (a save whose hook is still queued, or a value written by something else).
     */
    private fun reconcileLocalLocked(start: PersistedProgress, page: ProgressEntryPage): PersistedProgress {
        val epKeys = ArrayList<String>()
        val cardKeys = ArrayList<String>()
        for (wire in page.positions) {
            val api = canonicalApi(wire.apiName)
            val url = canonicalUrl(wire.url) ?: continue
            epKeys += progressEpisodeKey(api, url, canonicalDub(wire.dubKey), wire.season, wire.episode)
        }
        for (wire in page.cards) {
            val api = canonicalApi(wire.apiName)
            val url = canonicalUrl(wire.url) ?: continue
            cardKeys += progressCardKey(api, url)
        }
        return reconcileKeysLocked(start, epKeys, cardKeys)
    }

    /** The card had local ids, so a resume really existed in the store once (it is not just a state entry). */
    private fun existedUpstreamLocked(cur: PersistedProgress, cardKey: String, card: CardRecord): Boolean {
        val info = cur.cardInfos[cardKey] ?: return false
        val ep = card.episodeKey?.let { cur.episodeInfos[it] }
        return info.localParentKnown && ep?.episodeId != null
    }

    private fun reconcileKeysLocked(
        start: PersistedProgress,
        epKeys: Collection<String>,
        cardKeys: Collection<String>,
    ): PersistedProgress {
        var cur = start
        val now = clock()
        for (epKey in epKeys) {
            val id = cur.episodeInfos[epKey]?.episodeId ?: continue
            latestPos.remove(id)?.let { if (mine(it.account)) cur = posWriteLocked(cur, id, it) }
            val up = try { port.readPosition(id) } catch (_: Throwable) { null } ?: continue
            val rec = cur.state.positions[epKey]
            if (rec == null || rec.positionMs != up.positionMs || rec.durationMs != up.durationMs) {
                // A DATED record stays dated: upstream was written after that save, so its time is a safe
                // lower bound and the viewing is not lost to an older, farther place elsewhere.
                // No record or an undated one: undated, so it can never beat a dated value.
                val keepDate = rec != null && rec.dated && !restoreMode
                cur = cur.copy(
                    state = cur.state.copy(
                        positions = cur.state.positions + (
                            epKey to PositionRecord(
                                epKey, up.positionMs.coerceAtLeast(0L), up.durationMs.coerceAtLeast(0L),
                                if (keepDate) rec!!.timeMs else 0L, dated = keepDate,
                            )
                        ),
                    ),
                )
            }
        }
        for (cardKey in cardKeys) {
            val parentId = cur.cardInfos[cardKey]?.takeIf { it.localParentKnown }?.parentId
                ?: cur.rawParents.entries.firstOrNull { it.value == cardKey }?.key
                ?: continue
            val resume = try { port.readResume(parentId) } catch (_: Throwable) { null }
            val card = cur.state.cards[cardKey]
            if (resume == null) {
                val queued = pendingRemovals.remove(parentId)
                if (queued != null && mine(queued.account)) {
                    // The hook told us which it was (finished by the player vs removed by hand): believe it.
                    resumeRemovedLocked(cur, parentId, queued.finished, queued.atMs)?.let { cur = it }
                } else if (card != null && !card.finishedRemoved && existedUpstreamLocked(cur, cardKey, card)) {
                    // Removed by hand and the hook is still queued: honour it before anything is rewritten.
                    // (Only a card that really lived in the store can have been removed: an entry that never
                    // reached it, e.g. an unresolved import, is healed instead.)
                    cur = cur.copy(
                        state = cur.state.localManualRemove(cardKey, now),
                        rawManualRemoved = cur.rawManualRemoved + (parentId to now),
                    )
                }
            } else if (card == null || resume.updateTime > card.timeMs) {
                resumeWriteLocked(
                    cur, parentId, resume.episodeId, resume.episode, resume.season, resume.updateTime, now,
                )?.let { cur = it }
            }
        }
        return cur
    }

    private fun convertTime(
        remoteTimeMs: Long,
        session: SyncSession,
        nowMs: Long,
    ): Long = progressConvertRemoteTime(remoteTimeMs, session.offsetMs ?: 0L, nowMs).coerceAtLeast(0L)

    private fun countChangingEntriesLocked(
        page: ProgressEntryPage,
        session: SyncSession,
        current: PersistedProgress,
    ): Int {
        val now = clock()
        var temp = current.state
        var changed = 0
        for (wire in page.cards) {
            val api = canonicalApi(wire.apiName)
            val url = canonicalUrl(wire.url) ?: continue
            val cardKey = progressCardKey(api, url)
            val time = convertTime(wire.timeMs, session, now)
            val record = if (wire.finishedRemoved) {
                CardRecord(cardKey, null, time, finishedRemoved = true)
            } else {
                val episode = wire.episode ?: continue
                val epKey = progressEpisodeKey(api, url, canonicalDub(wire.dubKey), wire.season, episode)
                CardRecord(cardKey, epKey, time, finishedRemoved = false)
            }
            val next = temp.applyRemote(ProgressRemoteEntry.Card(record))
            if (next != temp) changed++
            temp = next
        }
        for (wire in page.positions) {
            val api = canonicalApi(wire.apiName)
            val url = canonicalUrl(wire.url) ?: continue
            val epKey = progressEpisodeKey(api, url, canonicalDub(wire.dubKey), wire.season, wire.episode)
            val time = if (wire.dated) convertTime(wire.timeMs, session, now) else 0L
            val record = PositionRecord(
                episodeKey = epKey,
                positionMs = wire.positionMs.coerceAtLeast(0L),
                durationMs = wire.durationMs.coerceAtLeast(0L),
                timeMs = time,
                dated = wire.dated,
            )
            val next = temp.applyRemote(ProgressRemoteEntry.Position(record))
            if (next != temp) changed++
            temp = next
        }
        return changed
    }

    private fun applyRemoteCardLocked(
        current: PersistedProgress,
        wire: ProgressCardWire,
        session: SyncSession,
    ): CardApply {
        val api = canonicalApi(wire.apiName)
        val url = canonicalUrl(wire.url) ?: return CardApply(current, ApplyOutcome.SKIPPED)
        val cardKey = progressCardKey(api, url)
        val now = clock()
        val timeMs = convertTime(wire.timeMs, session, now)
        if (wire.finishedRemoved) {
            val existing = current.cardInfos[cardKey]
                ?: return CardApply(current, ApplyOutcome.SKIPPED)
            if (existing.apiName != api || existing.url != url) {
                return CardApply(current, ApplyOutcome.SKIPPED)
            }
            val wireRemovedAt = current.rawManualRemoved[wire.parentId]
            if (wireRemovedAt != null && timeMs <= wireRemovedAt + ProgressSyncState.EQUAL_WINDOW_MS) {
                return CardApply(current, ApplyOutcome.SKIPPED)
            }
            val localId = existing.takeIf { it.localParentKnown }?.parentId
                ?: current.rawParents.entries.firstOrNull { it.value == cardKey }?.key
            val record = CardRecord(cardKey, null, timeMs, finishedRemoved = true)
            val nextState = current.state.applyRemote(ProgressRemoteEntry.Card(record))
            if (nextState == current.state) return CardApply(current, ApplyOutcome.IGNORED)
            val updated = current.copy(state = nextState)
            if (nextState.cards[cardKey] != current.state.cards[cardKey]) {
                if (localId != null) {
                    TvLinkProgressHooks.suppressHooks { port.removeResume(localId) }
                }
                return CardApply(updated, ApplyOutcome.APPLIED)
            }
            return CardApply(updated, ApplyOutcome.DEFERRED)
        }
        return applyCardCoreLocked(current, wire, timeMs, heal = false)
    }

    /** Is anything at all stored under this parent id (header, resume, mapping, tombstone)? */
    private fun parentSlotOccupiedLocked(current: PersistedProgress, parentId: Int): Boolean =
        readHeaderWithFallback(parentId) != null ||
            current.rawParents.containsKey(parentId) ||
            current.cardInfos.values.any { it.localParentKnown && it.parentId == parentId } ||
            (try { port.readResume(parentId) } catch (_: Throwable) { null }) != null ||
            current.rawManualRemoved.containsKey(parentId)

    /** True when [episodeId] belongs to another episode key (mapped or pending): never adopt it. */
    private fun episodeIdMappedElsewhereLocked(current: PersistedProgress, episodeId: Int, epKey: String): Boolean =
        (current.rawEpisodes[episodeId]?.let { it != epKey } ?: false) ||
            current.pendingPositions.containsKey(episodeId) ||
            current.episodeInfos.entries.any { it.value.episodeId == episodeId && it.key != epKey }

    /**
     * One rule for both devices (fix pass 4):
     *  A. parent id proven: a local mapping, or the header under wire.parentId has the same card key, or the slot is free;
     *  B. episode id: the local mapping wins; else with a proven parent whose id == wire.parentId adopt wire.episodeId
     *     unless it is mapped to another episode (an unmapped stored position there is merged as undated);
     *  C. proven parent with another local id and no local episode id: stays in the sync state only.
     * [heal] re-runs an entry that already sits in the state, so a load / session open completes what an earlier
     * order or an older build left unwritten.
     */
    private fun applyCardCoreLocked(
        current: PersistedProgress,
        wire: ProgressCardWire,
        timeMs: Long,
        heal: Boolean,
    ): CardApply {
        val api = canonicalApi(wire.apiName)
        val url = canonicalUrl(wire.url) ?: return CardApply(current, ApplyOutcome.SKIPPED)
        val cardKey = progressCardKey(api, url)
        val now = clock()
        val episode = wire.episode ?: return CardApply(current, ApplyOutcome.SKIPPED)
        val wireEpisodeId = wire.episodeId ?: return CardApply(current, ApplyOutcome.SKIPPED)
        if (!port.isTv && !port.hasExtension(api)) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val dub = canonicalDub(wire.dubKey)
        val epKey = progressEpisodeKey(api, url, dub, wire.season, episode)
        val rawEpisodeMapping = current.rawEpisodes[wireEpisodeId]
        if (rawEpisodeMapping != null && rawEpisodeMapping != epKey) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val existingCardInfo = current.cardInfos[cardKey]
        val localEp = current.episodeInfos[epKey]
        if (existingCardInfo != null && (existingCardInfo.apiName != api || existingCardInfo.url != url)) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val tombstonedAt = listOfNotNull(
            current.rawManualRemoved[existingCardInfo?.parentId ?: wire.parentId],
            current.rawManualRemoved[wire.parentId],
        ).maxOrNull()
        if (tombstonedAt != null && timeMs <= tombstonedAt + ProgressSyncState.EQUAL_WINDOW_MS) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        // ---- A: is the parent id proven? ----
        val trustedParentId = existingCardInfo?.takeIf { it.localParentKnown }?.parentId
            ?: current.rawParents.entries.firstOrNull { it.value == cardKey }?.key
        val candidateParentId = trustedParentId ?: wire.parentId
        val existingRawParent = current.rawParents[candidateParentId]
        if (existingRawParent != null && existingRawParent != cardKey) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val localHeader = readHeaderWithFallback(candidateParentId)
        if (localHeader != null) {
            val localHeaderApi = canonicalApi(localHeader.apiName)
            val localHeaderUrl = canonicalUrl(localHeader.url) ?: return CardApply(current, ApplyOutcome.SKIPPED)
            if (progressCardKey(localHeaderApi, localHeaderUrl) != cardKey) {
                return CardApply(current, ApplyOutcome.SKIPPED)
            }
        }
        val parentId = candidateParentId
        var parentKnown = trustedParentId != null || localHeader != null
        var importedParentNow = false
        if (!parentKnown) {
            // A local episode id without a proven parent is somebody else's data: leave it.
            if (localEp?.episodeId != null) return CardApply(current, ApplyOutcome.SKIPPED)
            if (wire.meta != null && !parentSlotOccupiedLocked(current, parentId)) {
                parentKnown = true
                importedParentNow = true
            } else {
                return CardApply(current, ApplyOutcome.SKIPPED)
            }
        }
        // ---- B / C: episode id ----
        var effectiveLocalEpisodeId = localEp?.episodeId
        var adoptedEpisode = false
        if (effectiveLocalEpisodeId == null && parentKnown && parentId == wire.parentId &&
            !episodeIdMappedElsewhereLocked(current, wireEpisodeId, epKey)
        ) {
            effectiveLocalEpisodeId = wireEpisodeId
            adoptedEpisode = true
        }
        val localEpisodeId = effectiveLocalEpisodeId
        val localParentKnown = parentKnown
        val resolvedCardInfo = run {
            var info = existingCardInfo
            if (localHeader != null) {
                val headerCard = headerInfo(localHeader, parentId)
                if (headerCard != null && (info == null || !info.localParentKnown || info.parentId != parentId)) {
                    info = headerCard
                }
            }
            info ?: PersistedCardInfo(
                apiName = api,
                url = url,
                parentId = parentId,
                localParentKnown = localParentKnown,
                typeName = wire.meta?.type?.name ?: WireMediaType.Others.name,
                name = wire.meta?.name?.let { cleanProgressLabel(it, 256) }?.ifBlank { api } ?: api,
                poster = canonicalPoster(wire.meta?.poster),
                cacheTimeMs = (wire.meta?.cacheTimeMs ?: 0L).coerceAtLeast(0L),
                imported = importedParentNow,
            )
        }
        var updatedCardInfo = resolvedCardInfo.copy(
            parentId = parentId,
            localParentKnown = resolvedCardInfo.localParentKnown || localParentKnown,
            imported = resolvedCardInfo.imported || importedParentNow,
        )
        var headerWrite: ProgressStoredHeader? = null
        if (localParentKnown && localHeader == null && (existingCardInfo == null || !existingCardInfo.localParentKnown)) {
            wire.meta?.let { meta ->
                val metaName = cleanProgressLabel(meta.name, 256).ifBlank { api }
                val metaPoster = canonicalPoster(meta.poster)
                updatedCardInfo = updatedCardInfo.copy(
                    typeName = meta.type.name,
                    name = metaName,
                    poster = metaPoster,
                    cacheTimeMs = meta.cacheTimeMs.coerceAtLeast(0L),
                )
                headerWrite = storedHeader(updatedCardInfo)
            }
        } else if (existingCardInfo != null && localHeader == null) {
            headerWrite = storedHeader(updatedCardInfo)
        }
        val resolvedEpisodeInfo = if (localEp != null) {
            localEp.copy(
                parentId = if (localEp.parentId == 0) parentId else localEp.parentId,
                episodeId = localEp.episodeId ?: if (adoptedEpisode) wireEpisodeId else null,
                remoteEpisodeId = localEp.remoteEpisodeId ?: wireEpisodeId,
                imported = localEp.imported || adoptedEpisode,
            )
        } else {
            PersistedEpisodeInfo(
                apiName = api,
                url = url,
                dubKey = dub,
                parentId = parentId,
                episodeId = if (adoptedEpisode) wireEpisodeId else null,
                episode = episode,
                season = wire.season,
                remoteEpisodeId = wireEpisodeId,
                imported = adoptedEpisode,
            )
        }
        val record = CardRecord(cardKey, epKey, timeMs, finishedRemoved = false)
        val nextState = current.state.applyRemote(ProgressRemoteEntry.Card(record))
        val needsUpstream = adoptedEpisode || heal
        if (nextState == current.state && !needsUpstream) return CardApply(current, ApplyOutcome.IGNORED)
        val updated = current.copy(
            state = nextState,
            cardInfos = current.cardInfos + (cardKey to updatedCardInfo),
            episodeInfos = current.episodeInfos + (epKey to resolvedEpisodeInfo),
            rawParents = if (localParentKnown) current.rawParents + (parentId to cardKey) else current.rawParents,
            rawEpisodes = if (localEpisodeId != null) current.rawEpisodes + (localEpisodeId to epKey) else current.rawEpisodes,
            rawManualRemoved = current.rawManualRemoved - parentId - wire.parentId,
        )
        if (nextState.cards[cardKey] != current.state.cards[cardKey] || needsUpstream) {
            headerWrite?.let { header ->
                val hadHeader = heal && (try { port.readHeader(parentId) } catch (_: Throwable) { null }) != null
                if (localParentKnown && !hadHeader) {
                    TvLinkProgressHooks.suppressHooks { port.writeHeader(parentId, header) }
                    if (heal) healWrote = true
                }
            }
            val winning = nextState.cards[cardKey]
            val storedResume = if (heal && localEpisodeId != null) try { port.readResume(parentId) } catch (_: Throwable) { null } else null
            val resumeAlreadyThere = storedResume != null && storedResume.episodeId == localEpisodeId &&
                winning != null && storedResume.updateTime == winning.timeMs
            if (winning != null && !winning.finishedRemoved && localParentKnown && localEpisodeId != null && !resumeAlreadyThere) {
                if (heal) healWrote = true
                TvLinkProgressHooks.suppressHooks {
                    port.writeResume(
                        ProgressStoredResume(
                            parentId = parentId,
                            episodeId = localEpisodeId,
                            episode = resolvedEpisodeInfo.episode,
                            season = resolvedEpisodeInfo.season,
                            updateTime = winning.timeMs,
                            isFromDownload = false,
                        ),
                    )
                }
            }
            if (adoptedEpisode && localEpisodeId != null) {
                // Position arrived first (or is unmapped locally): write what the state holds.
                nextState.positions[epKey]?.let { pos ->
                    val stored = try { port.readPosition(localEpisodeId) } catch (_: Throwable) { null }
                    if (stored == null || stored.positionMs != pos.positionMs || stored.durationMs != pos.durationMs) {
                        if (heal) healWrote = true
                        TvLinkProgressHooks.suppressHooks {
                            port.writePosition(localEpisodeId, pos.positionMs, pos.durationMs)
                        }
                    }
                }
            }
            return CardApply(updated, ApplyOutcome.APPLIED)
        }
        return CardApply(updated, ApplyOutcome.DEFERRED)
    }

    private fun applyRemotePositionLocked(
        current: PersistedProgress,
        wire: ProgressPositionWire,
        session: SyncSession,
    ): PositionApply {
        val now = clock()
        val timeMs = if (wire.dated) convertTime(wire.timeMs, session, now) else 0L
        return applyPositionCoreLocked(current, wire, timeMs, heal = false)
    }

    private fun applyPositionCoreLocked(
        current: PersistedProgress,
        wire: ProgressPositionWire,
        timeMs: Long,
        heal: Boolean,
    ): PositionApply {
        val api = canonicalApi(wire.apiName)
        val url = canonicalUrl(wire.url) ?: return PositionApply(current, ApplyOutcome.SKIPPED)
        if (!port.isTv && !port.hasExtension(api)) {
            return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        val dub = canonicalDub(wire.dubKey)
        val cardKey = progressCardKey(api, url)
        val epKey = progressEpisodeKey(api, url, dub, wire.season, wire.episode)
        val rawMapping = current.rawEpisodes[wire.episodeId]
        if (rawMapping != null && rawMapping != epKey) {
            return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        val localEp = current.episodeInfos[epKey]
        if (localEp != null && (localEp.apiName != api || localEp.url != url)) {
            return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        var localEpisodeId = localEp?.episodeId
        var adoptedEpisode = false
        if (localEpisodeId == null) {
            val cardInfo = current.cardInfos[cardKey]
            val trusted = cardInfo?.takeIf { it.localParentKnown }?.parentId
                ?: current.rawParents.entries.firstOrNull { it.value == cardKey }?.key
            val wireParent = wire.parentId
            val headerOk = wireParent != null && readHeaderWithFallback(wireParent)?.let {
                val hApi = canonicalApi(it.apiName)
                val hUrl = canonicalUrl(it.url)
                hUrl != null && progressCardKey(hApi, hUrl) == cardKey
            } == true
            val parentKnown = trusted != null || headerOk
            val parentId = trusted ?: wire.parentId
            if (episodeIdMappedElsewhereLocked(current, wire.episodeId, epKey)) {
                return PositionApply(current, ApplyOutcome.SKIPPED)
            }
            if (parentKnown && parentId != null && parentId == wire.parentId) {
                localEpisodeId = wire.episodeId // B: free, or only an unmapped position there (merged as undated)
                adoptedEpisode = true
            } else if (!parentKnown &&
                (try { port.readPosition(wire.episodeId) } catch (_: Throwable) { null }) != null
            ) {
                return PositionApply(current, ApplyOutcome.SKIPPED) // somebody else's stored position
            }
        }
        val resolvedEpInfo = if (localEp != null) {
            localEp.copy(
                remoteEpisodeId = localEp.remoteEpisodeId ?: wire.episodeId,
                episodeId = localEp.episodeId ?: if (adoptedEpisode) wire.episodeId else null,
                imported = localEp.imported || adoptedEpisode,
            )
        } else {
            PersistedEpisodeInfo(
                apiName = api,
                url = url,
                dubKey = dub,
                parentId = wire.parentId ?: 0,
                episodeId = if (adoptedEpisode) wire.episodeId else null,
                imported = adoptedEpisode,
                episode = wire.episode,
                season = wire.season,
                remoteEpisodeId = wire.episodeId,
            )
        }
        val record = PositionRecord(
            episodeKey = epKey,
            positionMs = wire.positionMs.coerceAtLeast(0L),
            durationMs = wire.durationMs.coerceAtLeast(0L),
            timeMs = if (wire.dated) timeMs else 0L,
            dated = wire.dated,
        )
        var baseState = current.state
        if (baseState.positions[epKey] == null && localEpisodeId != null) {
            val legacy = try { port.readPosition(localEpisodeId) } catch (_: Throwable) { null }
            if (legacy != null) {
                baseState = baseState.applyRemote(
                    ProgressRemoteEntry.Position(
                        PositionRecord(
                            episodeKey = epKey,
                            positionMs = legacy.positionMs.coerceAtLeast(0L),
                            durationMs = legacy.durationMs.coerceAtLeast(0L),
                            timeMs = 0L,
                            dated = false,
                        ),
                    ),
                )
            }
        }
        val nextState = baseState.applyRemote(ProgressRemoteEntry.Position(record))
        val needsUpstream = adoptedEpisode || heal
        if (nextState == current.state && !needsUpstream) return PositionApply(current, ApplyOutcome.IGNORED)
        val updated = current.copy(
            state = nextState,
            episodeInfos = current.episodeInfos + (epKey to resolvedEpInfo),
            rawEpisodes = if (localEpisodeId != null) current.rawEpisodes + (localEpisodeId to epKey) else current.rawEpisodes,
        )
        val posChanged = nextState.positions[epKey] != current.state.positions[epKey]
        if (posChanged || needsUpstream) {
            if (localEpisodeId != null) {
                nextState.positions[epKey]?.let { winning ->
                    val stored = try { port.readPosition(localEpisodeId) } catch (_: Throwable) { null }
                    if (stored == null || stored.positionMs != winning.positionMs || stored.durationMs != winning.durationMs) {
                        if (heal) healWrote = true
                        TvLinkProgressHooks.suppressHooks {
                            port.writePosition(localEpisodeId, winning.positionMs, winning.durationMs)
                        }
                    }
                }
            }
            return PositionApply(updated, ApplyOutcome.APPLIED)
        }
        return PositionApply(updated, ApplyOutcome.DEFERRED)
    }

    /**
     * Self-heal: entries that sit in the state but never reached the real store (an order that failed once,
     * an older build, a header written before the card) are re-run through the same rule. A hand-removed card
     * is a tombstone, not a live card, so it is never brought back.
     */
    /**
     * Cards whose header an older build could not recognise (opaque title urls) were never mapped: their
     * positions sat in pendingPositions and never synced. Now that the header is recognised, map them without a
     * new viewing; the pending position is folded in by resumeWriteLocked and any stored one is ingested.
     */
    private fun mapUnrecognisedUpstreamLocked(start: PersistedProgress): PersistedProgress {
        var cur = start
        val ids = try { port.readResumeIds() } catch (_: Throwable) { return start }
        val now = clock()
        val newEpKeys = ArrayList<String>()
        for (id in ids) {
            if (cur.rawParents.containsKey(id) || cur.rawManualRemoved.containsKey(id)) continue
            val r = try { port.readResume(id) } catch (_: Throwable) { null } ?: continue
            val next = resumeWriteLocked(cur, id, r.episodeId, r.episode, r.season, r.updateTime, now) ?: continue
            cur = next
            cur.state.cards[cur.rawParents[id] ?: continue]?.episodeKey?.let { newEpKeys += it }
        }
        if (newEpKeys.isNotEmpty()) cur = reconcileKeysLocked(cur, newEpKeys, emptyList())
        return cur
    }

    private fun healLocked(start: PersistedProgress): PersistedProgress {
        var cur = mapUnrecognisedUpstreamLocked(start)
        for ((cardKey, card) in cur.state.cards.toMap()) {
            if (card.finishedRemoved) continue
            val epKey = card.episodeKey ?: continue
            val info = cur.cardInfos[cardKey] ?: continue
            val ep = cur.episodeInfos[epKey] ?: continue
            val remoteEp = ep.remoteEpisodeId ?: ep.episodeId ?: continue
            val wireParent = if (info.localParentKnown && ep.parentId == 0) info.parentId else ep.parentId.takeIf { it != 0 } ?: info.parentId
            val localParentMissing = !info.localParentKnown
            val resolved = info.localParentKnown && ep.episodeId != null
            val missingUpstream = resolved && (info.imported || ep.imported) &&
                (try { port.readResume(info.parentId) } catch (_: Throwable) { null }) == null &&
                !cur.rawManualRemoved.containsKey(info.parentId) && !pendingRemovals.containsKey(info.parentId)
            if (!(localParentMissing || ep.episodeId == null || missingUpstream)) continue
            val wire = ProgressCardWire(
                apiName = info.apiName, url = info.url, dubKey = ep.dubKey,
                parentId = wireParent, episodeId = remoteEp, episode = ep.episode, season = ep.season,
                timeMs = card.timeMs, finishedRemoved = false,
                meta = ProgressCardMetaWire(wireTypeFromName(info.typeName), info.name, info.poster, info.cacheTimeMs),
            )
            val r = try { applyCardCoreLocked(cur, wire, card.timeMs, heal = true) } catch (_: Throwable) { null } ?: continue
            cur = r.data
            cur.state.positions[epKey]?.let { pos ->
                val pw = ProgressPositionWire(
                    apiName = info.apiName, url = info.url, dubKey = ep.dubKey, parentId = wireParent,
                    episodeId = remoteEp, episode = ep.episode, season = ep.season,
                    positionMs = pos.positionMs, durationMs = pos.durationMs, timeMs = pos.timeMs, dated = pos.dated,
                )
                cur = applyPositionCoreLocked(cur, pw, pos.timeMs, heal = true).data
            }
        }
        return cur
    }

    private fun toWireCard(card: CardRecord, data: PersistedProgress): ProgressCardWire? {
        val info = data.cardInfos[card.cardKey] ?: return null
        val api = cleanProgressLabel(info.apiName, 256).ifBlank { return null }
        val url = canonicalUrl(info.url) ?: return null
        if (progressCardKey(api, url) != card.cardKey) return null
        val meta = ProgressCardMetaWire(
            type = wireTypeFromName(info.typeName),
            name = cleanProgressLabel(info.name, 256).ifBlank { api },
            poster = canonicalPoster(info.poster),
            cacheTimeMs = info.cacheTimeMs.coerceAtLeast(0L),
        )
        if (card.finishedRemoved) {
            return ProgressCardWire(
                apiName = api,
                url = url,
                dubKey = null,
                parentId = info.parentId,
                episodeId = null,
                episode = null,
                season = null,
                timeMs = card.timeMs.coerceAtLeast(0L),
                finishedRemoved = true,
                meta = meta,
            )
        }
        val epKey = card.episodeKey ?: return null
        val ep = data.episodeInfos[epKey] ?: return null
        val wireEpisodeId = ep.episodeId ?: ep.remoteEpisodeId ?: return null
        return ProgressCardWire(
            apiName = api,
            url = url,
            dubKey = ep.dubKey,
            parentId = info.parentId,
            episodeId = wireEpisodeId,
            episode = ep.episode,
            season = ep.season,
            timeMs = card.timeMs.coerceAtLeast(0L),
            finishedRemoved = false,
            meta = meta,
        ).takeIf { com.lagradost.cloudstream3.lanlink.wire.ProgressWirePager.cardFits(it) } // too long: this entry only
    }

    private fun toWirePosition(pos: PositionRecord, data: PersistedProgress): ProgressPositionWire? {
        val ep = data.episodeInfos[pos.episodeKey] ?: return null
        val api = cleanProgressLabel(ep.apiName, 256).ifBlank { return null }
        val url = canonicalUrl(ep.url) ?: return null
        if (progressEpisodeKey(api, url, ep.dubKey, ep.season, ep.episode) != pos.episodeKey) return null
        val wireEpisodeId = ep.episodeId ?: ep.remoteEpisodeId ?: return null
        return ProgressPositionWire(
            apiName = api,
            url = url,
            dubKey = ep.dubKey,
            parentId = ep.parentId,
            episodeId = wireEpisodeId,
            episode = ep.episode,
            season = ep.season,
            positionMs = pos.positionMs.coerceAtLeast(0L),
            durationMs = pos.durationMs.coerceAtLeast(0L),
            timeMs = if (pos.dated) pos.timeMs.coerceAtLeast(0L) else 0L,
            dated = pos.dated,
        ).takeIf { com.lagradost.cloudstream3.lanlink.wire.ProgressWirePager.positionFits(it) } // too long: this entry only
    }

    // ---- upstream mirroring for deferred/restore ----

    private fun syncUpstreamDiffLocked(oldData: PersistedProgress, newData: PersistedProgress) {
        val cardKeys = oldData.state.cards.keys + newData.state.cards.keys
        for (cardKey in cardKeys) {
            val old = oldData.state.cards[cardKey]
            val new = newData.state.cards[cardKey]
            if (old == new) continue
            val info = newData.cardInfos[cardKey] ?: oldData.cardInfos[cardKey]
            if (new == null || new.finishedRemoved) {
                if (info != null && info.localParentKnown) {
                    TvLinkProgressHooks.suppressHooks { port.removeResume(info.parentId) }
                }
            } else {
                writeCardUpstreamLocked(newData, new)
            }
        }
        val epKeys = oldData.state.positions.keys + newData.state.positions.keys
        for (epKey in epKeys) {
            val old = oldData.state.positions[epKey]
            val new = newData.state.positions[epKey]
            if (old == new || new == null) continue
            val ep = newData.episodeInfos[epKey] ?: continue
            val localEpisodeId = ep.episodeId ?: continue
            TvLinkProgressHooks.suppressHooks {
                port.writePosition(localEpisodeId, new.positionMs, new.durationMs)
            }
        }
    }

    private fun writeCardUpstreamLocked(data: PersistedProgress, card: CardRecord): Boolean {
        val info = data.cardInfos[card.cardKey] ?: return false
        if (!info.localParentKnown) return false
        if (card.finishedRemoved) {
            TvLinkProgressHooks.suppressHooks { port.removeResume(info.parentId) }
            return true
        }
        val epKey = card.episodeKey ?: return false
        val ep = data.episodeInfos[epKey] ?: return false
        val localEpisodeId = ep.episodeId ?: return false
        TvLinkProgressHooks.suppressHooks {
            if (port.readHeader(info.parentId) == null) port.writeHeader(info.parentId, storedHeader(info))
            port.writeResume(
                ProgressStoredResume(
                    parentId = info.parentId,
                    episodeId = localEpisodeId,
                    episode = ep.episode,
                    season = ep.season,
                    updateTime = card.timeMs,
                    isFromDownload = false,
                ),
            )
        }
        return true
    }


    /** The account was deleted: its sync state and backups go with it (it may come back as a new person). */
    fun onAccountDeleted(accountKey: String) {
        actor.execute {
            if (loadedProfileKey == accountKey) {
                flushTimer?.cancel(); flushTimer = null
                persistPending = false
                summaryPending = false
                data = null
                loadedProfileKey = null
                sessions.clear()
                activeRawEpisodeId = null
            }
            persistence.delete(accountKey)
        }
    }

    // ---- backups / restore ----

    /** Puts back the newest backup: sync state AND the real upstream values captured with it. */
    internal fun restoreLatestBackup(): Boolean = actor.call {
        val key = port.currentProfileKey() ?: return@call false
        val backup = persistence.latestBackup(key) ?: return@call false
        val old = ensureDataLocked() ?: return@call false
        TvLinkProgressHooks.suppressHooks {
            backup.upstream?.let { snap ->
                val keep = snap.resumes.map { it.parentId }.toSet()
                for (id in (try { port.readResumeIds() } catch (_: Throwable) { emptyList() })) {
                    if (id !in keep) port.removeResume(id)
                }
                for (r in snap.resumes) {
                    port.writeResume(
                        ProgressStoredResume(r.parentId, r.episodeId, r.episode, r.season, r.updateTime, r.isFromDownload),
                    )
                }
                for (p in snap.positions) port.writePosition(p.episodeId, p.positionMs, p.durationMs)
            }
        }
        val restored = backup.copy(
            firstSyncBackupDone = old.firstSyncBackupDone || backup.firstSyncBackupDone,
            upstream = null,
        ).let { it.copy(state = it.state.clearActive()) }
        if (backup.upstream == null) syncUpstreamDiffLocked(old, restored)
        persistLocked(restored, now = true)
        summaryPending = true
        flushLocked()
        log("progress sync restore cards=${restored.state.cards.size} positions=${restored.state.positions.size}")
        true
    }

    // ---- testing helpers ----
    internal fun onLocalPosWriteForTest(
        episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long, accountKey: String? = null,
    ) = onLocalPosWrite(episodeId, positionMs, durationMs, nowMs, accountKey)

    internal fun onLocalResumeWriteForTest(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        nowMs: Long,
        accountKey: String? = null,
    ) = onLocalResumeWrite(parentId, episodeId, episode, season, null, nowMs, accountKey)

    internal fun onLocalResumeRemovedForTest(
        parentId: Int, finishedByPlayer: Boolean, nowMs: Long, accountKey: String? = null,
    ) = onLocalResumeRemoved(parentId, finishedByPlayer, nowMs, accountKey)

    internal fun onLocalAllResumeRemovedForTest(nowMs: Long, accountKey: String? = null) =
        onLocalAllResumeRemoved(nowMs, accountKey)
}
