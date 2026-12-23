package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.util.Collections
import java.util.Locale

enum class PortabilityDecision {
    Sendable,
    RequiresPhone,
    Unsupported,
}

data class ProviderCapabilities(
    val overridesVideoInterceptor: Boolean = false,
    val overridesExtractorVerifier: Boolean = false,
)

fun interface ProviderCapabilityLookup {
    fun capabilitiesFor(source: String): ProviderCapabilities
}

data class PortabilityCounts(
    val sendable: Int,
    val requiresPhone: Int,
    val unsupported: Int,
) {
    val total: Int get() = sendable + requiresPhone + unsupported

    override fun toString(): String =
        "PortabilityCounts(sendable=$sendable, requiresPhone=$requiresPhone, unsupported=$unsupported)"
}

data class SourceDropCounts(
    val requiresPhone: Int,
    val unsupported: Int,
) {
    val dropped: Int get() = requiresPhone + unsupported

    override fun toString(): String =
        "SourceDropCounts(requiresPhone=$requiresPhone, unsupported=$unsupported, dropped=$dropped)"
}

class PortabilityResult internal constructor(
    val links: List<ExtractorLink>,
    val counts: PortabilityCounts,
    /** Explicit source-name-only dropped summary; no URLs, headers or secrets. */
    val droppedBySource: Map<String, SourceDropCounts>,
) {
    val sendableCount: Int get() = counts.sendable
    val requiresPhoneCount: Int get() = counts.requiresPhone
    val unsupportedCount: Int get() = counts.unsupported
    val totalCount: Int get() = counts.total

    /** Aggregate counts only: never dump links, source names, URLs or headers implicitly. */
    override fun toString(): String =
        "PortabilityResult(sendable=${counts.sendable}, requiresPhone=${counts.requiresPhone}, unsupported=${counts.unsupported})"
}

object PortabilityCheck {
    fun classify(
        link: ExtractorLink,
        capabilities: ProviderCapabilityLookup,
    ): PortabilityDecision {
        if (link is DrmExtractorLink || link is ExtractorLinkPlayList) {
            return PortabilityDecision.Unsupported
        }
        if (link.type == ExtractorLinkType.TORRENT || link.type == ExtractorLinkType.MAGNET) {
            return PortabilityDecision.Unsupported
        }
        if (link.url.trim().startsWith("magnet:", ignoreCase = true)) {
            return PortabilityDecision.Unsupported
        }

        val provider = capabilities.capabilitiesFor(link.source)
        if (provider.overridesVideoInterceptor) {
            return PortabilityDecision.RequiresPhone
        }
        if (link.extractorData != null && provider.overridesExtractorVerifier) {
            return PortabilityDecision.RequiresPhone
        }
        if (!isSendableUrl(link.url)) {
            return PortabilityDecision.RequiresPhone
        }
        if (hasCredentialHeader(link.headers)) {
            return PortabilityDecision.RequiresPhone
        }
        if (hasUnsafeUrlMetadata(link)) {
            return PortabilityDecision.RequiresPhone
        }
        return PortabilityDecision.Sendable
    }

    fun evaluate(
        links: Iterable<ExtractorLink>,
        capabilities: ProviderCapabilityLookup,
    ): PortabilityResult {
        val kept = ArrayList<ExtractorLink>()
        val droppedBySource = LinkedHashMap<String, MutableSourceDropCounts>()
        var sendable = 0
        var requiresPhone = 0
        var unsupported = 0
        for (link in links) {
            when (classify(link, capabilities)) {
                PortabilityDecision.Sendable -> {
                    kept += link
                    sendable += 1
                }
                PortabilityDecision.RequiresPhone -> {
                    requiresPhone += 1
                    droppedBySource.getOrPut(link.source) { MutableSourceDropCounts() }
                        .requiresPhone += 1
                }
                PortabilityDecision.Unsupported -> {
                    unsupported += 1
                    droppedBySource.getOrPut(link.source) { MutableSourceDropCounts() }
                        .unsupported += 1
                }
            }
        }
        val sourceCounts = LinkedHashMap<String, SourceDropCounts>()
        for ((source, value) in droppedBySource) {
            if (value.requiresPhone > 0 || value.unsupported > 0) {
                sourceCounts[source] = SourceDropCounts(
                    requiresPhone = value.requiresPhone,
                    unsupported = value.unsupported,
                )
            }
        }
        return PortabilityResult(
            links = Collections.unmodifiableList(kept),
            counts = PortabilityCounts(sendable, requiresPhone, unsupported),
            droppedBySource = Collections.unmodifiableMap(sourceCounts),
        )
    }

    private class MutableSourceDropCounts {
        var requiresPhone: Int = 0
        var unsupported: Int = 0
    }

    private val credentialHeaders = setOf(
        "cookie",
        "set-cookie",
        "setcookie",
        "authorization",
        "proxy-authorization",
        "proxyauthorization",
    )

    private fun hasCredentialHeader(headers: Map<String, String>): Boolean =
        headers.keys.any { key ->
            key.trim().lowercase(Locale.ROOT) in credentialHeaders
        }

    /** Same shared policy the TV applies on receipt; one rule set for every URL-bearing value. */
    private fun isSendableUrl(url: String): Boolean = SharedMediaUrlPolicy.isValidMediaUrl(url)

    private fun hasUnsafeUrlMetadata(link: ExtractorLink): Boolean {
        if (!SharedMediaUrlPolicy.isValidReferer(link.referer)) return true
        if (SharedMediaUrlPolicy.checkHeaderUrls(link.headers) != null) return true
        return link.audioTracks.any { audio ->
            val headers = audio.headers.orEmpty()
            !isSendableUrl(audio.url) ||
                hasCredentialHeader(headers) ||
                SharedMediaUrlPolicy.checkHeaderUrls(headers) != null
        }
    }

    /**
     * Subtitle URL + headers under the same policy; a failing subtitle is dropped on its own
     * without affecting other subtitles or links.
     */
    fun isSendableSubtitle(url: String, headers: Map<String, String>?): Boolean {
        val map = headers.orEmpty()
        return isSendableUrl(url) &&
            !hasCredentialHeader(map) &&
            SharedMediaUrlPolicy.checkHeaderUrls(map) == null
    }
}
