package com.lagradost.cloudstream3.lanlink.pairing

import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

object DefaultPairingUriCodec : PairingUriCodec {
    private const val SCHEME = "cstvlink://pair"
    private const val HEX = "0123456789abcdef"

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

        override fun close(): Unit = throw NotImplementedError("TVLINK-RED:pairing_uri_round_trip")

        override fun toString(): String = "PairingInvite(redacted)"
    }

    override fun encode(invite: PairingInvite): String {
        val keyId = invite.keyId
        val secret = invite.secret
        require(keyId.size == 16) { "keyId must be 16 bytes" }
        require(secret.size == 32) { "secret must be 32 bytes" }
        require(invite.port in 1..65535) { "port out of range" }
        require(isNumericHost(invite.host)) { "host must be numeric" }
        require(invite.expiresAtMillis >= 0L) { "expiry out of range" }
        require(invite.name.isNotEmpty()) { "name must not be empty" }

        return buildString {
            append(SCHEME)
            append("?h=").append(encodeComponent(invite.host))
            append("&p=").append(invite.port)
            append("&kid=").append(toLowerHex(keyId))
            append("&psk=").append(toLowerHex(secret))
            append("&exp=").append(invite.expiresAtMillis)
            append("&n=").append(encodeComponent(invite.name))
        }
    }

    override fun parse(value: String, nowMillis: Long): PairingInvite? {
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

        val host = decodeComponent(hostRaw) ?: return null
        if (!isNumericHost(host)) return null
        val port = parsePort(portRaw) ?: return null
        val keyId = parseLowerHex(keyIdRaw, 16) ?: return null
        val secret = parseLowerHex(secretRaw, 32) ?: return null
        val expiresAt = parseDecimalLong(expRaw) ?: return null
        if (expiresAt <= nowMillis) return null
        if (nameRaw.isEmpty()) return null
        val name = decodeComponent(nameRaw) ?: return null

        return ParsedPairingInvite(host, port, keyId, secret, expiresAt, name)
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

    private fun toLowerHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    private fun isNumericHost(host: String): Boolean {
        if (host.isEmpty()) return false
        if (host.contains(':')) return isIpv6(host)
        return isIpv4(host)
    }

    private fun isIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (part.any { it !in '0'..'9' }) return false
            if (part.length > 1 && part[0] == '0') return false
            val octet = part.toIntOrNull() ?: return false
            if (octet !in 0..255) return false
        }
        return true
    }

    private fun isIpv6(host: String): Boolean {
        if (host.length > 45 || host.startsWith('[') || host.endsWith(']')) return false
        if (host.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' && it != '.' }) {
            return false
        }
        return try {
            InetAddress.getByName(host) is java.net.Inet6Address
        } catch (_: UnknownHostException) {
            false
        }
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
        val bytes = ArrayList<Byte>(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%') {
                if (i + 2 >= value.length) return null
                val hi = upperOrLowerHexDigit(value[i + 1]) ?: return null
                val lo = upperOrLowerHexDigit(value[i + 2]) ?: return null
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

    private fun upperOrLowerHexDigit(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> null
    }
}
