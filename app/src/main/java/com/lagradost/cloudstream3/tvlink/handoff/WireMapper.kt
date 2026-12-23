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

/** Per-source dropped resource counts for one wire mapping. No values or names in toString. */
data class WireMapperDropCounts(
    val credential: Int = 0,
    val requiresPhone: Int = 0,
    val unsupported: Int = 0,
) {
    val dropped: Int get() = credential + requiresPhone + unsupported

    override fun toString(): String =
        "WireMapperDropCounts(credential=$credential, requiresPhone=$requiresPhone, unsupported=$unsupported)"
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
    val links: List<WireLink.Direct>,
    val subs: List<WireSub>,
    val preferredLink: Int?,
    val droppedBySource: Map<String, WireMapperDropCounts>,
    val droppedSubs: Int,
    val droppedAudio: Int,
    val overflow: WireMapperOverflow,
) {
    val hasOverflow: Boolean get() = overflow.total > 0

    val droppedResourceCount: Int get() = droppedBySource.values.sumOf { it.dropped }

    override fun toString(): String =
        "MappedHandoff(linkCount=${links.size}, subCount=${subs.size}, " +
            "preferredLink=$preferredLink, droppedResources=$droppedResourceCount, " +
            "droppedSubs=$droppedSubs, droppedAudio=$droppedAudio, overflow=${overflow.total})"
}

/**
 * P1.3b phone-side mapper from actual upstream metadata/links/subtitles to wire DTOs.
 * Only Direct VIDEO/M3U8/DASH links and URL subtitles are mapped. DRM/playlist/torrent/magnet,
 * credential-bearing resources, invalid URLs/headers and oversize resources are dropped
 * individually; healthy siblings survive. No CookieManager/WebView/network/log calls.
 */
object WireMapper {
    private val credentialHeaderNames = setOf(
        "cookie",
        "set-cookie",
        "setcookie",
        "authorization",
        "proxy-authorization",
        "proxyauthorization",
    )

    fun map(
        header: DownloadObjects.DownloadHeaderCached,
        episode: ResultEpisode,
        links: List<ExtractorLink>,
        capabilities: ProviderCapabilityLookup,
        subtitles: List<SubtitleData> = emptyList(),
        preferredLink: Int? = null,
    ): MappedHandoff {
        val state = MapperState()
        val wireHeader = mapHeader(header.copy(
            apiName = cleanText(header.apiName), name = cleanText(header.name),
            url = cleanText(header.url, HandoffLimits.MAX_URL_UTF8_BYTES),
        ), state)
        val wireEpisode = mapEpisode(episode.copy(
            headerName = cleanText(episode.headerName), apiName = cleanText(episode.apiName),
            name = episode.name?.let { cleanText(it) },
            data = cleanText(episode.data, HandoffLimits.MAX_URL_UTF8_BYTES),
        ), state)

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
                state.addDrop(link.source, DropCategory.RequiresPhone)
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
            } else {
                mappedSubs += mapped
            }
        }

        val mappedPreferred = preferredLink?.let { originalToMapped[it] }
            ?: if (mappedLinks.isNotEmpty()) 0 else null

        return MappedHandoff(
            header = wireHeader,
            episode = wireEpisode,
            links = Collections.unmodifiableList(mappedLinks),
            subs = Collections.unmodifiableList(mappedSubs),
            preferredLink = mappedPreferred,
            droppedBySource = state.frozenDrops(),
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
                            header = result.header, episode = result.episode, siblings = null,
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
                    result.subs.isNotEmpty() -> result.copy(subs = result.subs.dropLast(1))
                    result.links.size > 1 -> {
                        val keep = result.preferredLink ?: 0
                        val remove = result.links.indices.last { it != keep }
                        result.copy(
                            links = result.links.filterIndexed { i, _ -> i != remove },
                            preferredLink = if (remove < keep) keep - 1 else keep,
                        )
                    }
                    else -> throw error
                }
            }
        }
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
        if (link is DrmExtractorLink || link is ExtractorLinkPlayList || !isDirectLinkType(link.type)) {
            state.addDrop(source, DropCategory.Unsupported)
            return null
        }

        val boundIssue = linkExceedsBounds(link)
        val category = if (hasCredentialHeader(link.headers)) {
            DropCategory.Credential
        } else {
            DropCategory.RequiresPhone
        }

        val decision = PortabilityCheck.classify(withoutAudio(link), capabilities)
        when (decision) {
            PortabilityDecision.Unsupported -> {
                state.addDrop(source, DropCategory.Unsupported)
                return null
            }
            PortabilityDecision.RequiresPhone -> {
                if (boundIssue) state.overflowLinks += 1
                state.addDrop(source, category)
                return null
            }
            PortabilityDecision.Sendable -> Unit
        }

        val headerReferers = link.headers.entries.filter { it.key.equals("referer", ignoreCase = true) }
        if (headerReferers.size > 1) {
            state.addDrop(source, category)
            return null
        }
        val headerReferer = headerReferers.firstOrNull()?.value
        if (headerReferer != null && link.referer.isNotEmpty() && headerReferer != link.referer) {
            // Header Referer and field disagree: never misforward either value.
            state.addDrop(source, category)
            return null
        }
        val resolvedReferer = headerReferer ?: link.referer


        val prepared = PhoneRequestHeaders.prepare(
            headers = link.headers,
            referer = resolvedReferer,
        )
        if (prepared !is PhoneHeaderResult.Prepared) {
            if (headersExceedBounds(link.headers) ||
                (link.headers.size >= HandoffLimits.MAX_HEADERS && !hasUserAgent(link.headers))
            ) {
                state.overflowLinks += 1
            }
            state.addDrop(source, category)
            return null
        }

        val audio = mapAudio(link, state)
        return WireLink.Direct(
            name = cleanText(link.name),
            source = cleanText(link.source),
            quality = link.quality,
            headers = prepared.headers,
            referer = prepared.referer ?: "",
            url = encodeMediaSpaces(link.url),
            type = mapLinkType(link.type),
            audio = audio,
        )
    }

    private fun mapAudio(link: ExtractorLink, state: MapperState): List<WireAudio> {
        val mapped = ArrayList<WireAudio>()
        val source = link.source
        for (track in link.audioTracks) {
            val headers = track.headers.orEmpty()
            val boundIssue = HandoffValidation.utf8Size(track.url) > HandoffLimits.MAX_URL_UTF8_BYTES ||
                headersExceedBounds(headers) ||
                (headers.size >= HandoffLimits.MAX_HEADERS && !hasUserAgent(headers))
            val category = if (hasCredentialHeader(headers)) {
                DropCategory.Credential
            } else {
                DropCategory.RequiresPhone
            }
            if (!PortabilityCheck.isSendableSubtitle(encodeMediaSpaces(track.url), track.headers)) {
                state.droppedAudio += 1
                if (boundIssue) state.overflowAudio += 1
                state.addDrop(source, category)
                continue
            }
            val prepared = PhoneRequestHeaders.prepare(headers = headers, referer = null)
            if (prepared !is PhoneHeaderResult.Prepared) {
                state.droppedAudio += 1
                if (boundIssue) state.overflowAudio += 1
                state.addDrop(source, category)
                continue
            }
            if (mapped.size >= HandoffLimits.MAX_AUDIO) {
                state.droppedAudio += 1
                state.overflowAudio += 1
                state.addDrop(source, DropCategory.RequiresPhone)
                continue
            }
            mapped += WireAudio(url = encodeMediaSpaces(track.url), headers = prepared.headers)
        }
        return Collections.unmodifiableList(mapped)
    }

    private fun mapSubtitle(subtitle: SubtitleData, state: MapperState): WireSub? {
        if (subtitle.origin != SubtitleOrigin.URL) return null
        val boundIssue = HandoffValidation.utf8Size(subtitle.url) > HandoffLimits.MAX_URL_UTF8_BYTES ||
            headersExceedBounds(subtitle.headers) ||
            (subtitle.headers.size >= HandoffLimits.MAX_HEADERS && !hasUserAgent(subtitle.headers)) ||
            HandoffValidation.utf8Size(subtitle.originalName) > HandoffLimits.MAX_NAME_UTF8_BYTES ||
            HandoffValidation.utf8Size(subtitle.nameSuffix) > HandoffLimits.MAX_NAME_UTF8_BYTES ||
            HandoffValidation.utf8Size(subtitle.mimeType) > HandoffLimits.MAX_NAME_UTF8_BYTES ||
            subtitle.languageCode?.let {
                HandoffValidation.utf8Size(it) > HandoffLimits.MAX_NAME_UTF8_BYTES
            } == true

        if (!PortabilityCheck.isSendableSubtitle(encodeMediaSpaces(subtitle.url), subtitle.headers)) {
            state.droppedSubs += 1
            if (boundIssue) state.overflowSubs += 1
            return null
        }
        val prepared = PhoneRequestHeaders.prepare(headers = subtitle.headers, referer = null)
        if (prepared !is PhoneHeaderResult.Prepared) {
            state.droppedSubs += 1
            if (boundIssue) state.overflowSubs += 1
            return null
        }

        val languageCode = subtitle.languageCode?.takeIf { it.isNotBlank() }
        return WireSub(
            url = encodeMediaSpaces(subtitle.url),
            originalName = cleanText(subtitle.originalName),
            nameSuffix = if (subtitle.nameSuffix.isEmpty()) "" else cleanText(subtitle.nameSuffix),
            mimeType = cleanText(subtitle.mimeType),
            languageCode = languageCode?.let { cleanText(it) },
            headers = prepared.headers,
        )
    }

    private fun linkExceedsBounds(link: ExtractorLink): Boolean =
        HandoffValidation.utf8Size(link.name) > HandoffLimits.MAX_NAME_UTF8_BYTES ||
            HandoffValidation.utf8Size(link.source) > HandoffLimits.MAX_NAME_UTF8_BYTES ||
            HandoffValidation.utf8Size(link.url) > HandoffLimits.MAX_URL_UTF8_BYTES ||
            HandoffValidation.utf8Size(link.referer) > HandoffLimits.MAX_URL_UTF8_BYTES ||
            headersExceedBounds(link.headers) ||
            (link.headers.size >= HandoffLimits.MAX_HEADERS && !hasUserAgent(link.headers))

    private fun headersExceedBounds(headers: Map<String, String>): Boolean {
        if (headers.size > HandoffLimits.MAX_HEADERS) return true
        for ((name, value) in headers) {
            if (HandoffValidation.utf8Size(name) > HandoffLimits.MAX_HEADER_NAME_UTF8_BYTES) return true
            if (HandoffValidation.utf8Size(value) > HandoffLimits.MAX_HEADER_VALUE_UTF8_BYTES) return true
        }
        return false
    }

    private fun hasCredentialHeader(headers: Map<String, String>): Boolean =
        headers.keys.any { it.trim().lowercase(Locale.ROOT) in credentialHeaderNames }

    private fun hasUserAgent(headers: Map<String, String>): Boolean =
        headers.keys.any { it.equals("User-Agent", ignoreCase = true) }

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

    @Suppress("DEPRECATION")
    private fun withoutAudio(link: ExtractorLink): ExtractorLink = ExtractorLink(
        source = cleanText(link.source),
        name = cleanText(link.name),
        url = encodeMediaSpaces(link.url),
        referer = link.referer,
        quality = link.quality,
        headers = link.headers,
        extractorData = link.extractorData,
        type = link.type,
        audioTracks = emptyList(),
    )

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

    private enum class DropCategory { Credential, RequiresPhone, Unsupported }

    private class MutableDrop {
        var credential: Int = 0
        var requiresPhone: Int = 0
        var unsupported: Int = 0
    }

    private class MapperState {
        var droppedSubs: Int = 0
        var droppedAudio: Int = 0
        var overflowLinks: Int = 0
        var overflowSubs: Int = 0
        var overflowAudio: Int = 0
        var overflowMetadata: Int = 0
        private val drops = LinkedHashMap<String, MutableDrop>()

        fun addDrop(source: String, category: DropCategory) {
            val entry = drops.getOrPut(source) { MutableDrop() }
            when (category) {
                DropCategory.Credential -> entry.credential += 1
                DropCategory.RequiresPhone -> entry.requiresPhone += 1
                DropCategory.Unsupported -> entry.unsupported += 1
            }
        }

        fun frozenDrops(): Map<String, WireMapperDropCounts> {
            val result = LinkedHashMap<String, WireMapperDropCounts>(drops.size)
            for ((source, value) in drops) {
                result[source] = WireMapperDropCounts(
                    credential = value.credential,
                    requiresPhone = value.requiresPhone,
                    unsupported = value.unsupported,
                )
            }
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
