package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.lanlink.wire.HandoffLimits
import com.lagradost.cloudstream3.lanlink.wire.HandoffValidation
import com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy
import java.util.Collections
import java.util.Locale

/**
 * Phone-side header sanitation + effective referer. Headers are forwarded as upstream requests
 * would use them (including Cookie/Authorization over the paired encrypted session); only an
 * individually illegal header (bad name/value, CR/LF/control/non-ASCII, too long, invalid
 * Referer/Origin) is dropped. No CookieManager, WebView or account lookup is used.
 */
object PhoneRequestHeaders {
    private const val MAX_HEADERS = HandoffLimits.MAX_HEADERS
    private const val MAX_HEADER_NAME_ASCII = HandoffLimits.MAX_HEADER_NAME_UTF8_BYTES
    private const val MAX_HEADER_VALUE_ASCII = HandoffLimits.MAX_HEADER_VALUE_UTF8_BYTES
    private const val USER_AGENT_HEADER = "User-Agent"

    data class Prepared(
        val headers: Map<String, String>,
        val referer: String?,
        val droppedHeaders: Int = 0,
    ) {
        override fun toString(): String =
            "PhoneHeadersPrepared(headerCount=${headers.size}, hasReferer=${referer != null}, droppedHeaders=$droppedHeaders)"
    }

    private data class Entry(val name: String, val value: String)

    /**
     * Resolve effective headers for one direct link. A valid Referer header wins the link's
     * referer field; without one, a valid field is used. The effective value is carried once in
     * [Prepared.referer] (Referer headers are not duplicated in [Prepared.headers]).
     */
    fun prepare(
        headers: Map<String, String>,
        referer: String? = null,
        defaultUserAgent: String = USER_AGENT,
    ): Prepared = sanitize(headers, referer, defaultUserAgent, extractReferer = true)

    /** Audio/subtitle headers have no referer field, so a valid Referer header stays in headers. */
    fun prepareSubresource(
        headers: Map<String, String>,
        defaultUserAgent: String = USER_AGENT,
    ): Prepared = sanitize(headers, null, defaultUserAgent, extractReferer = false)

    private fun sanitize(
        headers: Map<String, String>,
        referer: String?,
        defaultUserAgent: String,
        extractReferer: Boolean,
    ): Prepared {
        var dropped = 0
        val ordered = LinkedHashMap<String, Entry>()
        for ((rawName, rawValue) in headers) {
            val normalized = rawName.lowercase(Locale.ROOT)
            if (!isHeaderNameToken(rawName) || !isValidHeaderValue(rawValue)) {
                dropped += 1
                continue
            }
            when (normalized) {
                "referer" -> {
                    if (rawValue.isBlank() || !SharedMediaUrlPolicy.isValidReferer(rawValue)) {
                        dropped += 1
                        continue
                    }
                    ordered[normalized] = Entry(rawName, rawValue)
                }
                "origin" -> {
                    if (rawValue.isBlank() ||
                        SharedMediaUrlPolicy.checkHeaders(mapOf(rawName to rawValue)) != null
                    ) {
                        dropped += 1
                        continue
                    }
                    ordered[normalized] = Entry(rawName, rawValue)
                }
                else -> ordered[normalized] = Entry(rawName, rawValue)
            }
        }

        val headerReferer = if (extractReferer) {
            ordered.remove("referer")?.value
        } else {
            null
        }
        val fieldReferer = referer?.takeIf {
            it.isNotEmpty() && SharedMediaUrlPolicy.isValidReferer(it)
        }
        val effectiveReferer = headerReferer ?: fieldReferer

        if (!ordered.containsKey("user-agent")) {
            if (isHeaderNameToken(USER_AGENT_HEADER) && isValidHeaderValue(defaultUserAgent)) {
                // Upstream CS3IPlayer's default User-Agent when the link has none.
                ordered["user-agent"] = Entry(USER_AGENT_HEADER, defaultUserAgent)
            } else {
                dropped += 1
            }
        }

        val entries = ordered.entries.toList()
        val kept = if (entries.size <= MAX_HEADERS) {
            entries
        } else {
            val uaIndex = entries.indexOfFirst { it.key == "user-agent" }
            if (uaIndex >= MAX_HEADERS) {
                entries.take(MAX_HEADERS - 1) + entries[uaIndex]
            } else {
                entries.take(MAX_HEADERS)
            }
        }
        dropped += entries.size - kept.size
        val prepared = LinkedHashMap<String, String>(kept.size)
        for ((_, entry) in kept) prepared[entry.name] = entry.value
        return Prepared(
            headers = Collections.unmodifiableMap(prepared),
            referer = effectiveReferer?.takeIf { it.isNotBlank() },
            droppedHeaders = dropped,
        )
    }

    private fun isValidHeaderValue(value: String): Boolean =
        value.length <= MAX_HEADER_VALUE_ASCII &&
            SharedMediaUrlPolicy.isAsciiHeaderValue(value) &&
            HandoffValidation.utf8Size(value) <= MAX_HEADER_VALUE_ASCII

    private fun isHeaderNameToken(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_HEADER_NAME_ASCII) return false
        return name.all { ch ->
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "!#\$%&'*+-.^_`|~"
        }
    }
}
