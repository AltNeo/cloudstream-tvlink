package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class HeaderCacheWriteFailure {
    WRITE_FAILED,
    READBACK_FAILED,
    READBACK_MISMATCH,
}

sealed interface HeaderCacheWriteResult {
    val ready: Boolean
    val id: Int

    data class Ready(
        override val id: Int,
        val cacheTime: Long,
    ) : HeaderCacheWriteResult {
        override val ready: Boolean = true
    }

    data class NotReady(
        override val id: Int,
        val failure: HeaderCacheWriteFailure,
    ) : HeaderCacheWriteResult {
        override val ready: Boolean = false
    }
}

/**
 * Injected cache boundary for P1.6a tests and future TvLauncher integration.
 * Production uses the existing global DOWNLOAD_HEADER_CACHE folder and path format (id.toString()).
 * Profile acceptance is deliberately left to the caller before writing.
 */
interface HeaderCachePort {
    fun write(id: String, header: DownloadObjects.DownloadHeaderCached)

    fun read(id: String): DownloadObjects.DownloadHeaderCached?
}

object UpstreamHeaderCachePort : HeaderCachePort {
    override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
        setKey(DOWNLOAD_HEADER_CACHE, id, header)
    }

    override fun read(id: String): DownloadObjects.DownloadHeaderCached? =
        getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, id)
}

class HeaderCacheWriter(
    private val cachePort: HeaderCachePort = UpstreamHeaderCachePort,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /**
     * Writes the handoff header on [ioDispatcher] and reports ready only after readback matches
     * the exact cached id and fields. Does not gate the active profile; the caller gates first.
     */
    suspend fun write(
        header: WireHeader,
        beforeWrite: () -> Unit = {},
        effectDispatcher: CoroutineDispatcher = ioDispatcher,
    ): HeaderCacheWriteResult = withContext(effectDispatcher) {
        val id = header.id.toString()
        val cached = toDownloadHeaderCached(header, nowMillis())
        try {
            beforeWrite()
            cachePort.write(id, cached)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return@withContext HeaderCacheWriteResult.NotReady(
                header.id,
                HeaderCacheWriteFailure.WRITE_FAILED,
            )
        }

        val readBack = try {
            cachePort.read(id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return@withContext HeaderCacheWriteResult.NotReady(
                header.id,
                HeaderCacheWriteFailure.READBACK_FAILED,
            )
        }
        if (readBack == null || readBack.id != header.id || readBack != cached) {
            HeaderCacheWriteResult.NotReady(
                header.id,
                HeaderCacheWriteFailure.READBACK_MISMATCH,
            )
        } else {
            HeaderCacheWriteResult.Ready(header.id, cached.cacheTime)
        }
    }

    companion object {
        fun toDownloadHeaderCached(
            header: WireHeader,
            cacheTime: Long,
        ): DownloadObjects.DownloadHeaderCached = DownloadObjects.DownloadHeaderCached(
            apiName = header.apiName,
            url = header.url,
            type = header.type.toTvType(),
            name = header.name,
            poster = header.poster,
            cacheTime = cacheTime,
            id = header.id,
        )

        private fun WireMediaType.toTvType(): TvType = when (this) {
            WireMediaType.Movie -> TvType.Movie
            WireMediaType.AnimeMovie -> TvType.AnimeMovie
            WireMediaType.TvSeries -> TvType.TvSeries
            WireMediaType.Cartoon -> TvType.Cartoon
            WireMediaType.Anime -> TvType.Anime
            WireMediaType.OVA -> TvType.OVA
            WireMediaType.Torrent -> TvType.Torrent
            WireMediaType.Documentary -> TvType.Documentary
            WireMediaType.AsianDrama -> TvType.AsianDrama
            WireMediaType.Live -> TvType.Live
            WireMediaType.NSFW -> TvType.NSFW
            WireMediaType.Others -> TvType.Others
            WireMediaType.Music -> TvType.Music
            WireMediaType.AudioBook -> TvType.AudioBook
            WireMediaType.CustomMedia -> TvType.CustomMedia
            WireMediaType.Audio -> TvType.Audio
            WireMediaType.Podcast -> TvType.Podcast
            WireMediaType.Video -> TvType.Video
        }
    }
}
