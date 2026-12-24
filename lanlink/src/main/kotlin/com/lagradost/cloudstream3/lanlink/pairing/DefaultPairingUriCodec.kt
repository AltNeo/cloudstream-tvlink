package com.lagradost.cloudstream3.lanlink.pairing

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

object DefaultPairingUriCodec : PairingUriCodec {
    private const val SCHEME = "cstvlink://pair"
    private const val HEX = "0123456789abcdef"
    private const val MAX_URI_LENGTH = 512
    private const val MAX_NAME_BYTES = 64

    private class ParsedPairingInvite(
        override val host: String,
        override val port: Int,
        private val keyIdBytes: ByteArray,
        private val secretBytes: ByteArray,
        override val expiresAtMillis: Long,
        override val name: String,
    ) : PairingInvite {
        override val keyId: ByteArray
            get() = keyIdBytes.copyOf()

        override val secret: ByteArray
            get() = secretBytes.copyOf()

        override fun close() {
            secretBytes.fill(0)
        }

        override fun toString(): String = "PairingInvite(redacted)"
    }

    override fun encode(invite: PairingInvite): String {
        val keyId = invite.keyId
        val secret = invite.secret
        require(keyId.size == 16) { "keyId must be 16 bytes" }
        require(secret.size == 32) { "secret must be 32 bytes" }
        require(invite.port in 1..65535) { "port out of range" }
        val host = canonicalNumericHost(invite.host)
        require(host != null) { "host must be numeric" }
        require(invite.expiresAtMillis >= 0L) { "expiry out of range" }
        require(isValidName(invite.name)) { "name is invalid" }

        val encoded = buildString {
            append(SCHEME)
            append("?h=").append(encodeComponent(host))
            append("&p=").append(invite.port)
            append("&kid=").append(toLowerHex(keyId))
            append("&psk=").append(toLowerHex(secret))
            append("&exp=").append(invite.expiresAtMillis)
            append("&n=").append(encodeComponent(invite.name))
        }
        require(encoded.length <= MAX_URI_LENGTH) { "URI too long" }
        return encoded
    }

    override fun parse(value: String, nowMillis: Long): PairingInvite? {
        val parsed = parseStructure(value) ?: return null
        if (!isAcceptableExpiry(parsed.expiresAtMillis, nowMillis)) {
            parsed.close()
            return null
        }
        return parsed
    }

    override fun isExpired(value: String, nowMillis: Long): Boolean {
        val parsed = parseStructure(value) ?: return false
        val expired = !isAcceptableExpiry(parsed.expiresAtMillis, nowMillis)
        parsed.close()
        return expired
    }

    private fun parseStructure(value: String): ParsedPairingInvite? {
        if (value.length > MAX_URI_LENGTH) return null
        if (!value.startsWith("$SCHEME?")) return null
        if (value.contains('#')) return null
        val query = value.substring(SCHEME.length + 1)
        if (query.isEmpty() || query.contains('?')) return null

        val fields = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) return null
            val equals = part.indexOf('=')
            if (equals <= 0) return null
            val key = part.substring(0, equals)
            if (key != "h" && key != "p" && key != "kid" && key != "psk" && key != "exp" && key != "n") {
                return null
            }
            if (fields.put(key, part.substring(equals + 1)) != null) return null
        }

        val hostRaw = fields["h"] ?: return null
        val portRaw = fields["p"] ?: return null
        val keyIdRaw = fields["kid"] ?: return null
        val secretRaw = fields["psk"] ?: return null
        val expRaw = fields["exp"] ?: return null
        val nameRaw = fields["n"] ?: return null

        val hostDecoded = decodeComponent(hostRaw) ?: return null
        val host = canonicalNumericHost(hostDecoded) ?: return null
        val port = parsePort(portRaw) ?: return null
        val keyId = parseLowerHex(keyIdRaw, 16) ?: return null
        val expiresAt = parseDecimalLong(expRaw) ?: return null
        if (nameRaw.isEmpty()) return null
        val name = decodeComponent(nameRaw) ?: return null
        if (!isValidName(name)) return null
        val secret = parseLowerHex(secretRaw, 32) ?: return null

        return ParsedPairingInvite(host, port, keyId, secret, expiresAt, name)
    }

    private fun isAcceptableExpiry(expiresAt: Long, nowMillis: Long): Boolean =
        isPairingUriExpiryAcceptable(expiresAt, nowMillis)

    private fun isValidName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.toByteArray(StandardCharsets.UTF_8).size > MAX_NAME_BYTES) return false
        var index = 0
        while (index < name.length) {
            val codePoint = name.codePointAt(index)
            val type = Character.getType(codePoint)
            if (type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()) return false
            index += Character.charCount(codePoint)
        }
        return true
    }

    private fun parsePort(value: String): Int? {
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        val parsed = value.toIntOrNull() ?: return null
        return if (parsed in 1..65535) parsed else null
    }

    private fun parseDecimalLong(value: String): Long? {
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        return value.toLongOrNull()
    }

    private fun parseLowerHex(value: String, expectedBytes: Int): ByteArray? {
        if (value.length != expectedBytes * 2) return null
        val result = ByteArray(expectedBytes)
        for (i in 0 until expectedBytes) {
            val hi = lowerHexDigit(value[i * 2]) ?: return null
            val lo = lowerHexDigit(value[i * 2 + 1]) ?: return null
            result[i] = ((hi shl 4) or lo).toByte()
        }
        return result
    }

    private fun lowerHexDigit(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        else -> null
    }

    private fun anyHexDigit(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> null
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    private fun canonicalNumericHost(host: String): String? {
        if (host.isEmpty()) return null
        if (host.contains(':')) return parseIpv6Canonical(host)
        return if (parseIpv4Octets(host) != null) host else null
    }

    private fun parseIpv4Octets(text: String): IntArray? {
        val parts = splitPreservingEmpty(text, '.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (part.any { it !in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            octets[i] = octet
        }
        return octets
    }

    private fun parseIpv6Canonical(text: String): String? {
        if (text.isEmpty() || text.length > 45) return null
        if (text.contains('%') || text.startsWith('[') || text.endsWith(']')) return null
        for (ch in text) {
            if (ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F' && ch != ':' && ch != '.') {
                return null
            }
        }

        val firstDouble = text.indexOf("::")
        if (firstDouble >= 0 && text.indexOf("::", firstDouble + 2) >= 0) return null
        val compressed = firstDouble >= 0
        val leftText = if (compressed) text.substring(0, firstDouble) else text
        val rightText = if (compressed) text.substring(firstDouble + 2) else ""
        val leftParts = if (leftText.isEmpty()) emptyList() else splitPreservingEmpty(leftText, ':')
        val rightParts = if (rightText.isEmpty()) emptyList() else splitPreservingEmpty(rightText, ':')
        if (leftParts.any { it.isEmpty() } || rightParts.any { it.isEmpty() }) return null

        val leftGroups = ArrayList<Int>(8)
        val rightGroups = ArrayList<Int>(8)
        val leftEndsAddress = !compressed && rightParts.isEmpty()
        for (i in leftParts.indices) {
            val allowIpv4Tail = leftEndsAddress && i == leftParts.lastIndex
            if (!parseIpv6Part(leftParts[i], allowIpv4Tail, leftGroups)) return null
        }
        for (i in rightParts.indices) {
            val allowIpv4Tail = i == rightParts.lastIndex
            if (!parseIpv6Part(rightParts[i], allowIpv4Tail, rightGroups)) return null
        }

        val explicitCount = leftGroups.size + rightGroups.size
        if (explicitCount > 8) return null
        if (compressed) {
            if (explicitCount >= 8) return null
        } else if (explicitCount != 8) {
            return null
        }

        val groups = IntArray(8)
        for (i in leftGroups.indices) groups[i] = leftGroups[i]
        val rightOffset = leftGroups.size + (8 - explicitCount)
        for (i in rightGroups.indices) groups[rightOffset + i] = rightGroups[i]
        return canonicalizeIpv6(groups)
    }

    private fun parseIpv6Part(part: String, allowIpv4Tail: Boolean, out: MutableList<Int>): Boolean {
        if (part.contains('.')) {
            if (!allowIpv4Tail) return false
            val octets = parseIpv4Octets(part) ?: return false
            out.add((octets[0] shl 8) or octets[1])
            out.add((octets[2] shl 8) or octets[3])
            return true
        }
        if (part.isEmpty() || part.length > 4) return false
        var value = 0
        for (ch in part) {
            val digit = anyHexDigit(ch) ?: return false
            value = (value shl 4) or digit
        }
        out.add(value)
        return true
    }

    private fun canonicalizeIpv6(groups: IntArray): String {
        var bestStart = -1
        var bestLength = 0
        var index = 0
        while (index < groups.size) {
            if (groups[index] == 0) {
                val start = index
                while (index < groups.size && groups[index] == 0) index++
                val length = index - start
                if (length > bestLength) {
                    bestLength = length
                    bestStart = start
                }
            } else {
                index++
            }
        }
        if (bestLength < 2) {
            val out = StringBuilder()
            for (i in groups.indices) {
                if (i > 0) out.append(':')
                appendHexGroup(out, groups[i])
            }
            return out.toString()
        }
        val out = StringBuilder()
        for (i in 0 until bestStart) {
            if (i > 0) out.append(':')
            appendHexGroup(out, groups[i])
        }
        out.append("::")
        val rightStart = bestStart + bestLength
        for (i in rightStart until groups.size) {
            if (i > rightStart) out.append(':')
            appendHexGroup(out, groups[i])
        }
        return out.toString()
    }

    private fun appendHexGroup(out: StringBuilder, value: Int) {
        if (value == 0) {
            out.append('0')
            return
        }
        var started = false
        for (shift in 12 downTo 0 step 4) {
            val nibble = (value ushr shift) and 0xf
            if (nibble != 0 || started) {
                started = true
                out.append(HEX[nibble])
            }
        }
    }

    private fun splitPreservingEmpty(text: String, delimiter: Char): List<String> {
        val parts = ArrayList<String>()
        var start = 0
        for (i in text.indices) {
            if (text[i] == delimiter) {
                parts.add(text.substring(start, i))
                start = i + 1
            }
        }
        parts.add(text.substring(start))
        return parts
    }

    private fun encodeComponent(value: String): String {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            val ch = v.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                out.append(ch)
            } else {
                out.append('%')
                out.append(HEX[v ushr 4].uppercaseChar())
                out.append(HEX[v and 0x0f].uppercaseChar())
            }
        }
        return out.toString()
    }

    private fun decodeComponent(value: String): String? {
        if (value.length > MAX_URI_LENGTH) return null
        val bytes = ArrayList<Byte>(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%') {
                if (i + 2 >= value.length) return null
                val hi = anyHexDigit(value[i + 1]) ?: return null
                val lo = anyHexDigit(value[i + 2]) ?: return null
                bytes.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                val codePoint = value.codePointAt(i)
                val encoded = String(Character.toChars(codePoint)).toByteArray(StandardCharsets.UTF_8)
                for (b in encoded) bytes.add(b)
                i += Character.charCount(codePoint)
            }
        }
        val raw = ByteArray(bytes.size)
        for (j in bytes.indices) raw[j] = bytes[j]
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
