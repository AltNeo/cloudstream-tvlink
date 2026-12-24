package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingLimits
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.util.UUID

/** Removes forbidden text and bounds by UTF-8 bytes without refusing real provider data. */
internal fun cleanContinueWatchingText(raw: String, maxBytes: Int): String {
    val out = StringBuilder()
    var bytes = 0
    var index = 0
    while (index < raw.length) {
        val codePoint = raw.codePointAt(index)
        index += Character.charCount(codePoint)
        val part = String(Character.toChars(codePoint))
        if (SharedMediaUrlPolicy.containsForbiddenText(part)) continue
        val size = HandoffValidation.utf8Size(part)
        if (bytes + size > maxBytes) break
        out.append(part)
        bytes += size
    }
    return out.toString()
}

internal fun cleanContinueWatchingLabel(raw: String): String =
    cleanContinueWatchingText(raw, ContinueWatchingLimits.MAX_NAME_UTF8_BYTES).trim()

internal fun cleanContinueWatchingUrl(raw: String): String =
    cleanContinueWatchingText(raw, HandoffLimits.MAX_URL_UTF8_BYTES)

internal fun TvType.toContinueWatchingWireType(): WireMediaType? = when (this) {
    TvType.Movie -> WireMediaType.Movie
    TvType.AnimeMovie -> WireMediaType.AnimeMovie
    TvType.TvSeries -> WireMediaType.TvSeries
    TvType.Cartoon -> WireMediaType.Cartoon
    TvType.Anime -> WireMediaType.Anime
    TvType.OVA -> WireMediaType.OVA
    TvType.Torrent -> WireMediaType.Torrent
    TvType.Documentary -> WireMediaType.Documentary
    TvType.AsianDrama -> WireMediaType.AsianDrama
    TvType.Live -> WireMediaType.Live
    TvType.NSFW -> WireMediaType.NSFW
    TvType.Others -> WireMediaType.Others
    TvType.Music -> WireMediaType.Music
    TvType.AudioBook -> WireMediaType.AudioBook
    TvType.CustomMedia -> WireMediaType.CustomMedia
    TvType.Audio -> WireMediaType.Audio
    TvType.Podcast -> WireMediaType.Podcast
    TvType.Video -> WireMediaType.Video
}

/**
 * Production TV-side Continue Watching request builder. Opaque signed hash IDs are preserved;
 * display labels and title URLs are cleaned/bounded; timings are clamped; missing required card
 * identity returns null instead of refusing a normal title.
 */
internal fun buildContinueWatchingRequest(
    card: DataStoreHelper.ResumeWatchingResult,
    requestId: String = UUID.randomUUID().toString(),
): ContinueWatchingRequest? {
    val parentId = card.parentId ?: return null
    val episodeId = card.id ?: return null
    val type = card.type?.toContinueWatchingWireType() ?: return null
    return ContinueWatchingRequest(
        requestId = requestId,
        apiName = cleanContinueWatchingLabel(card.apiName),
        url = cleanContinueWatchingUrl(card.url),
        name = cleanContinueWatchingLabel(card.name),
        type = type,
        parentId = parentId,
        episodeId = episodeId,
        episode = card.episode ?: 0,
        season = card.season,
        positionMs = card.watchPos?.position ?: 0L,
        durationMs = card.watchPos?.duration ?: 0L,
    ).normalized()
}
