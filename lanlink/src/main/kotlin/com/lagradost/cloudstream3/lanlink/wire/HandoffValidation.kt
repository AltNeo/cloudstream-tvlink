package com.lagradost.cloudstream3.lanlink.wire

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/** P1.2 wire bounds and validation policy. No protocol or crypto behavior lives here. */
object HandoffLimits {
    const val MAX_LINKS = 64
    const val MAX_SUBS = 64
    const val MAX_AUDIO = 16
    const val MAX_HEADERS = 64
    const val MAX_SIBLINGS = 64
    const val MAX_HEADER_NAME_UTF8_BYTES = 32
    const val MAX_HEADER_VALUE_UTF8_BYTES = 4096
    const val MAX_URL_UTF8_BYTES = 8192
    const val MAX_NAME_UTF8_BYTES = 256
    const val MAX_ID_UTF8_BYTES = 128
    const val MAX_PEER_ID_UTF8_BYTES = 256
    const val MAX_REASON_DETAIL_UTF8_BYTES = 64
    const val MAX_HANDOFF_BODY_UTF8_BYTES = 60_000
    const val MAX_ENVELOPE_PLAINTEXT_UTF8_BYTES = 65_519
}

/**
 * Fail-closed validation for handoff wire DTOs and envelopes. All errors name
 * only fields and bounds; input values and causes are never included.
 */
object HandoffValidation {
    private val CREDENTIAL_HEADER_NAMES = setOf(
        "cookie",
        "set-cookie",
        "authorization",
        "proxy-authorization",
    )

    fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    fun validateHandoff(value: Handoff) {
        validateOpaqueId("Handoff.id", value.id)
        if (value.leaseGen < 0) {
            throw WireFormatException("Handoff.leaseGen must be non-negative")
        }
        val startPositionMs = value.startPositionMs
        if (startPositionMs != null && startPositionMs < 0) {
            throw WireFormatException("Handoff.startPositionMs must be non-negative")
        }
        validateProfile(value.profile)
        validateHeader(value.header)
        validateEpisode("Handoff.episode", value.episode)
        value.siblings?.let { siblings ->
            if (siblings.size > HandoffLimits.MAX_SIBLINGS) {
                throw WireFormatException("Handoff.siblings exceeds 64 entries")
            }
            siblings.forEachIndexed { index, episode ->
                validateEpisode("Handoff.siblings[$index]", episode)
            }
        }
        if (value.links.size > HandoffLimits.MAX_LINKS) {
            throw WireFormatException("Handoff.links exceeds 64 entries")
        }
        value.links.forEachIndexed { index, link ->
            validateLink("Handoff.links[$index]", link)
        }
        if (value.subs.size > HandoffLimits.MAX_SUBS) {
            throw WireFormatException("Handoff.subs exceeds 64 entries")
        }
        value.subs.forEachIndexed { index, sub ->
            validateSub("Handoff.subs[$index]", sub)
        }
        val preferredLink = value.preferredLink
        if (preferredLink != null && preferredLink !in value.links.indices) {
            throw WireFormatException("Handoff.preferredLink must index a link")
        }
    }

    fun validateStatus(value: HandoffStatus) {
        validateOpaqueId("HandoffStatus.id", value.id)
        if (value.state == HandoffState.REJECTED) {
            if (value.reason == null) {
                throw WireFormatException("HandoffStatus.reason is required when rejected")
            }
        } else if (value.reason != null) {
            throw WireFormatException("HandoffStatus.reason must be absent unless rejected")
        }
        value.reasonDetail?.let { detail ->
            if (value.state != HandoffState.REJECTED || value.reason != HandoffReason.profile_mismatch) {
                throw WireFormatException(
                    "HandoffStatus.reasonDetail is allowed only for rejected profile_mismatch",
                )
            }
            if (detail.isBlank()) {
                throw WireFormatException("HandoffStatus.reasonDetail must not be blank")
            }
            if (utf8Size(detail) > HandoffLimits.MAX_REASON_DETAIL_UTF8_BYTES) {
                throw WireFormatException("HandoffStatus.reasonDetail exceeds 64 bytes")
            }
            if (containsForbiddenText(detail)) {
                throw WireFormatException("HandoffStatus.reasonDetail contains disallowed characters")
            }
            if (looksLikeUrl(detail)) {
                throw WireFormatException("HandoffStatus.reasonDetail must be a profile display name")
            }
        }
    }

    fun validateOffer(value: ProfileBindingOffer) {
        validateOpaqueId("ProfileBindingOffer.requestId", value.requestId)
        requireNonNegative(value.phoneAccountKeyIndex, "ProfileBindingOffer.phoneAccountKeyIndex")
        validateName("ProfileBindingOffer.phoneProfileName", value.phoneProfileName)
        validateName("ProfileBindingOffer.phoneName", value.phoneName)
    }

    fun validateQuote(value: ProfileBindingQuote) {
        validateOpaqueId("ProfileBindingQuote.requestId", value.requestId)
        requireNonNegative(value.tvAccountKeyIndex, "ProfileBindingQuote.tvAccountKeyIndex")
        validateName("ProfileBindingQuote.tvProfileName", value.tvProfileName)
        validateName("ProfileBindingQuote.tvName", value.tvName)
        validateName("ProfileBindingQuote.phoneName", value.phoneName)
        requirePositive(value.bindingGen, "ProfileBindingQuote.bindingGen")
    }

    fun validateDecision(value: ProfileBindingDecision) {
        validateOpaqueId("ProfileBindingDecision.requestId", value.requestId)
        val bindingGen = value.bindingGen
        if (value.approved) {
            if (bindingGen == null) {
                throw WireFormatException("ProfileBindingDecision.bindingGen is required when approved")
            }
            requirePositive(bindingGen, "ProfileBindingDecision.bindingGen")
        } else if (bindingGen != null) {
            throw WireFormatException("ProfileBindingDecision.bindingGen must be absent when declined")
        }
    }

    fun validateOpaqueId(field: String, value: String) {
        if (value.isEmpty() || value.length > HandoffLimits.MAX_ID_UTF8_BYTES) {
            throw WireFormatException("$field must be an opaque id of at most 128 bytes")
        }
        for (ch in value) {
            val allowed = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '.' || ch == '_' || ch == '-'
            if (!allowed) {
                throw WireFormatException("$field must be an opaque id of at most 128 bytes")
            }
        }
    }

    fun validateUrl(field: String, value: String) {
        if (value.isBlank()) {
            throw WireFormatException("$field must not be blank")
        }
        if (utf8Size(value) > HandoffLimits.MAX_URL_UTF8_BYTES) {
            throw WireFormatException("$field exceeds 8192 bytes")
        }
        if (containsForbiddenUrlChar(value) || value.indexOf('\\') >= 0) {
            throw WireFormatException("$field contains disallowed characters")
        }
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw WireFormatException("$field must use http or https")
        }
        val authority = uri.rawAuthority
        if (authority.isNullOrEmpty() || uri.rawUserInfo != null || authority.indexOf('@') >= 0) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val (host, port) = splitAuthority(field, authority)
        if (port != null) {
            val portNumber = port.toIntOrNull()
            if (portNumber == null || portNumber !in 1..65535) {
                throw WireFormatException("$field must have a valid port")
            }
        }
        validateHost(field, host)
    }

    fun validateHeaders(field: String, headers: Map<String, String>) {
        if (headers.size > HandoffLimits.MAX_HEADERS) {
            throw WireFormatException("$field exceeds 64 entries")
        }
        val seenNames = HashSet<String>(headers.size)
        for ((name, value) in headers) {
            val normalizedName = name.lowercase(Locale.ROOT)
            if (!seenNames.add(normalizedName)) {
                throw WireFormatException("$field contains duplicate header names")
            }
            if (normalizedName in CREDENTIAL_HEADER_NAMES) {
                throw WireFormatException("$field contains a credential header")
            }
            if (name.isEmpty() ||
                utf8Size(name) > HandoffLimits.MAX_HEADER_NAME_UTF8_BYTES ||
                !isHeaderNameToken(name)
            ) {
                throw WireFormatException("$field has an invalid header name")
            }
            if (utf8Size(value) > HandoffLimits.MAX_HEADER_VALUE_UTF8_BYTES) {
                throw WireFormatException("$field header value exceeds 4096 bytes")
            }
            if (containsForbiddenText(value)) {
                throw WireFormatException("$field header value contains disallowed characters")
            }
        }
    }

    private fun validateProfile(value: ProfileBindingRef) {
        validateText(
            "ProfileBindingRef.peerId",
            value.peerId,
            allowBlank = false,
            maxBytes = HandoffLimits.MAX_PEER_ID_UTF8_BYTES,
        )
        requireNonNegative(value.phoneAccountKeyIndex, "ProfileBindingRef.phoneAccountKeyIndex")
        requireNonNegative(value.tvAccountKeyIndex, "ProfileBindingRef.tvAccountKeyIndex")
        requirePositive(value.bindingGen, "ProfileBindingRef.bindingGen")
    }

    private fun validateHeader(value: WireHeader) {
        validateName("WireHeader.apiName", value.apiName)
        validateUrl("WireHeader.url", value.url)
        validateName("WireHeader.name", value.name)
        value.poster?.let { validateUrl("WireHeader.poster", it) }
    }

    private fun validateEpisode(field: String, value: WireEpisode) {
        if (value.episode < 0) throw WireFormatException("$field.episode must be non-negative")
        if (value.index < 0) throw WireFormatException("$field.index must be non-negative")
        if (value.position < 0) throw WireFormatException("$field.position must be non-negative")
        if (value.duration < 0) throw WireFormatException("$field.duration must be non-negative")
        validateName("$field.headerName", value.headerName)
        value.name?.let { validateName("$field.name", it) }
        value.poster?.let { validateUrl("$field.poster", it) }
        validateText("$field.data", value.data, allowBlank = false, maxBytes = HandoffLimits.MAX_URL_UTF8_BYTES)
        validateName("$field.apiName", value.apiName)
    }

    private fun validateLink(field: String, value: WireLink) {
        when (value) {
            is WireLink.Direct -> {
                validateName("$field.name", value.name)
                validateName("$field.source", value.source)
                validateHeaders("$field.headers", value.headers)
                validateReferer("$field.referer", value.referer)
                validateUrl("$field.url", value.url)
                if (value.audio.size > HandoffLimits.MAX_AUDIO) {
                    throw WireFormatException("$field.audio exceeds 16 entries")
                }
                value.audio.forEachIndexed { index, audio ->
                    validateAudio("$field.audio[$index]", audio)
                }
            }
        }
    }

    private fun validateAudio(field: String, value: WireAudio) {
        validateUrl("$field.url", value.url)
        validateHeaders("$field.headers", value.headers)
    }

    private fun validateSub(field: String, value: WireSub) {
        validateUrl("$field.url", value.url)
        validateName("$field.originalName", value.originalName)
        validateText("$field.nameSuffix", value.nameSuffix, allowBlank = true, maxBytes = HandoffLimits.MAX_NAME_UTF8_BYTES)
        validateName("$field.mimeType", value.mimeType)
        value.languageCode?.let { validateName("$field.languageCode", it) }
        validateHeaders("$field.headers", value.headers)
    }

    private fun validateReferer(field: String, value: String) {
        if (value.isEmpty()) return
        if (value.isBlank()) throw WireFormatException("$field must not be blank")
        if (utf8Size(value) > HandoffLimits.MAX_URL_UTF8_BYTES) {
            throw WireFormatException("$field exceeds 8192 bytes")
        }
        if (containsForbiddenText(value)) {
            throw WireFormatException("$field contains disallowed characters")
        }
        if (hasAuthorityUserInfo(value)) {
            throw WireFormatException("$field must not contain authority userinfo")
        }
    }

    private fun validateName(field: String, value: String) {
        validateText(field, value, allowBlank = false, maxBytes = HandoffLimits.MAX_NAME_UTF8_BYTES)
    }

    private fun validateText(field: String, value: String, allowBlank: Boolean, maxBytes: Int) {
        if (value.isEmpty()) {
            if (allowBlank) return
            throw WireFormatException("$field must not be blank")
        }
        if (value.isBlank()) {
            throw WireFormatException("$field must not be blank")
        }
        if (utf8Size(value) > maxBytes) {
            throw WireFormatException("$field exceeds $maxBytes bytes")
        }
        if (containsForbiddenText(value)) {
            throw WireFormatException("$field contains disallowed characters")
        }
    }

    private fun requireNonNegative(value: Int, field: String) {
        if (value < 0) throw WireFormatException("$field must be non-negative")
    }

    private fun requirePositive(value: Long, field: String) {
        if (value < 1L) throw WireFormatException("$field must be positive")
    }

    private fun isHeaderNameToken(name: String): Boolean {
        for (ch in name) {
            val allowed = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch in "!#\$%&'*+-.^_`|~"
            if (!allowed) return false
        }
        return true
    }

    private fun containsForbiddenText(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (isForbiddenTextCodePoint(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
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

    private fun isForbiddenTextCodePoint(codePoint: Int): Boolean {
        if (Character.isISOControl(codePoint)) return true
        val type = Character.getType(codePoint)
        return type == Character.CONTROL.toInt() ||
            type == Character.FORMAT.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt() ||
            type == Character.SURROGATE.toInt()
    }

    private fun looksLikeUrl(value: String): Boolean {
        if (value.contains("://")) return true
        return value.trimStart().startsWith("//")
    }

    private fun hasAuthorityUserInfo(value: String): Boolean {
        val trimmed = value.trimStart()
        if (trimmed.startsWith("//") && authorityContainsAt(trimmed, 2)) return true
        var searchIndex = 0
        while (true) {
            val separator = value.indexOf("://", searchIndex)
            if (separator < 0) break
            if (authorityContainsAt(value, separator + 3)) return true
            searchIndex = separator + 3
        }
        return false
    }

    private fun authorityContainsAt(value: String, start: Int): Boolean {
        var index = start
        while (index < value.length) {
            when (value[index]) {
                '/', '?', '#' -> return false
                '@' -> return true
            }
            index++
        }
        return false
    }

    private fun splitAuthority(field: String, rawAuthority: String): Pair<String, String?> {
        if (rawAuthority.startsWith("[")) {
            val close = rawAuthority.indexOf(']')
            if (close <= 1) throw WireFormatException("$field must be a valid http(s) URL")
            val host = rawAuthority.substring(1, close)
            val rest = rawAuthority.substring(close + 1)
            if (rest.isEmpty()) return host to null
            if (!rest.startsWith(":") || rest.length == 1) {
                throw WireFormatException("$field must be a valid http(s) URL")
            }
            val port = rest.substring(1)
            if (!port.all { it in '0'..'9' }) {
                throw WireFormatException("$field must have a valid port")
            }
            return host to port
        }
        val colon = rawAuthority.indexOf(':')
        if (colon < 0) return rawAuthority to null
        if (rawAuthority.indexOf(':', colon + 1) >= 0) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val host = rawAuthority.substring(0, colon)
        val port = rawAuthority.substring(colon + 1)
        if (host.isEmpty() || port.isEmpty() || !port.all { it in '0'..'9' }) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        return host to port
    }

    private fun validateHost(field: String, rawHost: String) {
        if (rawHost.isEmpty() || rawHost.contains('%') || rawHost.contains('[') || rawHost.contains(']')) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val lower = rawHost.lowercase(Locale.ROOT)
        if (lower.contains(':')) {
            validateIpv6(field, lower)
            return
        }
        val host = lower.trimEnd('.')
        if (host.isEmpty()) throw WireFormatException("$field must be a valid http(s) URL")
        if (host == "localhost" || host.endsWith(".localhost")) {
            throw WireFormatException("$field must not use a loopback host")
        }
        val parts = host.split('.')
        if (parts.isNotEmpty() && parts.all { isNumericPart(it) }) {
            if (parts.size !in 1..4) {
                throw WireFormatException("$field has an invalid numeric host")
            }
            val ipv4 = parseNumericIpv4(field, parts)
            if (isBlockedIpv4FirstOctet(((ipv4 ushr 24) and 0xFFL).toInt())) {
                throw WireFormatException("$field must not use a local or loopback host")
            }
            return
        }
        if (!isValidAsciiHostname(host)) {
            throw WireFormatException("$field must be a valid http(s) URL")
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

    private fun parseNumericIpv4(field: String, parts: List<String>): Long {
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
                        throw WireFormatException("$field has an invalid numeric host")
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
                throw WireFormatException("$field has an invalid numeric host")
            }
            if (parsed < 0L) throw WireFormatException("$field has an invalid numeric host")
            values[index] = parsed
        }
        return when (values.size) {
            1 -> {
                if (values[0] > 0xFFFFFFFFL) throw WireFormatException("$field has an invalid numeric host")
                values[0]
            }
            2 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFFFFFL) {
                    throw WireFormatException("$field has an invalid numeric host")
                }
                (values[0] shl 24) or values[1]
            }
            3 -> {
                if (values[0] > 0xFFL || values[1] > 0xFFL || values[2] > 0xFFFFL) {
                    throw WireFormatException("$field has an invalid numeric host")
                }
                (values[0] shl 24) or (values[1] shl 16) or values[2]
            }
            4 -> {
                if (values.any { it > 0xFFL }) {
                    throw WireFormatException("$field has an invalid numeric host")
                }
                (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
            }
            else -> throw WireFormatException("$field has an invalid numeric host")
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

    private fun validateIpv6(field: String, raw: String) {
        val rawBytes = parseIpv6(field, raw)
        val bytes = IntArray(rawBytes.size) { rawBytes[it].toInt() and 0xFF }
        var allZero = true
        for (byte in bytes) {
            if (byte != 0) {
                allZero = false
                break
            }
        }
        if (allZero) throw WireFormatException("$field must not use a local or loopback host")
        var loopback = bytes[15] == 1
        if (loopback) {
            for (index in 0 until 15) {
                if (bytes[index] != 0) {
                    loopback = false
                    break
                }
            }
        }
        if (loopback) throw WireFormatException("$field must not use a loopback host")

        val ipv4Mapped = (0 until 10).all { bytes[it] == 0 } &&
            bytes[10] == 0xFF && bytes[11] == 0xFF
        if (ipv4Mapped && isBlockedIpv4FirstOctet(bytes[12])) {
            throw WireFormatException("$field must not use a local or loopback host")
        }
        val ipv4Compatible = (0 until 12).all { bytes[it] == 0 }
        if (ipv4Compatible && isBlockedIpv4FirstOctet(bytes[12])) {
            throw WireFormatException("$field must not use a local or loopback host")
        }
        val ipv4Translated = (0 until 8).all { bytes[it] == 0 } &&
            bytes[8] == 0xFF && bytes[9] == 0xFF &&
            bytes[10] == 0 && bytes[11] == 0
        if (ipv4Translated && isBlockedIpv4FirstOctet(bytes[12])) {
            throw WireFormatException("$field must not use a local or loopback host")
        }
    }

    private fun isBlockedIpv4FirstOctet(firstOctet: Int): Boolean =
        firstOctet == 127 || firstOctet == 0

    private fun parseIpv6(field: String, raw: String): ByteArray {
        if (raw.isEmpty() || raw.contains('%')) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val doubleColon = raw.indexOf("::")
        if (doubleColon >= 0 && raw.indexOf("::", doubleColon + 2) >= 0) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val hasCompression = doubleColon >= 0
        val head = if (hasCompression) raw.substring(0, doubleColon) else raw
        val tail = if (hasCompression) raw.substring(doubleColon + 2) else ""
        val headTokens = if (head.isEmpty()) emptyList() else head.split(':')
        val tailTokens = if (tail.isEmpty()) emptyList() else tail.split(':')
        if (headTokens.any { it.isEmpty() } || tailTokens.any { it.isEmpty() }) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val tokens = headTokens + tailTokens
        if (!hasCompression && tokens.isEmpty()) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        val groups = ArrayList<Int>(8)
        var headGroupCount = 0
        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.contains('.')) {
                if (index != tokens.lastIndex || (hasCompression && tailTokens.isEmpty())) {
                    throw WireFormatException("$field must be a valid http(s) URL")
                }
                val ipv4 = parseEmbeddedIpv4(field, token)
                groups.add((ipv4 ushr 16) and 0xFFFF)
                groups.add(ipv4 and 0xFFFF)
            } else {
                if (token.length !in 1..4 || !token.all { it in '0'..'9' || it in 'a'..'f' }) {
                    throw WireFormatException("$field must be a valid http(s) URL")
                }
                groups.add(token.toInt(16))
            }
            if (index == headTokens.lastIndex) {
                headGroupCount = groups.size
            }
        }
        val expanded = if (hasCompression) {
            if (groups.size >= 8) throw WireFormatException("$field must be a valid http(s) URL")
            val missing = 8 - groups.size
            val result = ArrayList<Int>(8)
            result.addAll(groups.subList(0, headGroupCount))
            repeat(missing) { result.add(0) }
            result.addAll(groups.subList(headGroupCount, groups.size))
            result
        } else {
            if (groups.size != 8) throw WireFormatException("$field must be a valid http(s) URL")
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

    private fun parseEmbeddedIpv4(field: String, token: String): Int {
        val parts = token.split('.')
        if (parts.size != 4) {
            throw WireFormatException("$field must be a valid http(s) URL")
        }
        var result = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) {
                throw WireFormatException("$field must be a valid http(s) URL")
            }
            val value = part.toIntOrNull()
            if (value == null || value !in 0..255) {
                throw WireFormatException("$field must be a valid http(s) URL")
            }
            result = (result shl 8) or value
        }
        return result
    }
}
