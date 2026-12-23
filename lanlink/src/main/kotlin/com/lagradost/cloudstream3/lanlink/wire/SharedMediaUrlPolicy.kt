package com.lagradost.cloudstream3.lanlink.wire

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/** Why a URL, referer or header value failed [SharedMediaUrlPolicy]. Carries no input values. */
enum class UrlViolation {
    BLANK,
    TOO_LONG,
    DISALLOWED_CHARACTERS,
    INVALID_URL,
    UNSUPPORTED_SCHEME,
    INVALID_PORT,
    LOCAL_HOST,
    USERINFO,
}

/**
 * The single URL syntax/authority policy for every URL-bearing wire value (link, audio, subtitle,
 * poster and header URLs), `referer` fields and `Referer`/`Origin` header entries. Used by the TV
 * ([HandoffValidation]) and by the phone portability check so both apply identical rules.
 * Pure: no I/O, no DNS, never echoes input values.
 */
object SharedMediaUrlPolicy {
    const val MAX_URL_UTF8_BYTES = 8192

    private val authorityHeaderNames = setOf("referer", "origin")

    private class Reject(val violation: UrlViolation) : RuntimeException(null, null, false, false)

    /** Fetchable media URL: http(s) only, no userinfo, valid authority, not loopback/local. */
    fun checkMediaUrl(value: String): UrlViolation? = try {
        validateMediaUrl(value)
        null
    } catch (e: Reject) {
        e.violation
    }

    fun isValidMediaUrl(value: String): Boolean = checkMediaUrl(value) == null

    /**
     * Referer/Origin value. Metadata only: empty, non-http (`android-app://`, `file:`) and loopback
     * values are fine, but credentials, ambiguous authority syntax and controls are not.
     */
    fun checkReferer(value: String): UrlViolation? = try {
        validateReferer(value)
        null
    } catch (e: Reject) {
        e.violation
    }

    fun isValidReferer(value: String): Boolean = checkReferer(value) == null

    /** Applies [checkReferer] to every `Referer`/`Origin` entry (case-insensitive name). */
    fun checkHeaderUrls(headers: Map<String, String>): UrlViolation? {
        for ((name, value) in headers) {
            if (name.trim().lowercase(Locale.ROOT) in authorityHeaderNames) {
                checkReferer(value)?.let { return it }
            }
        }
        return null
    }

    fun containsForbiddenText(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (isForbiddenTextCodePoint(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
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

    private fun containsForbiddenUrlChar(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (isForbiddenTextCodePoint(codePoint) ||
                Character.isWhitespace(codePoint) ||
                Character.isSpaceChar(codePoint)
            ) {
                return true
            }
            index += Character.charCount(codePoint)
        }
        return false
    }

    private fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    private fun validateMediaUrl(value: String) {
        if (value.isBlank()) throw Reject(UrlViolation.BLANK)
        if (utf8Size(value) > MAX_URL_UTF8_BYTES) throw Reject(UrlViolation.TOO_LONG)
        if (containsForbiddenUrlChar(value) || value.indexOf('\\') >= 0) {
            throw Reject(UrlViolation.DISALLOWED_CHARACTERS)
        }
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") throw Reject(UrlViolation.UNSUPPORTED_SCHEME)
        val authority = uri.rawAuthority
        if (authority.isNullOrEmpty()) throw Reject(UrlViolation.INVALID_URL)
        if (uri.rawUserInfo != null || authority.indexOf('@') >= 0) {
            throw Reject(UrlViolation.USERINFO)
        }
        val (host, port) = splitAuthority(authority)
        if (port != null) {
            val portNumber = port.toIntOrNull()
            if (portNumber == null || portNumber !in 1..65535) throw Reject(UrlViolation.INVALID_PORT)
        }
        validateHost(host)
    }

    private fun validateReferer(value: String) {
        if (value.isEmpty()) return
        if (value.isBlank()) throw Reject(UrlViolation.BLANK)
        if (utf8Size(value) > MAX_URL_UTF8_BYTES) throw Reject(UrlViolation.TOO_LONG)
        if (containsForbiddenText(value) || value.indexOf('\\') >= 0 ||
            Character.isWhitespace(value.first()) || Character.isWhitespace(value.last())
        ) {
            throw Reject(UrlViolation.DISALLOWED_CHARACTERS)
        }
        var rest = value
        var scheme: String? = null
        val colon = value.indexOf(':')
        if (colon > 0 && isSchemeToken(value, colon)) {
            scheme = value.substring(0, colon).lowercase(Locale.ROOT)
            rest = value.substring(colon + 1)
        }
        val special = scheme == "http" || scheme == "https"
        if (rest.startsWith("//")) {
            val end = rest.indexOfAny(charArrayOf('/', '?', '#'), 2).let { if (it < 0) rest.length else it }
            val authority = rest.substring(2, end)
            if (authority.indexOf('@') >= 0) throw Reject(UrlViolation.USERINFO)
            if (authority.any { Character.isWhitespace(it) || Character.isSpaceChar(it) } ||
                authority.indexOf('%') >= 0
            ) {
                throw Reject(UrlViolation.DISALLOWED_CHARACTERS)
            }
            if (special && authority.isEmpty()) throw Reject(UrlViolation.INVALID_URL)
        } else if (special) {
            // http(s) needs an explicit "//" authority; "https:user@host" style is ambiguous.
            throw Reject(UrlViolation.INVALID_URL)
        } else {
            // No authority: whatever precedes the first '/', '?' or '#' must not look like userinfo.
            val end = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
            if (rest.substring(0, end).indexOf('@') >= 0) throw Reject(UrlViolation.USERINFO)
        }
    }

    private fun isSchemeToken(value: String, colon: Int): Boolean {
        if (value[0] !in 'A'..'Z' && value[0] !in 'a'..'z') return false
        for (index in 1 until colon) {
            val ch = value[index]
            val ok = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'
            if (!ok) return false
        }
        return true
    }

    private fun splitAuthority(rawAuthority: String): Pair<String, String?> {
        if (rawAuthority.startsWith("[")) {
            val close = rawAuthority.indexOf(']')
            if (close <= 1) throw Reject(UrlViolation.INVALID_URL)
            val host = rawAuthority.substring(1, close)
            val rest = rawAuthority.substring(close + 1)
            if (rest.isEmpty()) return host to null
            if (!rest.startsWith(":") || rest.length == 1) {
                throw Reject(UrlViolation.INVALID_URL)
            }
            val port = rest.substring(1)
            if (!port.all { it in '0'..'9' }) {
                throw Reject(UrlViolation.INVALID_PORT)
            }
            return host to port
        }
        val colon = rawAuthority.indexOf(':')
        if (colon < 0) return rawAuthority to null
        if (rawAuthority.indexOf(':', colon + 1) >= 0) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val host = rawAuthority.substring(0, colon)
        val port = rawAuthority.substring(colon + 1)
        if (host.isEmpty() || port.isEmpty() || !port.all { it in '0'..'9' }) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        return host to port
    }

    private fun validateHost(rawHost: String) {
        if (rawHost.isEmpty() || rawHost.contains('%') || rawHost.contains('[') || rawHost.contains(']')) {
            throw Reject(UrlViolation.INVALID_URL)
        }
        val lower = rawHost.lowercase(Locale.ROOT)
        if (lower.contains(':')) {
            validateIpv6(lower)
            return
        }
        val host = lower.trimEnd('.')
        if (host.isEmpty()) throw Reject(UrlViolation.INVALID_URL)
        if (host == "localhost" || host.endsWith(".localhost")) {
            throw Reject(UrlViolation.LOCAL_HOST)
        }
        val parts = host.split('.')
        if (parts.isNotEmpty() && parts.all { isNumericPart(it) }) {
            if (parts.size !in 1..4) {
                throw Reject(UrlViolation.INVALID_URL)
            }
            val ipv4 = parseNumericIpv4(parts)
            if (isBlockedIpv4FirstOctet(((ipv4 ushr 24) and 0xFFL).toInt())) {
                throw Reject(UrlViolation.LOCAL_HOST)
            }
            return
        }
        if (!isValidAsciiHostname(host)) {
            throw Reject(UrlViolation.INVALID_URL)
        }
    }

    private fun isNumericPart(part: String): Boolean {
        if (part.isEmpty()) return false
        if (part.startsWith("0x")) {
            return part.length > 2 && part.substring(2).all {
                it in '0'..'9' || it in 'a'..'f'
            }
        }
        return part.all { it in '0'..'9' }
    }

    private fun parseNumericIpv4(parts: List<String>): Long {
        val values = LongArray(parts.size)
        for (index in parts.indices) {
            val part = parts[index]
            val radix: Int
            val digits: String
            when {
                part.startsWith("0x") -> {
                    radix = 16
                    digits = part.substring(2)
                    if (digits.isEmpty()) {
                        throw Reject(UrlViolation.INVALID_URL)
                    }
                }
                part.length > 1 && part.startsWith("0") -> {
                    radix = 8
                    digits = part
                }
                else -> {
                    radix = 10
                    digits = part
                }
            }
            val parsed = try {
                java.lang.Long.parseLong(digits, radix)
            } catch (_: NumberFormatException) {
                throw Reject(UrlViolation.INVALID_URL)
            }
            if (parsed < 0L) throw Reject(UrlViolation.INVALID_URL)
            values[index] = parsed
        }
        return when (values.size) {
            1 -> {
                if (values[0] > 0xFFFFFFFFL) throw Reject(UrlViolation.INVALID_URL)
                values[0]
            }
            2 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFFFFFL) {
                    throw Reject(UrlViolation.INVALID_URL)
                }
                (values[0] shl 24) or values[1]
            }
            3 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFL || values[2] > 0xFFFFL) {
                    throw Reject(UrlViolation.INVALID_URL)
                }
                (values[0] shl 24) or (values[1] shl 16) or values[2]
            }
            4 -> {
                if (values.any { it > 0xFFL }) {
                    throw Reject(UrlViolation.INVALID_URL)
                }
                (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
            }
            else -> throw Reject(UrlViolation.INVALID_URL)
        }
    }

    private fun isValidAsciiHostname(host: String): Boolean {
        if (host.length > 253) return false
        val labels = host.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 }) return false
        for (label in labels) {
            if (label.first() == '-' || label.last() == '-') return false
            for (ch in label) {
                val allowed = ch in 'a'..'z' || ch in '0'..'9' || ch == '-'
                if (!allowed) return false
            }
        }
        return true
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
