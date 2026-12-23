package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.lanlink.wire.SharedMediaUrlPolicy
import java.util.Collections
import java.util.Locale

enum class PhoneHeaderRejectionReason {
    RequiresPhone,
}

sealed interface PhoneHeaderResult {
    data class Prepared(
        val headers: Map<String, String>,
        val referer: String?,
    ) : PhoneHeaderResult {
        override fun toString(): String =
            "PhoneHeaderResult.Prepared(headerCount=${headers.size}, hasReferer=${referer != null})"
    }

    data class Rejected(
        val reason: PhoneHeaderRejectionReason,
    ) : PhoneHeaderResult {
        override fun toString(): String = "PhoneHeaderResult.Rejected(reason=$reason)"
    }
}

/**
 * Phone-side header policy for one sendable link. Credential headers reject the affected link
 * instead of being stripped; the caller drops it. No CookieManager or WebView lookup is used.
 */
object PhoneRequestHeaders {
    private const val MAX_HEADERS = 64
    private const val MAX_HEADER_NAME_ASCII = 32
    private const val MAX_HEADER_VALUE_ASCII = 4096
    private const val USER_AGENT_HEADER = "User-Agent"
    private const val HEADER_NAME_TOKENS = "!#$%&'*+-.^_`|~"

    private val credentialHeaderNames = setOf(
        "cookie",
        "set-cookie",
        "setcookie",
        "authorization",
        "proxy-authorization",
        "proxyauthorization",
    )

    fun prepare(
        headers: Map<String, String>,
        referer: String? = null,
        defaultUserAgent: String = USER_AGENT,
    ): PhoneHeaderResult {
        if (headers.size > MAX_HEADERS) return rejected()

        val seenNames = HashSet<String>(headers.size)
        var hasUserAgent = false
        for ((name, value) in headers) {
            val normalizedName = name.lowercase(Locale.ROOT)
            if (!seenNames.add(normalizedName)) return rejected()
            if (normalizedName in credentialHeaderNames) return rejected()
            if (!isHeaderNameToken(name)) return rejected()
            if (!isAsciiControlFree(value) || value.length > MAX_HEADER_VALUE_ASCII) {
                return rejected()
            }
            if (normalizedName == "user-agent") hasUserAgent = true
        }

        val preparedReferer = referer?.takeUnless { it.isEmpty() }
        if (preparedReferer != null && !SharedMediaUrlPolicy.isValidReferer(preparedReferer)) {
            return rejected()
        }
        if (SharedMediaUrlPolicy.checkHeaderUrls(headers) != null) {
            return rejected()
        }

        val prepared = LinkedHashMap<String, String>(headers.size + 1)
        prepared.putAll(headers)
        if (!hasUserAgent) {
            if (headers.size >= MAX_HEADERS ||
                !isAsciiControlFree(defaultUserAgent) ||
                defaultUserAgent.length > MAX_HEADER_VALUE_ASCII
            ) {
                return rejected()
            }
            prepared[USER_AGENT_HEADER] = defaultUserAgent
        }

        return PhoneHeaderResult.Prepared(
            headers = Collections.unmodifiableMap(prepared),
            referer = preparedReferer,
        )
    }

    private fun rejected(): PhoneHeaderResult.Rejected =
        PhoneHeaderResult.Rejected(PhoneHeaderRejectionReason.RequiresPhone)

    private fun isHeaderNameToken(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_HEADER_NAME_ASCII) return false
        return name.all { ch ->
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in HEADER_NAME_TOKENS
        }
    }

    private fun isAsciiControlFree(value: String): Boolean =
        value.all { it in ' '..'~' }
}
