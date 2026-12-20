package com.lagradost.cloudstream3.lanlink.discovery

object DefaultManualEndpointParser : ManualEndpointParser {
    private const val DEFAULT_PORT = 46910

    override fun parse(value: String): ManualEndpoint? {
        if (value.isEmpty()) return null
        if (value.startsWith('[')) return parseBracketedIpv6(value)
        return parseIpv4WithOptionalPort(value)
    }

    private fun parseBracketedIpv6(value: String): ManualEndpoint? {
        val close = value.indexOf(']')
        if (close <= 1) return null
        val host = value.substring(1, close)
        if (!isIpv6(host)) return null
        val rest = value.substring(close + 1)
        val port = when {
            rest.isEmpty() -> DEFAULT_PORT
            rest.startsWith(':') -> parsePort(rest.substring(1)) ?: return null
            else -> return null
        }
        return ManualEndpoint(host, port)
    }

    private fun parseIpv4WithOptionalPort(value: String): ManualEndpoint? {
        if (value.contains('[') || value.contains(']')) return null
        val colon = value.indexOf(':')
        val host: String
        val port: Int
        if (colon < 0) {
            host = value
            port = DEFAULT_PORT
        } else {
            if (value.indexOf(':', colon + 1) >= 0) return null
            host = value.substring(0, colon)
            port = parsePort(value.substring(colon + 1)) ?: return null
        }
        if (!isIpv4(host)) return null
        return ManualEndpoint(host, port)
    }

    private fun parsePort(text: String): Int? {
        if (text.isEmpty() || text.length > 5) return null
        for (c in text) if (c !in '0'..'9') return null
        val port = text.toInt()
        return if (port in 1..65535) port else null
    }

    private fun isIpv4(text: String): Boolean {
        val parts = text.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            for (c in part) if (c !in '0'..'9') return false
            if (part.toInt() > 255) return false
        }
        return true
    }

    private fun isIpv6(text: String): Boolean {
        if (text.isEmpty() || text.contains('%')) return false
        val doubleColon = text.indexOf("::")
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) return false
        val compressed = doubleColon >= 0
        val groups: List<String>
        val allowsIpv4Tail: Boolean
        if (compressed) {
            val left = text.substring(0, doubleColon)
            val right = text.substring(doubleColon + 2)
            val leftGroups = if (left.isEmpty()) emptyList() else left.split(':')
            val rightGroups = if (right.isEmpty()) emptyList() else right.split(':')
            if (leftGroups.any { it.isEmpty() } || rightGroups.any { it.isEmpty() }) return false
            groups = leftGroups + rightGroups
            allowsIpv4Tail = rightGroups.isNotEmpty()
        } else {
            groups = text.split(':')
            allowsIpv4Tail = true
        }
        var groupCount = 0
        for ((index, group) in groups.withIndex()) {
            if (group.isEmpty()) return false
            val isLast = index == groups.lastIndex
            if (isLast && allowsIpv4Tail && group.contains('.')) {
                if (!isIpv4(group)) return false
                groupCount += 2
            } else {
                if (group.contains('.') || group.length > 4) return false
                for (c in group) {
                    val lower = c.lowercaseChar()
                    if (lower !in '0'..'9' && lower !in 'a'..'f') return false
                }
                groupCount += 1
            }
        }
        return if (compressed) groupCount < 8 else groupCount == 8
    }
}
