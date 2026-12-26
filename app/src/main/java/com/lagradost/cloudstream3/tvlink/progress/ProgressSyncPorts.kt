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

/**
 * A title url is an opaque id: only a real http(s) url is tidied (trailing slashes); anything else (JSON,
 * relative path, plain id) is compared byte for byte after a trim. Never fetched by sync.
 */
internal fun normalizeProgressUrl(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        trimmed.trimEnd('/')
    } else {
        trimmed
    }
}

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
    /** Upstream resume-id set fingerprint this state was built against (restore/account change detection). */
    val fingerprint: String = "",
    /** Backups only: the real upstream values of every key sync could touch (see ProgressUpstreamSnapshot). */
    val upstream: ProgressUpstreamSnapshot? = null,
)

@Serializable
internal data class SnapshotResume(
    val parentId: Int,
    val episodeId: Int?,
    val episode: Int?,
    val season: Int?,
    val updateTime: Long,
    val isFromDownload: Boolean,
)

@Serializable
internal data class SnapshotPosition(val episodeId: Int, val positionMs: Long, val durationMs: Long)

/** Real upstream values at backup time, so a restore puts back exactly what the user had. */
@Serializable
internal data class ProgressUpstreamSnapshot(
    val resumes: List<SnapshotResume> = emptyList(),
    val positions: List<SnapshotPosition> = emptyList(),
)

internal interface ProgressPersistence {
    fun load(profileKey: String): PersistedProgress?
    fun save(profileKey: String, value: PersistedProgress)
    fun saveFirstBackup(profileKey: String, value: PersistedProgress)
    fun firstBackup(profileKey: String): PersistedProgress?
    fun saveBackup(profileKey: String, value: PersistedProgress)
    fun latestBackup(profileKey: String): PersistedProgress?
    fun backupCount(profileKey: String): Int
    /** True when any sync state exists for any profile (cheap, used so never-paired users cost nothing). */
    fun hasAnyState(): Boolean
    fun delete(profileKey: String)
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

    override fun latestBackup(profileKey: String): PersistedProgress? =
        backups[profileKey]?.firstOrNull() ?: firstBackups[profileKey]

    override fun backupCount(profileKey: String): Int = backups[profileKey]?.size ?: 0
    override fun hasAnyState(): Boolean = values.isNotEmpty()
    override fun delete(profileKey: String) {
        values.remove(profileKey); firstBackups.remove(profileKey); backups.remove(profileKey)
    }
}

fun interface ProgressTimer { fun cancel() }

/** A single-threaded lane. The sync actor and the socket lane are two of these. */
internal interface ProgressExec {
    fun execute(task: () -> Unit)
    fun schedule(delayMs: Long, task: () -> Unit): ProgressTimer
    /** Blocking; diagnostics, restore and tests only. Never call from the main thread in production. */
    fun <T> call(block: () -> T): T
    fun onLane(): Boolean
}

internal class ThreadProgressExec(private val name: String) : ProgressExec {
    @Volatile private var laneThread: Thread? = null
    private val pool: java.util.concurrent.ScheduledThreadPoolExecutor by lazy {
        java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, name).also { it.isDaemon = true; laneThread = it }
        }.also { it.removeOnCancelPolicy = true }
    }

    private fun guarded(task: () -> Unit) = Runnable {
        try { task() } catch (error: Throwable) {
            progressLog("progress sync task failed error=${error.javaClass.simpleName}")
        }
    }

    override fun execute(task: () -> Unit) { pool.execute(guarded(task)) }
    override fun schedule(delayMs: Long, task: () -> Unit): ProgressTimer {
        val future = pool.schedule(guarded(task), delayMs.coerceAtLeast(0L), java.util.concurrent.TimeUnit.MILLISECONDS)
        return ProgressTimer { future.cancel(false) }
    }
    override fun <T> call(block: () -> T): T {
        if (onLane()) return block()
        return pool.submit<T> { block() }.get(15, java.util.concurrent.TimeUnit.SECONDS)
    }
    override fun onLane(): Boolean = Thread.currentThread() === laneThread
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

/** Every event carries the account key captured on the caller; null = unknown (tests only). */
internal interface ProgressHookListener {
    fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long, nowMs: Long, accountKey: String?)
    fun onLocalResumeWrite(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
        nowMs: Long,
        accountKey: String?,
    )
    fun onLocalResumeRemoved(parentId: Int, finishedByPlayer: Boolean, nowMs: Long, accountKey: String?)
    fun onLocalAllResumeRemoved(nowMs: Long, accountKey: String?)
}

/**
 * One-line upstream hooks call this object, AFTER upstream's own write. Every entry point is wrapped:
 * a failure here can never cost the user a local save. Only primitives cross to the sync actor.
 */
internal object TvLinkProgressHooks {
    private data class LastPosWrite(
        val episodeId: Int,
        val positionMs: Long,
        val durationMs: Long,
        val atMs: Long,
    )

    @Volatile
    var listener: ProgressHookListener? = null

    /** False until a peer with an approved profile binding exists (or sync state already exists). */
    @Volatile
    var active: Boolean = false

    /** Account index the upstream DataStore is writing under right now (installed by the runtime). */
    @Volatile
    var accountKey: () -> String? = { null }
    private val lastPosWrite = ThreadLocal<LastPosWrite?>()
    private val suppressed = ThreadLocal<Boolean>()

    fun install(next: ProgressHookListener?) {
        listener = next
    }

    fun clear() {
        listener = null
        active = false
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

    private fun guarded(what: String, block: () -> Unit) {
        try { block() } catch (error: Throwable) {
            try { progressLog("progress hook failed op=$what error=${error.javaClass.simpleName}") } catch (_: Throwable) {}
        }
    }

    fun onLocalPosWrite(episodeId: Int, positionMs: Long, durationMs: Long) = guarded("pos") {
        if (!active || isSuppressed()) return@guarded
        val now = System.currentTimeMillis()
        lastPosWrite.set(LastPosWrite(episodeId, positionMs, durationMs, now))
        listener?.onLocalPosWrite(episodeId, positionMs, durationMs, now, accountKey())
    }

    fun onLocalResumeWrite(
        parentId: Int,
        episodeId: Int?,
        episode: Int?,
        season: Int?,
        updateTime: Long?,
    ) = guarded("resume") {
        if (!active || isSuppressed()) return@guarded
        lastPosWrite.remove()
        val now = System.currentTimeMillis()
        listener?.onLocalResumeWrite(parentId, episodeId, episode, season, updateTime, now, accountKey())
    }

    fun onLocalResumeRemoved(parentId: Int) = guarded("remove") {
        if (!active || isSuppressed()) return@guarded
        val now = System.currentTimeMillis()
        val recent = lastPosWrite.get()
        lastPosWrite.remove()
        // Finishing = upstream's own save path just dropped the card after a >= 90 % position write.
        val finished = recent != null &&
            recent.durationMs > 0L &&
            recent.positionMs * 100L / recent.durationMs >= 90L &&
            now - recent.atMs in 0..1_000L
        listener?.onLocalResumeRemoved(parentId, finished, now, accountKey())
    }

    fun onLocalAllResumeRemoved() = guarded("removeAll") {
        if (!active || isSuppressed()) return@guarded
        listener?.onLocalAllResumeRemoved(System.currentTimeMillis(), accountKey())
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
