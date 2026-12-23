package com.lagradost.cloudstream3.lanlink.wire

import java.util.Locale

/** Why a URL or header value failed [SharedMediaUrlPolicy]. Carries no input values. */
enum class UrlViolation {
    BLANK,
    TOO_LONG,
    DISALLOWED_CHARACTERS,
    INVALID_URL,
    INVALID_PORT,
    LOCAL_HOST,
}

/**
 * The single URL policy for every URL-bearing wire value: link/audio/subtitle/poster/header URLs,
 * `referer` fields and `Referer`/`Origin` header entries. One full-match allowlist, no trimming or
 * normalisation before matching, no special-case denylist: anything the pattern does not describe
 * (userinfo, backslashes, controls, Unicode spaces, malformed ports/brackets, non-http(s)) is
 * rejected by construction. Used by the TV ([HandoffValidation]) and the phone portability check.
 * Pure: no I/O, no DNS, never echoes input values.
 */
object SharedMediaUrlPolicy {
    const val MAX_URL_UTF8_BYTES = 8192
    private const val MAX_HOST_CHARS = 253

    private const val HOST =
        """[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?\.?|\[[0-9A-Fa-f:.]+\]"""

    // Tail excludes controls, DEL/C1/NBSP, Unicode spaces/format characters and backslash.
    private const val TAIL_CHAR =
        """[^\u0000-\u0020\u007f-\u00a0\u1680\u2000-\u200f\u2028-\u202f\u205f-\u2064\u3000\ufeff\\]"""

    private val URL_PATTERN = Regex(
        """[Hh][Tt][Tt][Pp][Ss]?://($HOST)(?::([0-9]{1,5}))?(?:[/?#]$TAIL_CHAR*)?""",
    )
    private val NUMERIC_LAST_LABEL = Regex("""[0-9]+|0x[0-9a-f]*""")
    private val DOTTED_QUAD_PART = Regex("""0|[1-9][0-9]{0,2}""")
    private val authorityHeaderNames = setOf("referer", "origin")

    private class Reject(val violation: UrlViolation) : RuntimeException(null, null, false, false)

    /** Fetchable or metadata URL. Same rules everywhere. */
    fun checkUrl(value: String): UrlViolation? = guard { validateUrl(value) }

    fun checkMediaUrl(value: String): UrlViolation? = checkUrl(value)

    fun isValidMediaUrl(value: String): Boolean = checkUrl(value) == null

    /**
     * Optional `referer` field. Empty means "absent" and is skipped here; any other value is
     * materialised as a header, so it must be ASCII and a valid URL.
     */
    fun checkReferer(value: String): UrlViolation? {
        if (value.isEmpty()) return null
        return guard {
            requireAsciiHeaderValue(value)
            validateUrl(value)
        }
    }

    fun isValidReferer(value: String): Boolean = checkReferer(value) == null

    /**
     * Every header value must be printable ASCII; `Referer`/`Origin` entries (case-insensitive
     * name) must also be valid URLs. The literal `null` is the only non-URL value, and only for
     * `Origin`.
     */
    fun checkHeaders(headers: Map<String, String>): UrlViolation? {
        for ((name, value) in headers) {
            val violation = guard {
                requireAsciiHeaderValue(value)
                when (name.trim().lowercase(Locale.ROOT)) {
                    "origin" -> if (value != "null") validateUrl(value)
                    "referer" -> validateUrl(value)
                }
            }
            if (violation != null) return violation
        }
        return null
    }

    fun isAsciiHeaderValue(value: String): Boolean = value.all { it in ' '..'~' }

    fun containsForbiddenText(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (isForbiddenTextCodePoint(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
    }

    private inline fun guard(block: () -> Unit): UrlViolation? = try {
        block()
        null
    } catch (e: Reject) {
        e.violation
    }

    private fun isForbiddenTextCodePoint(codePoint: Int): Boolean {
        if (Character.isISOControl(codePoint)) return true
        val type = Character.getType(codePoint)
        return type == Character.CONTROL.toInt() ||
            type == Character.FORMAT.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt() ||
            type == Character.SURROGATE.toInt()
    }

    private fun requireAsciiHeaderValue(value: String) {
        if (!isAsciiHeaderValue(value)) throw Reject(UrlViolation.DISALLOWED_CHARACTERS)
    }

    private fun validateUrl(value: String) {
        if (value.isEmpty()) throw Reject(UrlViolation.BLANK)
        // Bound length before matching; no trimming or normalisation of any kind.
        if (value.length > MAX_URL_UTF8_BYTES ||
            value.toByteArray(Charsets.UTF_8).size > MAX_URL_UTF8_BYTES
        ) {
            throw Reject(UrlViolation.TOO_LONG)
        }
        val match = URL_PATTERN.matchEntire(value) ?: throw Reject(UrlViolation.INVALID_URL)
        val port = match.groupValues[2]
        if (port.isNotEmpty() && port.toInt() !in 1..65535) throw Reject(UrlViolation.INVALID_PORT)
        validateHost(match.groupValues[1])
    }

    /** Applies the loopback/mapped checks to the captured host only. */
    private fun validateHost(captured: String) {
        if (captured.startsWith("[")) {
            validateIpv6(captured.substring(1, captured.length - 1).lowercase(Locale.ROOT))
            return
        }
        val host = captured.trimEnd('.').lowercase(Locale.ROOT)
        if (host.isEmpty() || host.length > MAX_HOST_CHARS) throw Reject(UrlViolation.INVALID_URL)
        if (host == "localhost" || host.endsWith(".localhost")) throw Reject(UrlViolation.LOCAL_HOST)
        val parts = host.split('.')
        if (NUMERIC_LAST_LABEL.matches(parts.last())) {
            // Numeric hosts must be canonical dotted quads: no octal/hex/shorthand/integer forms.
            if (parts.size != 4) throw Reject(UrlViolation.INVALID_URL)
            var first = -1
            for ((index, part) in parts.withIndex()) {
                if (!DOTTED_QUAD_PART.matches(part)) throw Reject(UrlViolation.INVALID_URL)
                val octet = part.toInt()
                if (octet > 255) throw Reject(UrlViolation.INVALID_URL)
                if (index == 0) first = octet
            }
            if (isBlockedIpv4FirstOctet(first)) throw Reject(UrlViolation.LOCAL_HOST)
        }
    }

    private fun validateIpv6(raw: String) {
        val rawBytes = parseIpv6(raw)
        val bytes = IntArray(rawBytes.size) { rawBytes[it].toInt() and 0xFF }
        var allZero = true
        for (byte in bytes) {
            if (byte != 0) {
                allZero = false
                break
            }
        }
        if (allZero) throw Reject(UrlViolation.LOCAL_HOST)
        var loopback = bytes[15] == 1
        if (loopback) {
            for (index in 0 until 15) {
                if (bytes[index] != 0) {
                    loopback = false
                    break
                }
            }
        }
        if (loopback) throw Reject(UrlViolation.LOCAL_HOST)

        val ipv4Mapped = (0 until 10).all { bytes[it] == 0 } &&
            bytes[10] == 0xFF && bytes[11] == 0xFF
        if (ipv4Mapped && isBlockedIpv4FirstOctet(bytes[12])) {
            throw Reject(UrlViolation.LOCAL_HOST)
        }
        val ipv4Compatible = (0 until 12).all { bytes[it] == 0 }
        if (ipv4Compatible && isBlockedIpv4FirstOctet(bytes[12])) {
            throw Reject(UrlViolation.LOCAL_HOST)
        }
        val ipv4Translated = (0 until 8).all { bytes[it] == 0 } &&
            bytes[8] == 0xFF && bytes[9] == 0xFF &&
            bytes[10] == 0 && bytes[11] == 0
        if (ipv4Translated && isBlockedIpv4FirstOctet(bytes[12])) {
            throw Reject(UrlViolation.LOCAL_HOST)
        }
    }

    private fun isBlockedIpv4FirstOctet(firstOctet: Int): Boolean =
        firstOctet == 127 || firstOctet == 0

    private fun parseIpv6(raw: String): ByteArray {
        if (raw.isEmpty() || raw.contains('%')) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val doubleColon = raw.indexOf("::")
        if (doubleColon >= 0 && raw.indexOf("::", doubleColon + 2) >= 0) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val hasCompression = doubleColon >= 0
        val head = if (hasCompression) raw.substring(0, doubleColon) else raw
        val tail = if (hasCompression) raw.substring(doubleColon + 2) else ""
        val headTokens = if (head.isEmpty()) emptyList() else head.split(':')
        val tailTokens = if (tail.isEmpty()) emptyList() else tail.split(':')
        if (headTokens.any { it.isEmpty() } || tailTokens.any { it.isEmpty() }) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val tokens = headTokens + tailTokens
        if (!hasCompression && tokens.isEmpty()) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val groups = ArrayList<Int>(8)
        var headGroupCount = 0
        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.contains('.')) {
                if (index != tokens.lastIndex || (hasCompression && tailTokens.isEmpty())) {
                    throw Reject(UrlViolation.INVALID_URL)
                }
                val ipv4 = parseEmbeddedIpv4(token)
                groups.add((ipv4 ushr 16) and 0xFFFF)
                groups.add(ipv4 and 0xFFFF)
            } else {
                if (token.length !in 1..4 || !token.all { it in '0'..'9' || it in 'a'..'f' }) {
                    throw Reject(UrlViolation.INVALID_URL)
                }
                groups.add(token.toInt(16))
            }
            if (index == headTokens.lastIndex) {
                headGroupCount = groups.size
            }
        }
        val expanded = if (hasCompression) {
            if (groups.size >= 8) throw Reject(UrlViolation.INVALID_URL)
            val missing = 8 - groups.size
            val result = ArrayList<Int>(8)
            result.addAll(groups.subList(0, headGroupCount))
            repeat(missing) { result.add(0) }
            result.addAll(groups.subList(headGroupCount, groups.size))
            result
        } else {
            if (groups.size != 8) throw Reject(UrlViolation.INVALID_URL)
            groups
        }
        val bytes = ByteArray(16)
        for (index in 0 until 8) {
            val value = expanded[index]
            bytes[index * 2] = ((value ushr 8) and 0xFF).toByte()
            bytes[index * 2 + 1] = (value and 0xFF).toByte()
        }
        return bytes
    }

    private fun parseEmbeddedIpv4(token: String): Int {
        val parts = token.split('.')
        if (parts.size != 4) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        var result = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) {
                throw Reject(UrlViolation.INVALID_URL)
            }
            val value = part.toIntOrNull()
            if (value == null || value !in 0..255) {
                throw Reject(UrlViolation.INVALID_URL)
            }
            result = (result shl 8) or value
        }
        return result
    }
}
