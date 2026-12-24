package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy
import com.lagradost.cloudstream3.lanlink.wire.UrlViolation
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.util.Locale

/** Exact wire refusal drop-rule codes. Stable enum names/counts only; never input values. */
enum class HandoffDropRule {
    DRM,
    PLAYLIST,
    TORRENT,
    MAGNET,
    URL_NON_HTTP,
    URL_INVALID,
    URL_LOCAL,
    URL_TOO_LONG,
    CANNOT_FIT,
}

enum class PortabilityDecision {
    Sendable,
    Unsupported,
}

data class ProviderCapabilities(
    val overridesVideoInterceptor: Boolean = false,
    val overridesExtractorVerifier: Boolean = false,
)

fun interface ProviderCapabilityLookup {
    fun capabilitiesFor(source: String): ProviderCapabilities
}

object PortabilityCheck {
    private val schemePattern = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

    /** Refuse only unsupported media kinds/URLs; headers/referer are sanitized, never a refusal. */
    fun refusalRule(link: ExtractorLink, mediaUrl: String = link.url): HandoffDropRule? {
        if (link is DrmExtractorLink) return HandoffDropRule.DRM
        if (link is ExtractorLinkPlayList) return HandoffDropRule.PLAYLIST
        if (link.type == ExtractorLinkType.TORRENT) return HandoffDropRule.TORRENT
        if (link.type == ExtractorLinkType.MAGNET ||
            mediaUrl.trim().startsWith("magnet:", ignoreCase = true)
        ) {
            return HandoffDropRule.MAGNET
        }
        return refusalRuleForUrl(mediaUrl)
    }

    fun refusalRuleForUrl(url: String): HandoffDropRule? {
        val violation = SharedMediaUrlPolicy.checkMediaUrl(url) ?: return null
        return when (violation) {
            UrlViolation.TOO_LONG -> HandoffDropRule.URL_TOO_LONG
            UrlViolation.LOCAL_HOST -> HandoffDropRule.URL_LOCAL
            else -> {
                val scheme = schemePattern.find(url)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
                if (scheme != null && scheme != "http" && scheme != "https") {
                    HandoffDropRule.URL_NON_HTTP
                } else {
                    HandoffDropRule.URL_INVALID
                }
            }
        }
    }

    fun classify(
        link: ExtractorLink,
        capabilities: ProviderCapabilityLookup,
    ): PortabilityDecision =
        if (refusalRule(link) == null) PortabilityDecision.Sendable else PortabilityDecision.Unsupported
}
