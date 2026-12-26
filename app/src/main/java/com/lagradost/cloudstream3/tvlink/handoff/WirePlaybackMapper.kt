package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.newAudioFile
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType

data class MappedWirePlayback(
    val handoffId: String,
    val profile: ProfileBindingRef,
    val header: WireHeader,
    val episode: ResultEpisode,
    val links: List<ExtractorLink>,
    val subtitles: List<SubtitleData>,
    val preferredLink: Int?,
    /** The next sibling of the handoff: only the resume save looks at it, never the generator's videos. */
    val nextSibling: ResultEpisode? = null,
) {
    override fun toString(): String =
        "MappedWirePlayback(handoffIdPresent=${handoffId.isNotBlank()}, " +
            "episodeId=${episode.id}, linkCount=${links.size}, " +
            "subCount=${subtitles.size}, preferredLink=$preferredLink)"
}

/** Pure validated conversion from wire Handoff playback fields to upstream playback types. */
object WirePlaybackMapper {
    suspend fun map(handoff: Handoff): MappedWirePlayback {
        HandoffValidation.validateHandoff(handoff)
        val links = ArrayList<ExtractorLink>(handoff.links.size)
        for (link in handoff.links) {
            when (link) {
                is WireLink.Direct -> {
                    val audio = link.audio.map { track ->
                        newAudioFile(track.url) {
                            headers = track.headers.redactedHeaders()
                        }
                    }
                    links += buildExtractorLink(link, audio)
                }
            }
        }
        val subtitles = handoff.subs.map { sub ->
            SubtitleData(
                originalName = sub.originalName,
                nameSuffix = sub.nameSuffix,
                url = sub.url,
                origin = SubtitleOrigin.URL,
                mimeType = sub.mimeType,
                headers = sub.headers.redactedHeaders(),
                languageCode = sub.languageCode,
            )
        }
        return MappedWirePlayback(
            handoffId = handoff.id,
            profile = handoff.profile,
            header = handoff.header,
            episode = toEpisode(handoff.episode, handoff.header.poster),
            links = links,
            subtitles = subtitles,
            preferredLink = handoff.preferredLink,
            nextSibling = handoff.siblings.orEmpty()
                .filter { it.index > handoff.episode.index }
                .minByOrNull { it.index }
                ?.let { toEpisode(it, handoff.header.poster) },
        )
    }

    @Suppress("DEPRECATION")
    private fun buildExtractorLink(
        link: WireLink.Direct,
        audio: List<com.lagradost.cloudstream3.AudioFile>,
    ): ExtractorLink = RedactedExtractorLink(
        source = link.source,
        name = link.name,
        url = link.url,
        referer = link.referer,
        quality = link.quality,
        headers = link.headers.redactedHeaders(),
        type = when (link.type) {
            WireLinkType.VIDEO -> ExtractorLinkType.VIDEO
            WireLinkType.M3U8 -> ExtractorLinkType.M3U8
            WireLinkType.DASH -> ExtractorLinkType.DASH
        },
        audioTracks = audio,
    )

    /** TV-reconstructed link whose diagnostics never print URL/referer/header/audio values. */
    @Suppress("DEPRECATION")
    private class RedactedExtractorLink(
        source: String,
        name: String,
        url: String,
        referer: String,
        quality: Int,
        headers: Map<String, String>,
        type: ExtractorLinkType,
        audioTracks: List<com.lagradost.cloudstream3.AudioFile>,
    ) : ExtractorLink(
        source = source,
        name = name,
        url = url,
        referer = referer,
        quality = quality,
        headers = headers,
        extractorData = null,
        type = type,
        audioTracks = audioTracks,
    ), RedactedPlayerLink {
        override fun toString(): String =
            "ExtractorLink(sourcePresent=${source.isNotBlank()}, namePresent=${name.isNotBlank()}, " +
                "urlPresent=${url.isNotBlank()}, refererPresent=${referer.isNotBlank()}, " +
                "type=$type, headerCount=${headers.size}, audioCount=${audioTracks.size})"
    }

    private fun toEpisode(episode: WireEpisode, headerPoster: String?): ResultEpisode = ResultEpisode(
        headerName = episode.headerName,
        name = episode.name,
        poster = episode.poster ?: headerPoster,
        episode = episode.episode,
        seasonIndex = episode.seasonIndex,
        season = episode.season,
        data = episode.data,
        apiName = episode.apiName,
        id = episode.id,
        index = episode.index,
        position = episode.position,
        duration = episode.duration,
        score = null,
        description = null,
        isFiller = episode.isFiller,
        tvType = episode.tvType.toTvType(),
        parentId = episode.parentId,
        videoWatchState = when (episode.videoWatchState) {
            WireWatchState.None -> VideoWatchState.None
            WireWatchState.Watched -> VideoWatchState.Watched
        },
        totalEpisodeIndex = episode.totalEpisodeIndex,
        airDate = episode.airDate,
        runTime = episode.runTime,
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
