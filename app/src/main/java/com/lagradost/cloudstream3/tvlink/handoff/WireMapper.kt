package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy
import com.lagradost.cloudstream3.lanlink.wire.WireAudio
import com.lagradost.cloudstream3.lanlink.wire.WireEpisode
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireLink
import com.lagradost.cloudstream3.lanlink.wire.WireLinkType
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.wire.WireSub
import com.lagradost.cloudstream3.lanlink.wire.WireWatchState
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.util.Collections
import java.util.Locale

/** Per-source drops by exact [HandoffDropRule] enum; stable enum codes only, never values. */
data class WireMapperDropCounts(
    val counts: Map<HandoffDropRule, Int> = emptyMap(),
) {
    val dropped: Int get() = counts.values.sum()

    operator fun get(rule: HandoffDropRule): Int = counts[rule] ?: 0

    override fun toString(): String =
        "WireMapperDropCounts(" + HandoffDropRule.entries.joinToString(", ") { "${it.name}=${get(it)}" } + ")"

    companion object {
        fun of(rule: HandoffDropRule, count: Int = 1): WireMapperDropCounts =
            WireMapperDropCounts(mapOf(rule to count))

        fun of(vararg rules: Pair<HandoffDropRule, Int>): WireMapperDropCounts =
            WireMapperDropCounts(linkedMapOf(*rules))
    }
}

/** Bound/limit failures seen while mapping. Non-zero means callers must not build a Handoff. */
data class WireMapperOverflow(
    val links: Int = 0,
    val subs: Int = 0,
    val audio: Int = 0,
    val metadata: Int = 0,
) {
    val total: Int get() = links + subs + audio + metadata

    override fun toString(): String =
        "WireMapperOverflow(links=$links, subs=$subs, audio=$audio, metadata=$metadata)"
}

/**
 * Mapped P1 handoff content. Deliberately excludes handoff id/profile binding/lease fields;
 * final Handoff construction remains in the runtime (which also enforces the 60_000-byte body).
 * Overflow counts describe trimmed resources; usable siblings remain sendable.
 */
data class MappedHandoff(
    val header: WireHeader,
    val episode: WireEpisode,
    val siblings: List<WireEpisode> = emptyList(),
    val links: List<WireLink.Direct>,
    val subs: List<WireSub>,
    val preferredLink: Int?,
    val droppedBySource: Map<String, WireMapperDropCounts>,
    val droppedRules: Map<HandoffDropRule, Int>,
    val droppedSubs: Int,
    val droppedAudio: Int,
    val overflow: WireMapperOverflow,
) {
    val hasOverflow: Boolean get() = overflow.total > 0

    val droppedResourceCount: Int get() = droppedBySource.values.sumOf { it.dropped }

    override fun toString(): String =
        "MappedHandoff(linkCount=${links.size}, subCount=${subs.size}, " +
            "preferredLink=$preferredLink, droppedResources=$droppedResourceCount, " +
            "droppedSubs=$droppedSubs, droppedAudio=$droppedAudio, overflow=${overflow.total}, " +
            "droppedRules=" + HandoffDropRule.entries.joinToString(",") { "${it.name}=${droppedRules[it] ?: 0}" } + ")"
}

/**
 * P1.3b phone-side mapper from actual upstream metadata/links/subtitles to wire DTOs.
 * Only Direct VIDEO/M3U8/DASH links and URL subtitles are mapped. DRM/playlist/torrent/magnet
 * and invalid/local/non-http media URLs are refused; illegal individual headers are dropped and
 * all valid upstream headers (including credentials) are forwarded. No CookieManager/WebView/
 * network/log calls.
 */
object WireMapper {

    fun map(
        header: DownloadObjects.DownloadHeaderCached,
        episode: ResultEpisode,
        links: List<ExtractorLink>,
        capabilities: ProviderCapabilityLookup,
        subtitles: List<SubtitleData> = emptyList(),
        preferredLink: Int? = null,
        siblings: List<ResultEpisode> = emptyList(),
    ): MappedHandoff {
        val state = MapperState()
        val wireHeader = mapHeader(header.copy(
            apiName = cleanText(header.apiName), name = cleanText(header.name),
            url = cleanText(header.url, HandoffLimits.MAX_URL_UTF8_BYTES),
        ), state)
        val baseEpisode = mapEpisode(episode.copy(
            headerName = cleanText(episode.headerName), apiName = cleanText(episode.apiName),
            name = episode.name?.let { cleanText(it) },
            data = cleanText(episode.data, HandoffLimits.MAX_URL_UTF8_BYTES),
        ), state)
        val mappedSiblings = siblings.take(HandoffLimits.MAX_SIBLINGS).mapNotNull { sibling ->
            val mapped = mapEpisode(sibling.copy(
                headerName = cleanText(sibling.headerName),
                apiName = cleanText(sibling.apiName),
                name = sibling.name?.let { cleanText(it) },
                data = cleanText(sibling.data, HandoffLimits.MAX_URL_UTF8_BYTES),
            ), state)
            val relation = com.lagradost.cloudstream3.tvlink.TvLinkEpisodeOrder.compare(sibling, episode)
            mapped.copy(index = if (relation < 0) 0 else 2)
        }

        val mappedLinks = ArrayList<WireLink.Direct>()
        val originalToMapped = HashMap<Int, Int>()
        val order = links.indices.toMutableList()
        // Keep the selected link even when it lies beyond the list cap or body budget.
        if (preferredLink != null && preferredLink in links.indices) {
            order.remove(preferredLink)
            order.add(0, preferredLink)
        }
        order.forEach { index ->
            val link = links[index]
            val mapped = mapLink(link, capabilities, state) ?: return@forEach
            if (mappedLinks.size >= HandoffLimits.MAX_LINKS) {
                state.overflowLinks += 1
                state.addDrop(link.source, HandoffDropRule.CANNOT_FIT)
            } else {
                originalToMapped[index] = mappedLinks.size
                mappedLinks += mapped
            }
        }

        val mappedSubs = ArrayList<WireSub>()
        for (subtitle in subtitles) {
            val mapped = mapSubtitle(subtitle, state) ?: continue
            if (mappedSubs.size >= HandoffLimits.MAX_SUBS) {
                state.droppedSubs += 1
                state.overflowSubs += 1
                state.addRule(HandoffDropRule.CANNOT_FIT)
            } else {
                mappedSubs += mapped
            }
        }

        val mappedPreferred = preferredLink?.let { originalToMapped[it] }
            ?: if (mappedLinks.isNotEmpty()) 0 else null

        // The wire index only orders the current episode relative to its immediate siblings;
        // normalize to {prev=0, current=1, next=2} so provider index 0 cannot clamp a prev to 0.
        val normalizedEpisode = if (mappedSiblings.isEmpty()) baseEpisode else baseEpisode.copy(index = 1)
        return MappedHandoff(
            header = wireHeader,
            episode = normalizedEpisode,
            siblings = Collections.unmodifiableList(mappedSiblings),
            links = Collections.unmodifiableList(mappedLinks),
            subs = Collections.unmodifiableList(mappedSubs),
            preferredLink = mappedPreferred,
            droppedBySource = state.frozenDrops(),
            droppedRules = state.frozenRules(),
            droppedSubs = state.droppedSubs,
            droppedAudio = state.droppedAudio,
            overflow = state.frozenOverflow(),
        )
    }

    /** Conservative envelope fields leave room for the real operation/profile identifiers. */
    internal fun fitBody(input: MappedHandoff): MappedHandoff {
        var result = input
        while (true) {
            try {
                com.lagradost.cloudstream3.lanlink.wire.WireCodec.encode(
                    com.lagradost.cloudstream3.lanlink.wire.WireCodec.handoffEnvelope(
                        com.lagradost.cloudstream3.lanlink.wire.Handoff(
                            id = "a".repeat(HandoffLimits.MAX_ID_UTF8_BYTES), leaseGen = Long.MAX_VALUE,
                            profile = com.lagradost.cloudstream3.lanlink.wire.ProfileBindingRef(
                                Int.MAX_VALUE, Int.MAX_VALUE, "0".repeat(32)),
                            header = result.header, episode = result.episode,
                            siblings = result.siblings.takeIf { it.isNotEmpty() },
                            links = result.links, subs = result.subs, preferredLink = result.preferredLink,
                            startPositionMs = Long.MAX_VALUE,
                        ), sequence = Long.MAX_VALUE,
                    ),
                )
                return result
            } catch (error: com.lagradost.cloudstream3.lanlink.wire.WireFormatException) {
                // Only the body budget is recoverable by dropping optional tail resources.
                if (error.message != "Handoff body exceeds 60000 bytes") throw error
                result = when {
                    result.subs.isNotEmpty() -> result.copy(
                        subs = result.subs.dropLast(1),
                        droppedSubs = result.droppedSubs + 1,
                        droppedRules = result.incrementRule(HandoffDropRule.CANNOT_FIT),
                    )
                    result.siblings.isNotEmpty() -> result.copy(
                        siblings = result.siblings.dropLast(1),
                        droppedRules = result.incrementRule(HandoffDropRule.CANNOT_FIT),
                    )
                    result.links.size > 1 -> {
                        val keep = result.preferredLink ?: 0
                        val remove = result.links.indices.last { it != keep }
                        val dropped = result.links[remove] as WireLink.Direct
                        result.copy(
                            links = result.links.filterIndexed { i, _ -> i != remove },
                            preferredLink = if (remove < keep) keep - 1 else keep,
                            droppedBySource = result.incrementSource(dropped.source, HandoffDropRule.CANNOT_FIT),
                            droppedRules = result.incrementRule(HandoffDropRule.CANNOT_FIT),
                        )
                    }
                    else -> throw error
                }
            }
        }
    }

    private fun MappedHandoff.incrementRule(rule: HandoffDropRule): Map<HandoffDropRule, Int> {
        val out = LinkedHashMap<HandoffDropRule, Int>(droppedRules)
        out[rule] = (out[rule] ?: 0) + 1
        return Collections.unmodifiableMap(out)
    }

    private fun MappedHandoff.incrementSource(source: String, rule: HandoffDropRule): Map<String, WireMapperDropCounts> {
        val out = LinkedHashMap<String, WireMapperDropCounts>(droppedBySource)
        val old = out[source]?.counts.orEmpty()
        val counts = LinkedHashMap<HandoffDropRule, Int>(old)
        counts[rule] = (counts[rule] ?: 0) + 1
        out[source] = WireMapperDropCounts(Collections.unmodifiableMap(counts))
        return Collections.unmodifiableMap(out)
    }

    private fun mapHeader(
        header: DownloadObjects.DownloadHeaderCached,
        state: MapperState,
    ): WireHeader {
        var issues = 0
        if (!isNameOk(header.apiName)) issues += 1
        if (!isNameOk(header.name)) issues += 1
        if (!isMetadataTextOk(header.url, HandoffLimits.MAX_URL_UTF8_BYTES)) issues += 1
        val poster = header.poster?.let { value ->
            if (SharedMediaUrlPolicy.isValidMediaUrl(value)) value else {
                issues += 1
                null
            }
        }
        state.overflowMetadata += issues
        return WireHeader(
            apiName = header.apiName,
            url = header.url,
            type = mapMediaType(header.type),
            name = header.name,
            poster = poster,
            id = header.id,
        )
    }

    private fun mapEpisode(episode: ResultEpisode, state: MapperState): WireEpisode {
        var issues = 0
        if (!isNameOk(episode.headerName)) issues += 1
        if (!isNameOk(episode.apiName)) issues += 1
        if (!isMetadataTextOk(episode.data, maxBytes = HandoffLimits.MAX_URL_UTF8_BYTES)) issues += 1

        val name = episode.name?.let { value ->
            if (value.isEmpty()) null
            else if (isNameOk(value)) value
            else {
                issues += 1
                null
            }
        }
        val poster = episode.poster?.let { value ->
            if (SharedMediaUrlPolicy.isValidMediaUrl(value)) value else {
                issues += 1
                null
            }
        }
        state.overflowMetadata += issues

        return WireEpisode(
            headerName = episode.headerName,
            name = name,
            poster = poster,
            episode = episode.episode.coerceAtLeast(0),
            seasonIndex = episode.seasonIndex?.takeIf { it >= 0 },
            season = episode.season?.takeIf { it >= 0 },
            data = episode.data,
            apiName = episode.apiName,
            id = episode.id,
            index = episode.index.coerceAtLeast(0),
            position = episode.position.coerceAtLeast(0L),
            duration = episode.duration.coerceAtLeast(0L),
            isFiller = episode.isFiller,
            tvType = mapMediaType(episode.tvType),
            parentId = episode.parentId,
            videoWatchState = mapWatchState(episode.videoWatchState),
            totalEpisodeIndex = episode.totalEpisodeIndex?.takeIf { it >= 0 },
            airDate = episode.airDate?.takeIf { it >= 0 },
            runTime = episode.runTime?.takeIf { it >= 0 },
        )
    }

    private fun mapLink(
        link: ExtractorLink,
        capabilities: ProviderCapabilityLookup,
        state: MapperState,
    ): WireLink.Direct? {
        val source = link.source
        val encodedUrl = encodeMediaSpaces(link.url)
        val rule = PortabilityCheck.refusalRule(link, encodedUrl)
        if (rule != null) {
            state.addDrop(source, rule)
            return null
        }

        val prepared = PhoneRequestHeaders.prepare(
            headers = link.headers,
            referer = link.referer,
        )

        val audio = mapAudio(link, state)
        return WireLink.Direct(
            name = cleanText(link.name),
            source = cleanText(link.source),
            quality = link.quality,
            headers = prepared.headers,
            referer = prepared.referer ?: "",
            url = encodedUrl,
            type = mapLinkType(link.type),
            audio = audio,
        )
    }

    private fun mapAudio(link: ExtractorLink, state: MapperState): List<WireAudio> {
        val mapped = ArrayList<WireAudio>()
        val source = link.source
        for (track in link.audioTracks) {
            val encodedUrl = encodeMediaSpaces(track.url)
            val rule = PortabilityCheck.refusalRuleForUrl(encodedUrl)
            if (rule != null) {
                state.droppedAudio += 1
                state.addDrop(source, rule)
                continue
            }
            val prepared = PhoneRequestHeaders.prepareSubresource(track.headers.orEmpty())
            if (mapped.size >= HandoffLimits.MAX_AUDIO) {
                state.droppedAudio += 1
                state.overflowAudio += 1
                state.addDrop(source, HandoffDropRule.CANNOT_FIT)
                continue
            }
            mapped += WireAudio(url = encodedUrl, headers = prepared.headers)
        }
        return Collections.unmodifiableList(mapped)
    }

    private fun mapSubtitle(subtitle: SubtitleData, state: MapperState): WireSub? {
        if (subtitle.origin != SubtitleOrigin.URL) return null
        val encodedUrl = encodeMediaSpaces(subtitle.url)
        val rule = PortabilityCheck.refusalRuleForUrl(encodedUrl)
        if (rule != null) {
            state.droppedSubs += 1
            state.addRule(rule)
            return null
        }
        val prepared = PhoneRequestHeaders.prepareSubresource(subtitle.headers)
        val languageCode = subtitle.languageCode?.takeIf { it.isNotBlank() }
        return WireSub(
            url = encodedUrl,
            originalName = cleanText(subtitle.originalName),
            nameSuffix = if (subtitle.nameSuffix.isEmpty()) "" else cleanText(subtitle.nameSuffix),
            mimeType = cleanText(subtitle.mimeType),
            languageCode = languageCode?.let { cleanText(it) },
            headers = prepared.headers,
        )
    }

    private fun isNameOk(value: String): Boolean =
        isMetadataTextOk(value, maxBytes = HandoffLimits.MAX_NAME_UTF8_BYTES)

    private fun isNameSuffixOk(value: String): Boolean =
        value.isEmpty() || isNameOk(value)

    private fun isMetadataTextOk(value: String, maxBytes: Int): Boolean {
        if (value.isEmpty() || value.isBlank()) return false
        if (HandoffValidation.utf8Size(value) > maxBytes) return false
        return !SharedMediaUrlPolicy.containsForbiddenText(value)
    }

    private fun isDirectLinkType(type: ExtractorLinkType): Boolean =
        type == ExtractorLinkType.VIDEO ||
            type == ExtractorLinkType.M3U8 ||
            type == ExtractorLinkType.DASH

    private fun mapLinkType(type: ExtractorLinkType): WireLinkType = when (type) {
        ExtractorLinkType.VIDEO -> WireLinkType.VIDEO
        ExtractorLinkType.M3U8 -> WireLinkType.M3U8
        ExtractorLinkType.DASH -> WireLinkType.DASH
        else -> throw IllegalStateException("unsupported direct link type")
    }

    private fun mapMediaType(type: TvType): WireMediaType = when (type) {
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

    private fun mapWatchState(state: VideoWatchState): WireWatchState = when (state) {
        VideoWatchState.None -> WireWatchState.None
        VideoWatchState.Watched -> WireWatchState.Watched
    }

    internal fun encodeMediaSpaces(value: String): String = value.replace(" ", "%20")

    /** Strip forbidden code points and truncate on UTF-8 code point boundaries. */
    internal fun cleanText(value: String, maxBytes: Int = HandoffLimits.MAX_NAME_UTF8_BYTES): String {
        val out = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < value.length) {
            val cp = value.codePointAt(index)
            val part = String(Character.toChars(cp))
            index += Character.charCount(cp)
            if (SharedMediaUrlPolicy.containsForbiddenText(part)) continue
            val size = HandoffValidation.utf8Size(part)
            if (bytes + size > maxBytes) break
            out.append(part)
            bytes += size
        }
        return out.toString().takeIf { it.isNotBlank() } ?: "Unknown"
    }

    private class MutableDrop {
        val counts = java.util.EnumMap<HandoffDropRule, Int>(HandoffDropRule::class.java)
    }

    private class MapperState {
        var droppedSubs: Int = 0
        var droppedAudio: Int = 0
        var overflowLinks: Int = 0
        var overflowSubs: Int = 0
        var overflowAudio: Int = 0
        var overflowMetadata: Int = 0
        private val drops = LinkedHashMap<String, MutableDrop>()
        private val rules = java.util.EnumMap<HandoffDropRule, Int>(HandoffDropRule::class.java)

        fun addRule(rule: HandoffDropRule) {
            rules[rule] = (rules[rule] ?: 0) + 1
        }

        fun addDrop(source: String, rule: HandoffDropRule) {
            val entry = drops.getOrPut(source) { MutableDrop() }
            entry.counts[rule] = (entry.counts[rule] ?: 0) + 1
            addRule(rule)
        }

        fun frozenDrops(): Map<String, WireMapperDropCounts> {
            val result = LinkedHashMap<String, WireMapperDropCounts>(drops.size)
            for ((source, value) in drops) {
                val counts = LinkedHashMap<HandoffDropRule, Int>(value.counts.size)
                for ((rule, count) in value.counts) counts[rule] = count
                result[source] = WireMapperDropCounts(Collections.unmodifiableMap(counts))
            }
            return Collections.unmodifiableMap(result)
        }

        fun frozenRules(): Map<HandoffDropRule, Int> {
            val result = LinkedHashMap<HandoffDropRule, Int>(rules.size)
            for ((rule, count) in rules) result[rule] = count
            return Collections.unmodifiableMap(result)
        }

        fun frozenOverflow(): WireMapperOverflow = WireMapperOverflow(
            links = overflowLinks,
            subs = overflowSubs,
            audio = overflowAudio,
            metadata = overflowMetadata,
        )
    }
}
