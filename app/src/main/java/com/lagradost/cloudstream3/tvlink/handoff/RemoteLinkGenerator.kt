package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.tvlink.PlayerRemotePort
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType

/**
 * P1.5b remote handoff generator: replays already-resolved portable links and URL subtitles
 * for the single clicked episode. No local provider resolution, siblings, next/prev or refresh
 * network calls; ResolveRequest is P3.
 */
class RemoteLinkGenerator(
    episodes: List<ResultEpisode>,
    links: List<ExtractorLink>,
    subtitles: List<SubtitleData> = emptyList(),
    preferredLink: Int? = null,
    /** Next episode of the phone's list, for the resume save only (not playable here). */
    val nextSiblingMeta: ResultEpisode? = null,
) : VideoGenerator<ResultEpisode>(episodes.take(1)) {
    private val orderedLinks: List<VideoLink>
    private val urlSubtitles: List<SubtitleData>
    private val hasPreferred: Boolean

    init {
        val validPreferred = preferredLink?.takeIf { it in links.indices }
        val ordered = if (validPreferred != null) {
            listOf(links[validPreferred]) + links.filterIndexed { index, _ ->
                index != validPreferred
            }
        } else {
            links
        }
        orderedLinks = ordered.map { link ->
            Pair<ExtractorLink?, ExtractorUri?>(link, null)
        }
        urlSubtitles = subtitles.filter { subtitle ->
            subtitle.origin == SubtitleOrigin.URL && isHttpUrl(subtitle.url)
        }
        hasPreferred = validPreferred != null
        if (validPreferred != null) {
            PlayerRemotePort.forceInitialLink(this, orderedLinks.first())
        }
    }

    override val hasCache: Boolean = false
    override val canSkipLoading: Boolean = false

    override fun getId(index: Int): Int? = videos.getOrNull(index)?.id

    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
        isCasting: Boolean,
    ): Boolean {
        // P1 only replays the clicked episode; other indices/siblings/resolve are unsupported.
        if (offset != 0 || videos.getOrNull(offset) == null) return false

        orderedLinks.forEach { link ->
            val linkType = link.first?.type
            if (linkType != null && sourceTypes.contains(linkType)) {
                callback(link)
            }
        }
        urlSubtitles.forEach(subtitleCallback)
        return true
    }

    override fun toString(): String =
        "RemoteLinkGenerator(episodes=${videos.size}, links=${orderedLinks.size}, " +
            "subs=${urlSubtitles.size}, hasPreferred=$hasPreferred)"

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)
}
