package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.net.URI
import java.net.URISyntaxException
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

class PortabilityResult internal constructor(
    val links: List<ExtractorLink>,
    val counts: PortabilityCounts,
) {
    val sendableCount: Int get() = counts.sendable
    val requiresPhoneCount: Int get() = counts.requiresPhone
    val unsupportedCount: Int get() = counts.unsupported
    val totalCount: Int get() = counts.total

    /** Counts only: never include links, URLs, headers or credential values. */
    override fun toString(): String = "PortabilityResult($counts)"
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
        return PortabilityDecision.Sendable
    }

    fun evaluate(
        links: Iterable<ExtractorLink>,
        capabilities: ProviderCapabilityLookup,
    ): PortabilityResult {
        val kept = ArrayList<ExtractorLink>()
        var sendable = 0
        var requiresPhone = 0
        var unsupported = 0
        for (link in links) {
            when (classify(link, capabilities)) {
                PortabilityDecision.Sendable -> {
                    kept += link
                    sendable += 1
                }
                PortabilityDecision.RequiresPhone -> requiresPhone += 1
                PortabilityDecision.Unsupported -> unsupported += 1
            }
        }
        return PortabilityResult(
            links = kept,
            counts = PortabilityCounts(sendable, requiresPhone, unsupported),
        )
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

    private fun isSendableUrl(url: String): Boolean {
        if (url.isBlank()) return false
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false

        val rawHost = uri.host ?: return false
        val host = rawHost
            .removePrefix("[")
            .removeSuffix("]")
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (host.isEmpty()) return false
        if (host == "localhost" || host.endsWith(".localhost")) return false
        if (host == "::1" || host == "0:0:0:0:0:0:0:1") return false
        if (isIpv4Loopback(host)) return false
        return true
    }

    private fun isIpv4Loopback(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        if (parts.any { part -> part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' } }) {
            return false
        }
        return parts[0].toIntOrNull() == 127
    }
}
