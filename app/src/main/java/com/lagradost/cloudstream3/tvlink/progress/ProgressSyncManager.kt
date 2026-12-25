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
    private val authorizePeer: (String, String) -> Boolean,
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
        val key = port.currentProfileKey() ?: run {
            sessions.clear()
            activeRawEpisodeId = null
            loadedProfileKey = null
            data = null
            return null
        }
        if (loadedProfileKey == key && data != null) return data
        if (loadedProfileKey != null && loadedProfileKey != key) {
            sessions.clear()
            activeRawEpisodeId = null
        }
        val loaded = persistence.load(key)
        val resolved = if (loaded != null) {
            val cleared = loaded.state.clearActive()
            if (cleared != loaded.state) {
                val clearedData = loaded.copy(state = cleared)
                syncUpstreamDiffLocked(loaded, clearedData)
                clearedData
            } else {
                loaded
            }
        } else {
            initializeFromUpstreamLocked()
        }
        data = resolved
        loadedProfileKey = key
        persistence.save(key, resolved)
        return resolved
    }

    private fun persistLocked(updated: PersistedProgress) {
        val key = loadedProfileKey ?: return
        data = updated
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
        val header = readHeaderWithFallback(parentId) ?: return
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
            var mappedUnresolved = false
            if (episodeId != null) {
                val episodeNumber = episode ?: 0
                val key = progressEpisodeKey(info.apiName, info.url, dub, season, episodeNumber)
                epKey = key
                val prior = current.episodeInfos[key]
                mappedUnresolved = prior != null && prior.episodeId == null
                if (prior != null && prior.episodeId != null && prior.episodeId != episodeId) {
                    // Two different local ids for one exact identity: never guess which to write.
                    return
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
                if (mappedUnresolved) {
                    val card = updated.state.cards[cardKey]
                    if (card != null && !card.finishedRemoved) {
                        writeCardUpstreamLocked(updated, card)
                    }
                    updated.state.positions[epKey]?.let { pos ->
                        TvLinkProgressHooks.suppressHooks {
                            port.writePosition(episodeId, pos.positionMs, pos.durationMs)
                        }
                    }
                }
            }
            persistLocked(updated)
            sendSummaryToLiveLocked(updated)
        }
    }

    private fun applyActiveIfNeeded(data: PersistedProgress, episodeId: Int?, epKey: String): PersistedProgress {
        if (episodeId == null || activeRawEpisodeId != episodeId) return data
        val info = data.episodeInfos[epKey] ?: return data
        val cardKey = progressCardKey(info.apiName, info.url)
        return data.copy(state = data.state.setActive(cardKey, epKey))
    }

    override fun onLocalResumeRemoved(parentId: Int, finishedByPlayer: Boolean, nowMs: Long) {
        val header = try { readHeaderWithFallback(parentId) } catch (_: Throwable) { null }
        synchronized(lock) {
            val current = ensureDataLocked() ?: return
            val at = nowMs.coerceAtLeast(0L)
            val cardKey = current.rawParents[parentId]
                ?: header?.let { headerInfo(it, parentId) }?.let { progressCardKey(it.apiName, it.url) }
            if (!finishedByPlayer) {
                val rawTombstones = current.rawManualRemoved + (parentId to at)
                if (cardKey == null) {
                    persistLocked(current.copy(rawManualRemoved = rawTombstones))
                    return
                }
                var updated = current.copy(rawManualRemoved = rawTombstones)
                if (updated.cardInfos[cardKey] == null && header != null) {
                    val info = headerInfo(header, parentId)
                    if (info != null) updated = updated.copy(cardInfos = updated.cardInfos + (cardKey to info))
                }
                updated = updated.copy(state = updated.state.localManualRemove(cardKey, at))
                persistLocked(updated)
                sendSummaryToLiveLocked(updated)
                return
            }
            if (cardKey == null) return
            var updated = current
            if (updated.cardInfos[cardKey] == null && header != null) {
                val info = headerInfo(header, parentId) ?: return
                updated = updated.copy(cardInfos = updated.cardInfos + (cardKey to info))
            }
            updated = updated.copy(
                rawParents = updated.rawParents + (parentId to cardKey),
                state = updated.state.localFinishRemove(cardKey, at),
            )
            persistLocked(updated)
            sendSummaryToLiveLocked(updated)
        }
    }

    override fun onLocalAllResumeRemoved(nowMs: Long) {
        synchronized(lock) {
            val current = ensureDataLocked() ?: return
            val rawIds = try { port.readResumeIds() } catch (_: Throwable) { emptyList() }
            val keys = (current.rawParents.values + current.state.cards.keys).distinct()
            val at = nowMs.coerceAtLeast(0L)
            val rawTombstones = current.rawManualRemoved + rawIds.associateWith { at }
            if (keys.isEmpty() && rawTombstones.isEmpty()) return
            val updated = current.copy(
                state = current.state.localManualRemoveAll(keys, at),
                rawManualRemoved = rawTombstones,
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
            val profile = port.currentProfileKey() ?: return
            if (!authorizePeer(peerId, profile)) return
            val current = ensureDataLocked() ?: return
            val key = loadedProfileKey ?: return
            val session = SyncSession(peerId, token, generation, key)
            sessions[sessionKey(peerId, token, generation)] = session
            activateIfEnabledLocked(session)
        }
    }

    private fun activateIfEnabledLocked(session: SyncSession) {
        if (session.activated) return
        val key = loadedProfileKey ?: return
        if (!isSyncEnabled(session.peerId) || !authorizePeer(session.peerId, key)) return
        val current = ensureDataLocked() ?: return
        if (session.profileKey != loadedProfileKey) return
        session.activated = true
        val backed = ensureFirstSyncBackupLocked(current)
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
            val profile = port.currentProfileKey() ?: return true
            val session = sessions[sessionKey(peerId, token, generation)] ?: return true
            if (session.profileKey != profile) return true
            if (!authorizePeer(peerId, profile) || !isSyncEnabled(peerId)) return true
            val current = ensureDataLocked() ?: return true
            if (loadedProfileKey != profile) return true
            if (sessions[sessionKey(peerId, token, generation)] !== session) return true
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
        persistence.saveFirstBackup(key, current)
        val updated = current.copy(firstSyncBackupDone = true)
        persistLocked(updated)
        log("progress sync backup cards=${updated.state.cards.size} positions=${updated.state.positions.size} reason=first")
        return updated
    }

    private fun sendSummaryToLiveLocked(current: PersistedProgress) {
        val key = loadedProfileKey ?: return
        for (session in sessions.values) {
            if (session.profileKey != key || !authorizePeer(session.peerId, key) || !isSyncEnabled(session.peerId)) {
                continue
            }
            activateIfEnabledLocked(session)
            if (session.activated) sendSummaryLocked(session, current)
        }
    }

    private fun sendSummaryLocked(session: SyncSession, current: PersistedProgress) {
        // Clock is exchanged before every summary so a mid-session clock jump is re-measured.
        transport.sendClock(session.peerId, session.token, session.generation, ProgressClock(clock()))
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
        val changing = countChangingEntriesLocked(page, session, current)
        if (changing > 20) {
            val key = loadedProfileKey
            if (key != null) {
                persistence.saveBackup(key, current)
                log("progress sync backup cards=${current.state.cards.size} positions=${current.state.positions.size} reason=large")
            }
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
            if (wireRemovedAt != null && timeMs <= wireRemovedAt) {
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
        var effectiveLocalParentKnown = trustedParentId != null || localHeader != null
        var effectiveLocalEpisodeId = localEp?.episodeId
        var importedNow = false
        if (!effectiveLocalParentKnown) {
            val meta = wire.meta
            val hasUnresolvedTracked = existingCardInfo != null || (localEp != null && localEp.episodeId != null)
            if (!hasUnresolvedTracked && meta != null &&
                (existingCardInfo == null || !existingCardInfo.imported) &&
                (localEp == null || !localEp.imported)
            ) {
                val rawParentOccupied = localHeader != null ||
                    current.rawParents.containsKey(parentId) ||
                    current.cardInfos.values.any { it.localParentKnown && it.parentId == parentId } ||
                    (try { port.readResume(parentId) } catch (_: Throwable) { null }) != null ||
                    current.rawManualRemoved.containsKey(parentId)
                val rawEpisodeOccupied = current.rawEpisodes.containsKey(wireEpisodeId) ||
                    current.pendingPositions.containsKey(wireEpisodeId) ||
                    current.episodeInfos.values.any { it.episodeId == wireEpisodeId } ||
                    (try { port.readPosition(wireEpisodeId) } catch (_: Throwable) { null }) != null
                if (port.isTv && !rawParentOccupied && !rawEpisodeOccupied) {
                    effectiveLocalParentKnown = true
                    effectiveLocalEpisodeId = wireEpisodeId
                    importedNow = true
                } else {
                    return CardApply(current, ApplyOutcome.SKIPPED)
                }
            } else {
                return CardApply(current, ApplyOutcome.SKIPPED)
            }
        }
        val localEpisodeId = effectiveLocalEpisodeId
        val localParentKnown = effectiveLocalParentKnown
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
                imported = importedNow,
            )
        }
        var updatedCardInfo = resolvedCardInfo.copy(
            parentId = parentId,
            localParentKnown = resolvedCardInfo.localParentKnown || localParentKnown,
            imported = resolvedCardInfo.imported || importedNow,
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
                episodeId = localEp.episodeId ?: if (importedNow) wireEpisodeId else null,
                remoteEpisodeId = localEp.remoteEpisodeId ?: wireEpisodeId,
                imported = localEp.imported || importedNow,
            )
        } else {
            PersistedEpisodeInfo(
                apiName = api,
                url = url,
                dubKey = dub,
                parentId = parentId,
                episodeId = if (importedNow) wireEpisodeId else null,
                episode = episode,
                season = wire.season,
                remoteEpisodeId = wireEpisodeId,
                imported = importedNow,
            )
        }
        val tombstonedAt = listOfNotNull(
            current.rawManualRemoved[parentId],
            current.rawManualRemoved[wire.parentId],
        ).maxOrNull()
        if (tombstonedAt != null && timeMs <= tombstonedAt) {
            return CardApply(current, ApplyOutcome.SKIPPED)
        }
        val record = CardRecord(cardKey, epKey, timeMs, finishedRemoved = false)
        val nextState = current.state.applyRemote(ProgressRemoteEntry.Card(record))
        if (nextState == current.state) return CardApply(current, ApplyOutcome.IGNORED)
        val updated = current.copy(
            state = nextState,
            cardInfos = current.cardInfos + (cardKey to updatedCardInfo),
            episodeInfos = current.episodeInfos + (epKey to resolvedEpisodeInfo),
            rawParents = if (localParentKnown) current.rawParents + (parentId to cardKey) else current.rawParents,
            rawEpisodes = if (localEpisodeId != null) current.rawEpisodes + (localEpisodeId to epKey) else current.rawEpisodes,
            rawManualRemoved = current.rawManualRemoved - parentId - wire.parentId,
        )
        if (nextState.cards[cardKey] != current.state.cards[cardKey]) {
            headerWrite?.let { header ->
                if (localParentKnown) TvLinkProgressHooks.suppressHooks { port.writeHeader(parentId, header) }
            }
            val winning = nextState.cards[cardKey]
            if (winning != null && !winning.finishedRemoved && localParentKnown && localEpisodeId != null) {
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
            if (importedNow && localEpisodeId != null) {
                nextState.positions[epKey]?.let { pos ->
                    TvLinkProgressHooks.suppressHooks {
                        port.writePosition(localEpisodeId, pos.positionMs, pos.durationMs)
                    }
                }
            }
            return CardApply(applyActiveIfNeeded(updated, localEpisodeId, epKey), ApplyOutcome.APPLIED)
        }
        return CardApply(updated, ApplyOutcome.DEFERRED)
    }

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
        val localEpisodeId = localEp?.episodeId
        if (localEpisodeId == null) {
            val rawOccupied = current.rawEpisodes.containsKey(wire.episodeId) ||
                current.pendingPositions.containsKey(wire.episodeId) ||
                current.episodeInfos.values.any { it.episodeId == wire.episodeId } ||
                (try { port.readPosition(wire.episodeId) } catch (_: Throwable) { null }) != null
            if (rawOccupied) return PositionApply(current, ApplyOutcome.SKIPPED)
            if (!port.isTv && !port.hasExtension(api)) return PositionApply(current, ApplyOutcome.SKIPPED)
        }
        val resolvedEpInfo = if (localEp != null) {
            localEp.copy(remoteEpisodeId = localEp.remoteEpisodeId ?: wire.episodeId)
        } else {
            PersistedEpisodeInfo(
                apiName = api,
                url = url,
                dubKey = dub,
                parentId = wire.parentId ?: 0,
                episodeId = null,
                episode = wire.episode,
                season = wire.season,
                remoteEpisodeId = wire.episodeId,
            )
        }
        val now = clock()
        val timeMs = if (wire.dated) convertTime(wire.timeMs, session, now) else 0L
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
        if (nextState == current.state) return PositionApply(current, ApplyOutcome.IGNORED)
        val updated = current.copy(
            state = nextState,
            episodeInfos = current.episodeInfos + (epKey to resolvedEpInfo),
            rawEpisodes = if (localEpisodeId != null) current.rawEpisodes + (localEpisodeId to epKey) else current.rawEpisodes,
        )
        val posChanged = nextState.positions[epKey] != current.state.positions[epKey]
        if (posChanged) {
            if (localEpisodeId != null) {
                nextState.positions[epKey]?.let { winning ->
                    TvLinkProgressHooks.suppressHooks {
                        port.writePosition(localEpisodeId, winning.positionMs, winning.durationMs)
                    }
                }
            }
            return PositionApply(applyActiveIfNeeded(updated, localEpisodeId, epKey), ApplyOutcome.APPLIED)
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
        )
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

    // ---- backups / restore ----

    internal fun restoreLatestBackup(): Boolean {
        synchronized(lock) {
            val key = port.currentProfileKey() ?: return false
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
