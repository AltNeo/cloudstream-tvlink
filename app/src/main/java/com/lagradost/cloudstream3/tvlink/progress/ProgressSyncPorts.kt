package com.lagradost.cloudstream3.tvlink.progress

import com.lagradost.cloudstream3.lanlink.progress.ProgressSyncState
import com.lagradost.cloudstream3.lanlink.wire.ProgressCardMetaWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressCardWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressClock
import com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressPositionWire
import com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage
import com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import kotlinx.serialization.Serializable

internal fun normalizeProgressUrl(raw: String): String = raw.trim().trimEnd('/')

internal fun progressCardKey(apiName: String, url: String): String =
    apiName.trim() + "\u0000" + normalizeProgressUrl(url)

internal fun progressEpisodeKey(
    apiName: String,
    url: String,
    dubKey: String?,
    season: Int?,
    episode: Int,
): String = progressCardKey(apiName, url) + "\u0000" + (dubKey ?: "") + "\u0000" +
    (season?.toString() ?: "-") + "\u0000" + episode

internal data class ProgressStoredHeader(
    val apiName: String,
    val url: String,
    val typeName: String,
    val name: String,
    val poster: String?,
    val cacheTimeMs: Long,
    val imported: Boolean = false,
)

internal data class ProgressStoredResume(
    val parentId: Int,
    val episodeId: Int?,
    val episode: Int?,
    val season: Int?,
    val updateTime: Long,
    val isFromDownload: Boolean,
)

internal data class ProgressStoredPosition(val positionMs: Long, val durationMs: Long)

internal interface ProgressUpstreamPort {
    val isTv: Boolean
    /** Same selected account index the upstream DataStore writes with. */
    fun currentProfileKey(): String?
    fun hasExtension(apiName: String): Boolean
    fun readHeader(parentId: Int): ProgressStoredHeader?
    fun readHeaderBackup(parentId: Int): ProgressStoredHeader?
    fun writeHeader(parentId: Int, header: ProgressStoredHeader)
    fun readResumeIds(): List<Int>
    fun readResume(parentId: Int): ProgressStoredResume?
    fun writeResume(resume: ProgressStoredResume)
    fun removeResume(parentId: Int)
    fun readPosition(episodeId: Int): ProgressStoredPosition?
    fun writePosition(episodeId: Int, positionMs: Long, durationMs: Long)
    fun dubKey(parentId: Int): String?
}

@Serializable
internal data class PersistedCardInfo(
    val apiName: String,
    val url: String,
    val parentId: Int,
    val localParentKnown: Boolean = false,
    val typeName: String,
    val name: String,
    val poster: String?,
    val cacheTimeMs: Long,
    val imported: Boolean = false,
)

@Serializable
internal data class PersistedEpisodeInfo(
    val apiName: String,
    val url: String,
    val dubKey: String?,
    val parentId: Int,
    /** Local raw id known from an actual local hook; null means remote-only/unverified. */
    val episodeId: Int? = null,
    val episode: Int,
    val season: Int?,
    /** Opaque remote wire id; only included in wire entries, never trusted as a local key. */
    val remoteEpisodeId: Int? = null,
    val imported: Boolean = false,
)

@Serializable
internal data class PendingPosition(
    val positionMs: Long,
    val durationMs: Long,
    val timeMs: Long,
    val dated: Boolean,
)

@Serializable
internal data class PersistedProgress(
    val state: ProgressSyncState = ProgressSyncState(),
    val installedAtMs: Long = 0L,
    val firstSyncBackupDone: Boolean = false,
    val cardInfos: Map<String, PersistedCardInfo> = emptyMap(),
    val episodeInfos: Map<String, PersistedEpisodeInfo> = emptyMap(),
    val rawEpisodes: Map<Int, String> = emptyMap(),
    val rawParents: Map<Int, String> = emptyMap(),
    val pendingPositions: Map<Int, PendingPosition> = emptyMap(),
    val rawManualRemoved: Map<Int, Long> = emptyMap(),
)

internal interface ProgressPersistence {
    fun load(profileKey: String): PersistedProgress?
    fun save(profileKey: String, value: PersistedProgress)
    fun saveFirstBackup(profileKey: String, value: PersistedProgress)
    fun firstBackup(profileKey: String): PersistedProgress?
    fun saveBackup(profileKey: String, value: PersistedProgress)
    fun latestBackup(profileKey: String): PersistedProgress?
    fun backupCount(profileKey: String): Int
}

internal class InMemoryProgressPersistence : ProgressPersistence {
    private val values = HashMap<String, PersistedProgress>()
    private val firstBackups = HashMap<String, PersistedProgress>()
    private val backups = HashMap<String, ArrayDeque<PersistedProgress>>()

    override fun load(profileKey: String): PersistedProgress? = values[profileKey]

    override fun save(profileKey: String, value: PersistedProgress) {
        values[profileKey] = value
    }

    override fun saveFirstBackup(profileKey: String, value: PersistedProgress) {
        firstBackups.putIfAbsent(profileKey, value)
    }

    override fun firstBackup(profileKey: String): PersistedProgress? = firstBackups[profileKey]

    override fun saveBackup(profileKey: String, value: PersistedProgress) {
        val ring = backups.getOrPut(profileKey) { ArrayDeque() }
        ring.addFirst(value)
        while (ring.size > 3) ring.removeLast()
    }

    override fun latestBackup(profileKey: String): PersistedProgress? = backups[profileKey]?.firstOrNull()

    override fun backupCount(profileKey: String): Int = backups[profileKey]?.size ?: 0
}

internal interface ProgressSyncTransport {
    fun sendClock(peerId: String, token: String, generation: Long, clock: ProgressClock): Boolean
    fun sendSummaryPage(peerId: String, token: String, generation: Long, page: ProgressSummaryPage): Boolean
    fun sendRequestPage(peerId: String, token: String, generation: Long, page: ProgressRequestPage): Boolean
    fun sendEntryPage(peerId: String, token: String, generation: Long, page: ProgressEntryPage): Boolean
}

internal interface ProgressSyncTvHook {
    fun onProgressSessionOpened(peerId: String, token: String, generation: Long)
    fun onProgressSessionClosed(peerId: String, token: String, generation: Long)
    fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean
}

internal interface ProgressSyncPhoneHook {
    fun onProgressSessionOpened(peerId: String, token: String, generation: Long)
    fun onProgressSessionClosed(peerId: String, token: String, generation: Long)
    fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean
}

internal interface ProgressHookListener {
    fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long)
    fun onLocalResumeWrite(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
        nowMs: Long,
    )
    fun onLocalResumeRemoved(parentId: Int, finishedByPlayer: Boolean, nowMs: Long)
    fun onLocalAllResumeRemoved(nowMs: Long)
}

/** One-line upstream hooks call this object; default no-op until TV Link installs a listener. */
internal object TvLinkProgressHooks {
    private data class LastPosWrite(
        val episodeId: Int,
        val positionMs: Long,
        val durationMs: Long,
        val atMs: Long,
    )

    @Volatile
    var listener: ProgressHookListener? = null
    private val lastPosWrite = ThreadLocal<LastPosWrite?>()
    private val suppressed = ThreadLocal<Boolean>()

    fun install(next: ProgressHookListener?) {
        listener = next
    }

    fun clear() {
        listener = null
        lastPosWrite.remove()
        suppressed.remove()
    }

    fun suppressHooks(block: () -> Unit) {
        val previous = suppressed.get()
        suppressed.set(true)
        try {
            block()
        } finally {
            if (previous == null) suppressed.remove() else suppressed.set(previous)
        }
    }

    private fun isSuppressed(): Boolean = suppressed.get() == true

    fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long) {
        if (isSuppressed()) return
        val now = System.currentTimeMillis()
        lastPosWrite.set(LastPosWrite(episodeId, positionMs, durationMs, now))
        listener?.onLocalPosWrite(episodeId, positionMs, durationMs, now)
    }

    fun onLocalResumeWrite(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
    ) {
        if (isSuppressed()) return
        lastPosWrite.remove()
        val now = System.currentTimeMillis()
        listener?.onLocalResumeWrite(parentId, episodeId, episode, season, updateTime, now)
    }

    fun onLocalResumeRemoved(parentId: Int) {
        if (isSuppressed()) return
        val now = System.currentTimeMillis()
        val recent = lastPosWrite.get()
        lastPosWrite.remove()
        val finished = recent != null &&
            recent.durationMs > 0L &&
            recent.positionMs * 100L / recent.durationMs >= 90L &&
            now - recent.atMs in 0..1_000L
        listener?.onLocalResumeRemoved(parentId, finished, now)
    }

    fun onLocalAllResumeRemoved() {
        if (isSuppressed()) return
        listener?.onLocalAllResumeRemoved(System.currentTimeMillis())
    }
}

internal fun wireTypeFromName(name: String): com.lagradost.cloudstream3.lanlink.wire.WireMediaType =
    com.lagradost.cloudstream3.lanlink.wire.WireMediaType.entries
        .firstOrNull { it.name == name } ?: com.lagradost.cloudstream3.lanlink.wire.WireMediaType.Others

internal fun cleanProgressLabel(raw: String, maxBytes: Int = 256): String {
    val out = StringBuilder()
    var bytes = 0
    var index = 0
    while (index < raw.length) {
        val codePoint = raw.codePointAt(index)
        index += Character.charCount(codePoint)
        val part = String(Character.toChars(codePoint))
        if (com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy.containsForbiddenText(part)) continue
        val size = part.toByteArray(Charsets.UTF_8).size
        if (bytes + size > maxBytes) break
        out.append(part)
        bytes += size
    }
    return out.toString().trim()
}

internal fun progressLog(message: String) = TvLinkLog.log(message)
