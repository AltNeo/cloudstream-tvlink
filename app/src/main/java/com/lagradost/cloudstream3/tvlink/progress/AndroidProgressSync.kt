package com.lagradost.cloudstream3.tvlink.progress

import android.content.Context
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.Fragment
import android.view.View
import android.os.Bundle
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import com.lagradost.cloudstream3.utils.DataStoreHelper.ResumeWatchingResult
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.util.WeakHashMap
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal class AndroidProgressUpstreamPort(override val isTv: Boolean) : ProgressUpstreamPort {
    private fun header(id: Int): ProgressStoredHeader? {
        val cached = getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, id.toString()) ?: return null
        return ProgressStoredHeader(
            cached.apiName, cached.url, cached.type.name, cached.name, cached.poster, cached.cacheTime,
        )
    }

    override fun currentProfileKey(): String? = DataStoreHelper.currentAccount
    override fun hasExtension(apiName: String): Boolean =
        try { APIHolder.getApiFromNameNull(apiName) != null } catch (_: Throwable) { false }
    override fun readHeader(parentId: Int): ProgressStoredHeader? = header(parentId)
    override fun readHeaderBackup(parentId: Int): ProgressStoredHeader? {
        val cached = getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE_BACKUP, parentId.toString())
            ?: return null
        return ProgressStoredHeader(
            cached.apiName, cached.url, cached.type.name, cached.name, cached.poster, cached.cacheTime,
        )
    }
    override fun writeHeader(parentId: Int, header: ProgressStoredHeader) {
        val type = TvType.entries.firstOrNull { it.name == header.typeName } ?: TvType.Others
        setKey(
            DOWNLOAD_HEADER_CACHE,
            parentId.toString(),
            DownloadObjects.DownloadHeaderCached(
                apiName = header.apiName,
                url = header.url,
                type = type,
                name = header.name,
                poster = header.poster,
                cacheTime = header.cacheTimeMs,
                id = parentId,
            ),
        )
    }
    override fun readResumeIds(): List<Int> = DataStoreHelper.getAllResumeStateIds().orEmpty()
    override fun readResume(parentId: Int): ProgressStoredResume? {
        val r = DataStoreHelper.getLastWatched(parentId) ?: return null
        return ProgressStoredResume(
            r.parentId, r.episodeId, r.episode, r.season, r.updateTime, r.isFromDownload,
        )
    }
    override fun writeResume(resume: ProgressStoredResume) {
        DataStoreHelper.setLastWatched(
            resume.parentId, resume.episodeId, resume.episode, resume.season,
            resume.isFromDownload, resume.updateTime,
        )
    }
    override fun removeResume(parentId: Int) = DataStoreHelper.removeLastWatched(parentId)
    override fun readPosition(episodeId: Int): ProgressStoredPosition? =
        DataStoreHelper.getViewPos(episodeId)?.let { ProgressStoredPosition(it.position, it.duration) }
    override fun writePosition(episodeId: Int, positionMs: Long, durationMs: Long) =
        DataStoreHelper.setViewPos(episodeId, positionMs, durationMs)
    override fun dubKey(parentId: Int): String? =
        try { DataStoreHelper.getDub(parentId)?.name } catch (_: Throwable) { null }
}

internal object AndroidProgressPersistence : ProgressPersistence {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun prefs() = CloudStreamApp.context?.getSharedPreferences("tvlink_progress_sync", Context.MODE_PRIVATE)
    private fun read(key: String): PersistedProgress? = try {
        prefs()?.getString(key, null)?.let { json.decodeFromString(PersistedProgress.serializer(), it) }
    } catch (_: Throwable) { null }
    private fun write(key: String, value: PersistedProgress) {
        try { prefs()?.edit()?.putString(key, json.encodeToString(PersistedProgress.serializer(), value))?.apply() } catch (_: Throwable) {}
    }
    private fun readBackups(key: String): List<PersistedProgress> = try {
        prefs()?.getString(key, null)?.let {
            json.decodeFromString(ListSerializer(PersistedProgress.serializer()), it)
        }.orEmpty()
    } catch (_: Throwable) { emptyList() }
    private fun writeBackups(key: String, value: List<PersistedProgress>) {
        try { prefs()?.edit()?.putString(key, json.encodeToString(ListSerializer(PersistedProgress.serializer()), value))?.apply() } catch (_: Throwable) {}
    }
    override fun load(profileKey: String): PersistedProgress? = read("state_$profileKey")
    override fun save(profileKey: String, value: PersistedProgress) = write("state_$profileKey", value)
    override fun saveFirstBackup(profileKey: String, value: PersistedProgress) {
        if (prefs()?.getString("first_$profileKey", null) == null) write("first_$profileKey", value)
    }
    override fun firstBackup(profileKey: String): PersistedProgress? = read("first_$profileKey")
    override fun saveBackup(profileKey: String, value: PersistedProgress) {
        val ring = (listOf(value) + readBackups("backups_$profileKey")).take(3)
        writeBackups("backups_$profileKey", ring)
    }
    override fun latestBackup(profileKey: String): PersistedProgress? =
        readBackups("backups_$profileKey").firstOrNull() ?: firstBackup(profileKey)
    override fun backupCount(profileKey: String): Int = readBackups("backups_$profileKey").size
}

internal object TvLinkProgressSettings {
    private fun prefs() = CloudStreamApp.context?.getSharedPreferences("tvlink_progress_settings", Context.MODE_PRIVATE)
    fun isEnabled(peerId: String): Boolean = try {
        prefs()?.getBoolean("sync_$peerId", true) ?: true
    } catch (_: Throwable) { true }
    fun setEnabled(peerId: String, enabled: Boolean) {
        try { prefs()?.edit()?.putBoolean("sync_$peerId", enabled)?.apply() } catch (_: Throwable) {}
    }
}

internal object TvLinkProgressRuntime {
    @Volatile private var manager: TvLinkProgressSyncManager? = null
    @Volatile private var managerIsTv: Boolean = false
    private val observedActivities = WeakHashMap<FragmentActivity, FragmentManager.FragmentLifecycleCallbacks>()

    fun install(next: TvLinkProgressSyncManager, isTv: Boolean) {
        manager = next
        managerIsTv = isTv
        TvLinkProgressHooks.install(next)
    }

    fun current(): TvLinkProgressSyncManager? = manager
    fun onSettingChanged(peerId: String) { manager?.onSyncSettingChanged(peerId) }
    fun onPlayerActive(rawEpisodeId: Int?) { manager?.onPlayerActive(rawEpisodeId) }
    fun onPlayerClosed() { manager?.onPlayerClosed() }

    /** TV-only phone-resolve cards from sync state (no raw peer id written to upstream). */
    fun syncedTvCards(): List<ResumeWatchingResult> {
        if (!managerIsTv) return emptyList()
        val cards = manager?.syncedUnresolvedCards() ?: return emptyList()
        return cards.map { card ->
            val type = TvType.entries.firstOrNull { it.name == card.typeName } ?: TvType.Others
            ResumeWatchingResult(
                name = card.name,
                url = card.url,
                apiName = card.apiName,
                type = type,
                posterUrl = card.poster,
                watchPos = if (card.durationMs > 0L) PosDur(card.positionMs, card.durationMs) else null,
                id = card.episodeId,
                parentId = card.parentId,
                episode = card.episode,
                season = card.season,
                isFromDownload = false,
            )
        }
    }

    fun attachPhoneHost(activity: FragmentActivity) {
        if (managerIsTv || observedActivities.containsKey(activity)) return
        val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                if (f is GeneratorPlayer) onPlayerActive(f.remoteDisplay().third)
            }
            override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
                if (f is GeneratorPlayer) onPlayerClosed()
            }
        }
        observedActivities[activity] = callbacks
        try { activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true) } catch (_: Throwable) {}
    }
}

internal fun createProductionProgressManager(
    isTv: Boolean,
    transport: ProgressSyncTransport,
    authorizePeer: (String, String) -> Boolean,
): TvLinkProgressSyncManager = TvLinkProgressSyncManager(
    port = AndroidProgressUpstreamPort(isTv),
    persistence = AndroidProgressPersistence,
    transport = transport,
    authorizePeer = authorizePeer,
    isSyncEnabled = { peerId -> TvLinkProgressSettings.isEnabled(peerId) },
    log = { progressLog(it) },
)
