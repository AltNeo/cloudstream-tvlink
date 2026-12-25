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

/**
 * App-side progress sync manager. Pure merge rules live in :lanlink; this class adapts exact
 * identities/upstream keys, clock exchange, paging, active-player deferral, local-only hand
 * removal, finish syncing, settings gating and local backups.
 */
internal class TvLinkProgressSyncManager(
    private val port: ProgressUpstreamPort,
    private val persistence: ProgressPersistence,
    private val transport: ProgressSyncTransport,
    private val profileKey: () -> String? = { "default" },
    private val authorizePeer: (String) -> Boolean = { true },
    private val isSyncEnabled: (String) -> Boolean = { true },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val log: (String) -> Unit = { progressLog(it) },
) : ProgressHookListener, ProgressSyncTvHook, ProgressSyncPhoneHook {
    private data class SyncSession(
        val peerId: String,
        val token: String,
        val generation: Long,
        val profileKey: String,
        var offsetMs: Long? = null,
        var receivedEntries: Int = 0,
        var largeMergeBackupDone: Boolean = false,
        var activated: Boolean = false,
    )

    private enum class ApplyOutcome { APPLIED, DEFERRED, SKIPPED, IGNORED }

    private data class CardApply(val data: PersistedProgress, val outcome: ApplyOutcome)
    private data class PositionApply(val data: PersistedProgress, val outcome: ApplyOutcome)

    private val lock = Any()
    private var data: PersistedProgress? = null
    private var loadedProfileKey: String? = null
    private val sessions = LinkedHashMap<String, SyncSession>()
    private var activeRawEpisodeId: Int? = null

    // ---- test/diagnostic accessors (no keys/titles) ----
    internal fun currentState(): ProgressSyncState? = synchronized(lock) { ensureDataLocked()?.state }
    internal fun currentCardInfoCount(): Int = synchronized(lock) { ensureDataLocked()?.cardInfos?.size ?: 0 }
    internal fun currentBackupCount(): Int = synchronized(lock) {
        loadedProfileKey?.let { persistence.backupCount(it) } ?: 0
    }

    private fun sessionKey(peerId: String, token: String, generation: Long): String =
        "$peerId\u0000$token\u0000$generation"

    private fun ensureDataLocked(): PersistedProgress? {
        val key = profileKey() ?: return null
        if (loadedProfileKey == key && data != null) return data
        val loaded = persistence.load(key)
        val resolved = if (loaded != null) {
            val cleared = loaded.state.clearActive()
            if (cleared != loaded.state) loaded.copy(state = cleared) else loaded
        } else {
            initializeFromUpstreamLocked()
        }
        data = resolved
        loadedProfileKey = key
        persistence.save(key, resolved)
        return resolved
    }

    private fun persistLocked(updated: PersistedProgress) {
        val key = loadedProfileKey ?: profileKey() ?: return
        data = updated
        loadedProfileKey = key
        persistence.save(key, updated)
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
    internal fun localPositionTimeMs(episodeId: Int): Long? = synchronized(lock) {
        val current = ensureDataLocked() ?: return null
        val epKey = current.rawEpisodes[episodeId] ?: return null
        val pos = current.state.positions[epKey] ?: return null
        if (pos.dated) pos.timeMs else null
    }

    private fun canonicalApi(raw: String): String =
        cleanProgressLabel(raw, 256).ifBlank { "Provider" }

    private fun canonicalUrl(raw: String): String? {
        val cleaned = cleanProgressLabel(normalizeProgressUrl(raw), 8192)
        if (cleaned.isBlank()) return null
        return try {
            com.lagradost.cloudstream3.lanlink.wire.HandoffValidation.validateUrl("progressUrl", cleaned)
            cleaned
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
            typeName = header.typeName,
            name = name,
            poster = canonicalPoster(header.poster),
            cacheTimeMs = header.cacheTimeMs.coerceAtLeast(0L),
        )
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
            val header = try { port.readHeader(parentId) } catch (_: Throwable) { null } ?: continue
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
                info.apiName, info.url, dub, parentId, episodeId, episode, resume.season,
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

    // ---- local hooks ----

    override fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long) {
        if (durationMs < 30_000L) return
        synchronized(lock) {
            val current = ensureDataLocked() ?: return
            val epKey = current.rawEpisodes[episodeId]
            val info = epKey?.let { current.episodeInfos[it] }
            if (epKey != null && info?.episodeId == episodeId) {
                val nextState = current.state.localPosition(
                    epKey, positionMs.coerceAtLeast(0L), durationMs.coerceAtLeast(0L), nowMs, dated = true,
                )
                var updated = current.copy(
                    state = nextState,
                    pendingPositions = current.pendingPositions - episodeId,
                )
                updated = applyActiveIfNeeded(updated, episodeId, epKey)
                persistLocked(updated)
                sendSummaryToLiveLocked(updated)
            } else {
                val updated = current.copy(
                    pendingPositions = current.pendingPositions + (
                        episodeId to PendingPosition(
                            positionMs.coerceAtLeast(0L),
                            durationMs.coerceAtLeast(0L),
                            nowMs,
                            dated = true,
                        )
                    ),
                )
                persistLocked(updated)
            }
        }
    }

    override fun onLocalResumeWrite(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
        nowMs: Long,
    ) {
        val header = try { port.readHeader(parentId) } catch (_: Throwable) { null } ?: return
        synchronized(lock) {
            val current = ensureDataLocked() ?: return
            val info = headerInfo(header, parentId) ?: return
            val cardKey = progressCardKey(info.apiName, info.url)
            val dub = if (info.typeName == "Anime" || info.typeName == "AnimeMovie") {
                canonicalDub(port.dubKey(parentId))
            } else null
            var nextState = current.state
            var episodeInfos = current.episodeInfos
            var rawEpisodes = current.rawEpisodes
            var pending = current.pendingPositions
            val cardTime = (updateTime ?: nowMs).coerceAtLeast(0L)
            var epKey: String? = null
            if (episodeId != null) {
                val episodeNumber = episode ?: 0
                val key = progressEpisodeKey(info.apiName, info.url, dub, season, episodeNumber)
                epKey = key
                val epInfo = PersistedEpisodeInfo(
                    info.apiName, info.url, dub, parentId, episodeId, episodeNumber, season,
                )
                episodeInfos = episodeInfos + (key to epInfo)
                rawEpisodes = rawEpisodes + (episodeId to key)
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
                rawParents = current.rawParents + (parentId to cardKey),
                pendingPositions = pending,
            )
            if (episodeId != null && epKey != null) {
                updated = applyActiveIfNeeded(updated, episodeId, epKey)
            }
            persistLocked(updated)
            sendSummaryToLiveLocked(updated)
        }
    }

    private fun applyActiveIfNeeded(data: PersistedProgress, episodeId: Int, epKey: String): PersistedProgress {
        if (activeRawEpisodeId != episodeId) return data
        val info = data.episodeInfos[epKey] ?: return data
        val cardKey = progressCardKey(info.apiName, info.url)
        return data.copy(state = data.state.setActive(cardKey, epKey))
    }

    override fun onLocalResumeRemoved(parentId: Int, finishedByPlayer: Boolean, nowMs: Long) {
        synchronized(lock) {
            val current = ensureDataLocked() ?: return
            val header = try { port.readHeader(parentId) } catch (_: Throwable) { null }
            val cardKey = current.rawParents[parentId]
                ?: header?.let { headerInfo(it, parentId) }?.let { progressCardKey(it.apiName, it.url) }
                ?: return
            var updated = current
            if (updated.cardInfos[cardKey] == null && header != null) {
                val info = headerInfo(header, parentId) ?: return
                updated = updated.copy(cardInfos = updated.cardInfos + (cardKey to info))
            }
            updated = if (finishedByPlayer) {
                updated.copy(
                    rawParents = updated.rawParents + (parentId to cardKey),
                    state = updated.state.localFinishRemove(cardKey, nowMs.coerceAtLeast(0L)),
                )
            } else {
                updated.copy(state = updated.state.localManualRemove(cardKey, nowMs.coerceAtLeast(0L)))
            }
            persistLocked(updated)
            sendSummaryToLiveLocked(updated)
        }
    }

    override fun onLocalAllResumeRemoved(nowMs: Long) {
        synchronized(lock) {
            val current = ensureDataLocked() ?: return
            val keys = (current.rawParents.values + current.state.cards.keys).distinct()
            if (keys.isEmpty()) return
            val updated = current.copy(
                state = current.state.localManualRemoveAll(keys, nowMs.coerceAtLeast(0L)),
            )
            persistLocked(updated)
            sendSummaryToLiveLocked(updated)
        }
    }

    // ---- active player tracking ----

    fun onPlayerActive(episodeId: Int?) {
        if (episodeId == null) {
            onPlayerClosed()
            return
        }
        synchronized(lock) {
            activeRawEpisodeId = episodeId
            val current = ensureDataLocked() ?: return
            val epKey = current.rawEpisodes[episodeId] ?: return
            val info = current.episodeInfos[epKey] ?: return
            val cardKey = progressCardKey(info.apiName, info.url)
            val updated = current.copy(state = current.state.setActive(cardKey, epKey))
            persistLocked(updated)
        }
    }

    fun onPlayerClosed() {
        synchronized(lock) {
            activeRawEpisodeId = null
            val current = ensureDataLocked() ?: return
            val before = current.state
            val after = before.clearActive()
            if (after == before) return
            val updated = current.copy(state = after)
            syncUpstreamDiffLocked(current, updated)
            persistLocked(updated)
            sendSummaryToLiveLocked(updated)
        }
    }

    // ---- sync sessions / wire ----

    override fun onProgressSessionOpened(peerId: String, token: String, generation: Long) {
        synchronized(lock) {
            if (!authorizePeer(peerId)) return
            val current = ensureDataLocked() ?: return
            val key = loadedProfileKey ?: return
            val session = SyncSession(peerId, token, generation, key)
            sessions[sessionKey(peerId, token, generation)] = session
            activateIfEnabledLocked(session)
        }
    }

    private fun activateIfEnabledLocked(session: SyncSession) {
        if (session.activated) return
        if (!isSyncEnabled(session.peerId) || !authorizePeer(session.peerId)) return
        val current = ensureDataLocked() ?: return
        if (session.profileKey != loadedProfileKey) return
        session.activated = true
        val backed = ensureFirstSyncBackupLocked(current)
        transport.sendClock(session.peerId, session.token, session.generation, ProgressClock(clock()))
        sendSummaryLocked(session, backed)
    }

    override fun onProgressSessionClosed(peerId: String, token: String, generation: Long) {
        synchronized(lock) {
            sessions.remove(sessionKey(peerId, token, generation))
        }
    }

    override fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean {
        val handled = payload is ProgressClock || payload is ProgressSummaryPage ||
            payload is ProgressRequestPage || payload is ProgressEntryPage
        if (!handled) return false
        synchronized(lock) {
            if (!authorizePeer(peerId) || !isSyncEnabled(peerId)) return true
            val key = sessionKey(peerId, token, generation)
            val session = sessions[key] ?: return true
            val current = ensureDataLocked() ?: return true
            if (session.profileKey != loadedProfileKey) return true
            activateIfEnabledLocked(session)
            when (payload) {
                is ProgressClock -> {
                    session.offsetMs = progressClockOffset(payload.sentAtMs, clock())
                }
                is ProgressSummaryPage -> handleSummaryLocked(session, payload, current)
                is ProgressRequestPage -> handleRequestLocked(session, payload, current)
                is ProgressEntryPage -> handleEntryLocked(session, payload, current)
            }
        }
        return true
    }

    /** Called when the per-peer settings switch changes. */
    fun onSyncSettingChanged(peerId: String) {
        synchronized(lock) {
            if (!isSyncEnabled(peerId)) return
            sessions.values.filter { it.peerId == peerId }.forEach { activateIfEnabledLocked(it) }
        }
    }

    private fun ensureFirstSyncBackupLocked(current: PersistedProgress): PersistedProgress {
        if (current.firstSyncBackupDone) return current
        val key = loadedProfileKey ?: return current
        persistence.saveBackup(key, current)
        val updated = current.copy(firstSyncBackupDone = true)
        persistLocked(updated)
        log("progress sync backup cards=${updated.state.cards.size} positions=${updated.state.positions.size} reason=first")
        return updated
    }

    private fun sendSummaryToLiveLocked(current: PersistedProgress) {
        val key = loadedProfileKey ?: return
        for (session in sessions.values) {
            if (session.profileKey != key || !authorizePeer(session.peerId) || !isSyncEnabled(session.peerId)) {
                continue
            }
            activateIfEnabledLocked(session)
            if (session.activated) sendSummaryLocked(session, current)
        }
    }

    private fun sendSummaryLocked(session: SyncSession, current: PersistedProgress) {
        val snapshot = snapshot(current)
        val items = ProgressSync.summary(snapshot).map { ProgressSummaryItemWire(it.keyHash, it.timeMs) }
        val syncId = newId()
        for (page in ProgressWirePager.summaryPages(syncId, items)) {
            transport.sendSummaryPage(session.peerId, session.token, session.generation, page)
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
        for (requestPage in ProgressWirePager.requestPages(page.syncId, requests)) {
            transport.sendRequestPage(session.peerId, session.token, session.generation, requestPage)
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
        for (entryPage in pages) {
            transport.sendEntryPage(session.peerId, session.token, session.generation, entryPage)
        }
    }

    private fun handleEntryLocked(
        session: SyncSession,
        page: ProgressEntryPage,
        current: PersistedProgress,
    ) {
        val entryCount = page.cards.size + page.positions.size
        if (!session.largeMergeBackupDone && session.receivedEntries + entryCount > 20) {
            val key = loadedProfileKey
            if (key != null) {
                persistence.saveBackup(key, current)
                log("progress sync backup cards=${current.state.cards.size} positions=${current.state.positions.size} reason=large")
            }
            session.largeMergeBackupDone = true
        }
        session.receivedEntries += entryCount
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
        if (next != current) persistLocked(next)
        if (appliedCards + appliedPositions + deferred + skipped > 0) {
            log("progress sync cards=$appliedCards positions=$appliedPositions deferred=$deferred skipped=$skipped")
        }
    }

    private fun convertTime(
        remoteTimeMs: Long,
        session: SyncSession,
        nowMs: Long,
    ): Long = progressConvertRemoteTime(remoteTimeMs, session.offsetMs ?: 0L, nowMs).coerceAtLeast(0L)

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
            val localId = current.rawParents.entries.firstOrNull { it.value == cardKey }?.key
                ?: existing.parentId
            val record = CardRecord(cardKey, null, timeMs, finishedRemoved = true)
            val nextState = current.state.applyRemote(ProgressRemoteEntry.Card(record))
            if (nextState == current.state) return CardApply(current, ApplyOutcome.IGNORED)
            val updated = current.copy(state = nextState)
            val cardChanged = nextState.cards[cardKey] != current.state.cards[cardKey]
            if (cardChanged) {
                TvLinkProgressHooks.suppressHooks { port.removeResume(localId) }
                return CardApply(updated, ApplyOutcome.APPLIED)
            }
            return CardApply(updated, ApplyOutcome.DEFERRED)
        }
        val episode = wire.episode ?: return CardApply(current, ApplyOutcome.SKIPPED)
        val episodeId = wire.episodeId ?: return CardApply(current, ApplyOutcome.SKIPPED)
        if (!port.isTv && !port.hasExtension(api)) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val dub = canonicalDub(wire.dubKey)
        val epKey = progressEpisodeKey(api, url, dub, wire.season, episode)
        val rawEpisodeMapping = current.rawEpisodes[episodeId]
        if (rawEpisodeMapping != null && rawEpisodeMapping != epKey) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val localCard = current.cardInfos[cardKey]
        val localEp = current.episodeInfos[epKey]
        if (localCard != null && (localCard.apiName != api || localCard.url != url)) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val parentId = localCard?.parentId
            ?: current.rawParents.entries.firstOrNull { it.value == cardKey }?.key
            ?: wire.parentId
        val existingRawParent = current.rawParents[parentId]
        if (existingRawParent != null && existingRawParent != cardKey) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val localHeader = try { port.readHeader(parentId) } catch (_: Throwable) { null }
        if (localHeader != null) {
            val localHeaderApi = canonicalApi(localHeader.apiName)
            val localHeaderUrl = canonicalUrl(localHeader.url) ?: return CardApply(current, ApplyOutcome.SKIPPED)
            if (progressCardKey(localHeaderApi, localHeaderUrl) != cardKey) {
                return CardApply(current, ApplyOutcome.SKIPPED)
            }
        }
        if (localHeader == null && wire.meta == null) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val resolvedEpisodeId = localEp?.episodeId ?: episodeId
        val resolvedCardInfo = localCard ?: PersistedCardInfo(
            apiName = api,
            url = url,
            parentId = parentId,
            typeName = localHeader?.typeName ?: wire.meta?.type?.name ?: WireMediaType.Others.name,
            name = localHeader?.name ?: wire.meta?.name?.let { cleanProgressLabel(it, 256) }?.ifBlank { api } ?: api,
            poster = localHeader?.poster ?: canonicalPoster(wire.meta?.poster),
            cacheTimeMs = localHeader?.cacheTimeMs ?: (wire.meta?.cacheTimeMs ?: 0L).coerceAtLeast(0L),
        )
        var updatedCardInfo = resolvedCardInfo
        var headerWrite: ProgressStoredHeader? = null
        wire.meta?.let { meta ->
            if (localHeader == null || meta.cacheTimeMs > (localHeader.cacheTimeMs)) {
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
        }
        val resolvedEpisodeInfo = localEp ?: PersistedEpisodeInfo(
            apiName = api,
            url = url,
            dubKey = dub,
            parentId = parentId,
            episodeId = resolvedEpisodeId,
            episode = episode,
            season = wire.season,
        )
        val record = CardRecord(cardKey, epKey, timeMs, finishedRemoved = false)
        val nextState = current.state.applyRemote(ProgressRemoteEntry.Card(record))
        if (nextState == current.state) return CardApply(current, ApplyOutcome.IGNORED)
        var updated = current.copy(
            state = nextState,
            cardInfos = current.cardInfos + (cardKey to updatedCardInfo),
            episodeInfos = current.episodeInfos + (epKey to resolvedEpisodeInfo),
            rawParents = current.rawParents + (parentId to cardKey),
            rawEpisodes = current.rawEpisodes + (resolvedEpisodeId to epKey),
        )
        headerWrite?.let { header ->
            TvLinkProgressHooks.suppressHooks { port.writeHeader(parentId, header) }
        }
        val cardChanged = nextState.cards[cardKey] != current.state.cards[cardKey]
        if (cardChanged) {
            val winning = nextState.cards[cardKey]
            if (winning != null && !winning.finishedRemoved) {
                TvLinkProgressHooks.suppressHooks {
                    port.writeResume(
                        ProgressStoredResume(
                            parentId = parentId,
                            episodeId = resolvedEpisodeId,
                            episode = resolvedEpisodeInfo.episode,
                            season = resolvedEpisodeInfo.season,
                            updateTime = winning.timeMs,
                            isFromDownload = false,
                        ),
                    )
                }
            }
            updated = applyActiveIfNeededToData(updated, resolvedEpisodeId, epKey)
            return CardApply(updated, ApplyOutcome.APPLIED)
        }
        return CardApply(updated, ApplyOutcome.DEFERRED)
    }

    private fun applyActiveIfNeededToData(
        data: PersistedProgress,
        episodeId: Int,
        epKey: String,
    ): PersistedProgress = applyActiveIfNeeded(data, episodeId, epKey)

    private fun applyRemotePositionLocked(
        current: PersistedProgress,
        wire: ProgressPositionWire,
        session: SyncSession,
    ): PositionApply {
        val api = canonicalApi(wire.apiName)
        val url = canonicalUrl(wire.url) ?: return PositionApply(current, ApplyOutcome.SKIPPED)
        if (!port.isTv && !port.hasExtension(api)) {
            return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        val dub = canonicalDub(wire.dubKey)
        val epKey = progressEpisodeKey(api, url, dub, wire.season, wire.episode)
        val rawMapping = current.rawEpisodes[wire.episodeId]
        if (rawMapping != null && rawMapping != epKey) {
            return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        val localEp = current.episodeInfos[epKey]
        if (localEp != null && (localEp.apiName != api || localEp.url != url)) {
            return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        val resolvedEpisodeId = localEp?.episodeId ?: wire.episodeId
        val resolvedEpInfo = localEp ?: PersistedEpisodeInfo(
            apiName = api,
            url = url,
            dubKey = dub,
            parentId = wire.parentId ?: 0,
            episodeId = resolvedEpisodeId,
            episode = wire.episode,
            season = wire.season,
        )
        val now = clock()
        val timeMs = if (wire.dated) convertTime(wire.timeMs, session, now) else 0L
        val record = PositionRecord(
            episodeKey = epKey,
            positionMs = wire.positionMs.coerceAtLeast(0L),
            durationMs = wire.durationMs.coerceAtLeast(0L),
            timeMs = if (wire.dated) timeMs else 0L,
            dated = wire.dated,
        )
        val nextState = current.state.applyRemote(ProgressRemoteEntry.Position(record))
        if (nextState == current.state) return PositionApply(current, ApplyOutcome.IGNORED)
        var updated = current.copy(
            state = nextState,
            episodeInfos = current.episodeInfos + (epKey to resolvedEpInfo),
            rawEpisodes = current.rawEpisodes + (resolvedEpisodeId to epKey),
        )
        val posChanged = nextState.positions[epKey] != current.state.positions[epKey]
        if (posChanged) {
            nextState.positions[epKey]?.let { winning ->
                TvLinkProgressHooks.suppressHooks {
                    port.writePosition(resolvedEpisodeId, winning.positionMs, winning.durationMs)
                }
            }
            updated = applyActiveIfNeededToData(updated, resolvedEpisodeId, epKey)
            return PositionApply(updated, ApplyOutcome.APPLIED)
        }
        return PositionApply(updated, ApplyOutcome.DEFERRED)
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
        return ProgressCardWire(
            apiName = api,
            url = url,
            dubKey = ep.dubKey,
            parentId = info.parentId,
            episodeId = ep.episodeId,
            episode = ep.episode,
            season = ep.season,
            timeMs = card.timeMs.coerceAtLeast(0L),
            finishedRemoved = false,
            meta = meta,
        )
    }

    private fun toWirePosition(pos: PositionRecord, data: PersistedProgress): ProgressPositionWire? {
        val ep = data.episodeInfos[pos.episodeKey] ?: return null
        val api = cleanProgressLabel(ep.apiName, 256).ifBlank { return null }
        val url = canonicalUrl(ep.url) ?: return null
        if (progressEpisodeKey(api, url, ep.dubKey, ep.season, ep.episode) != pos.episodeKey) return null
        return ProgressPositionWire(
            apiName = api,
            url = url,
            dubKey = ep.dubKey,
            parentId = ep.parentId,
            episodeId = ep.episodeId,
            episode = ep.episode,
            season = ep.season,
            positionMs = pos.positionMs.coerceAtLeast(0L),
            durationMs = pos.durationMs.coerceAtLeast(0L),
            timeMs = if (pos.dated) pos.timeMs.coerceAtLeast(0L) else 0L,
            dated = pos.dated,
        )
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
                if (info != null) {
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
            TvLinkProgressHooks.suppressHooks {
                port.writePosition(ep.episodeId, new.positionMs, new.durationMs)
            }
        }
    }

    private fun writeCardUpstreamLocked(data: PersistedProgress, card: CardRecord): Boolean {
        val info = data.cardInfos[card.cardKey] ?: return false
        if (card.finishedRemoved) {
            TvLinkProgressHooks.suppressHooks { port.removeResume(info.parentId) }
            return true
        }
        val epKey = card.episodeKey ?: return false
        val ep = data.episodeInfos[epKey] ?: return false
        TvLinkProgressHooks.suppressHooks {
            port.writeHeader(info.parentId, storedHeader(info))
            port.writeResume(
                ProgressStoredResume(
                    parentId = info.parentId,
                    episodeId = ep.episodeId,
                    episode = ep.episode,
                    season = ep.season,
                    updateTime = card.timeMs,
                    isFromDownload = false,
                ),
            )
        }
        return true
    }

    // ---- backups / restore ----

    internal fun restoreLatestBackup(): Boolean {
        synchronized(lock) {
            val key = profileKey() ?: return false
            val backup = persistence.latestBackup(key) ?: return false
            val old = ensureDataLocked() ?: return false
            val restored = backup.copy(firstSyncBackupDone = old.firstSyncBackupDone || backup.firstSyncBackupDone)
                .let { it.copy(state = it.state.clearActive()) }
            syncUpstreamDiffLocked(old, restored)
            persistLocked(restored)
            log("progress sync restore cards=${restored.state.cards.size} positions=${restored.state.positions.size}")
            return true
        }
    }

    // ---- testing helpers ----
    internal fun onLocalPosWriteForTest(episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long) =
        onLocalPosWrite(episodeId, positionMs, durationMs, nowMs)

    internal fun onLocalResumeWriteForTest(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        nowMs: Long,
    ) = onLocalResumeWrite(parentId, episodeId, episode, season, null, nowMs)

    internal fun onLocalResumeRemovedForTest(parentId: Int, finishedByPlayer: Boolean, nowMs: Long) =
        onLocalResumeRemoved(parentId, finishedByPlayer, nowMs)
}
