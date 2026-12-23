package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.net.URI
import java.net.URISyntaxException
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

        if (host.contains(':')) {
            val bytes = parseIpv6(host) ?: return false
            return !isLoopbackIpv6(bytes)
        }

        val ipv4 = parseIpv4(host)
        if (ipv4 != null) return !isLoopbackIpv4(ipv4)
        // Numeric-looking hosts must parse as a literal IPv4 address; otherwise fail closed
        // without DNS resolution (e.g. legacy shorthand or malformed numeric literals).
        if (host.all { it in '0'..'9' || it == '.' }) return false
        return true
    }

    private fun parseIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            bytes[index] = value.toByte()
        }
        return bytes
    }

    private fun isLoopbackIpv4(bytes: ByteArray): Boolean =
        (bytes[0].toInt() and 0xff) == 127

    private fun parseIpv6(host: String): ByteArray? {
        if (host.isEmpty() || host.contains('%')) return null
        val doubleColon = host.indexOf("::")
        if (doubleColon >= 0 && host.indexOf("::", doubleColon + 1) >= 0) return null
        val hasCompression = doubleColon >= 0

        val leftTokens: List<String>
        val rightTokens: List<String>
        if (hasCompression) {
            val left = host.substring(0, doubleColon)
            val right = host.substring(doubleColon + 2)
            leftTokens = if (left.isEmpty()) emptyList() else left.split(':')
            rightTokens = if (right.isEmpty()) emptyList() else right.split(':')
            if (leftTokens.any { it.isEmpty() } || rightTokens.any { it.isEmpty() }) return null
        } else {
            if (host.startsWith(':') || host.endsWith(':')) return null
            val tokens = host.split(':')
            if (tokens.any { it.isEmpty() }) return null
            leftTokens = tokens
            rightTokens = emptyList()
        }

        val leftGroups = parseIpv6Groups(leftTokens, allowIpv4Tail = rightTokens.isEmpty()) ?: return null
        val rightGroups = parseIpv6Groups(rightTokens, allowIpv4Tail = true) ?: return null
        val groups: List<Int> = if (hasCompression) {
            val total = leftGroups.size + rightGroups.size
            if (total > 7) return null
            leftGroups + List(8 - total) { 0 } + rightGroups
        } else {
            if (leftGroups.size != 8) return null
            leftGroups
        }

        val bytes = ByteArray(16)
        for (index in 0 until 8) {
            val group = groups[index]
            bytes[index * 2] = ((group ushr 8) and 0xff).toByte()
            bytes[index * 2 + 1] = (group and 0xff).toByte()
        }
        return bytes
    }

    private fun parseIpv6Groups(tokens: List<String>, allowIpv4Tail: Boolean): List<Int>? {
        val groups = ArrayList<Int>()
        for ((index, token) in tokens.withIndex()) {
            if (token.contains('.')) {
                if (!allowIpv4Tail || index != tokens.lastIndex) return null
                val ipv4 = parseIpv4(token) ?: return null
                groups += ((ipv4[0].toInt() and 0xff) shl 8) or (ipv4[1].toInt() and 0xff)
                groups += ((ipv4[2].toInt() and 0xff) shl 8) or (ipv4[3].toInt() and 0xff)
            } else {
                if (token.length !in 1..4 || token.any { !it.isHexDigit() }) return null
                groups += token.toInt(16)
            }
        }
        return groups
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun isLoopbackIpv6(bytes: ByteArray): Boolean {
        // :: and ::1
        if (bytes.sliceArray(0 until 15).all { it == 0.toByte() } &&
            (bytes[15] == 0.toByte() || bytes[15] == 1.toByte())
        ) {
            return true
        }
        // IPv4-mapped ::ffff:a.b.c.d (including hex and expanded forms).
        if (bytes.sliceArray(0 until 10).all { it == 0.toByte() } &&
            bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte() &&
            isLoopbackIpv4(bytes.sliceArray(12 until 16))
        ) {
            return true
        }
        // Deprecated IPv4-compatible ::a.b.c.d; fail closed for loopback 127/8.
        if (bytes.sliceArray(0 until 12).all { it == 0.toByte() } &&
            isLoopbackIpv4(bytes.sliceArray(12 until 16))
        ) {
            return true
        }
        return false
    }
}
