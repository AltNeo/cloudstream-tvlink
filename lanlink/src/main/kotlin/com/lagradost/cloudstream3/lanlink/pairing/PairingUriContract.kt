package com.lagradost.cloudstream3.lanlink.pairing

interface PairingInvite : AutoCloseable {
    val host: String
    val port: Int
    val keyId: ByteArray
    val secret: ByteArray
    val expiresAtMillis: Long
    val name: String
    override fun close()
}

interface PairingUriCodec {
    fun encode(invite: PairingInvite): String
    fun parse(value: String, nowMillis: Long): PairingInvite?
    fun isExpired(value: String, nowMillis: Long): Boolean = false
}

const val PAIRING_URI_MAX_TTL_MILLIS = 5L * 60L * 1000L
const val PAIRING_URI_CLOCK_SKEW_MILLIS = 10L * 60L * 1000L

/** Phone-side wall-clock acceptance: fresh 5 min + 10 min skew ahead; expired up to 10 min behind. */
fun isPairingUriExpiryAcceptable(expiresAtMillis: Long, nowMillis: Long): Boolean {
    val earliestExclusive = if (nowMillis < Long.MIN_VALUE + PAIRING_URI_CLOCK_SKEW_MILLIS) {
        Long.MIN_VALUE
    } else {
        nowMillis - PAIRING_URI_CLOCK_SKEW_MILLIS
    }
    if (expiresAtMillis <= earliestExclusive) return false
    val maxInclusive = if (nowMillis > Long.MAX_VALUE - PAIRING_URI_MAX_TTL_MILLIS - PAIRING_URI_CLOCK_SKEW_MILLIS) {
        Long.MAX_VALUE
    } else {
        nowMillis + PAIRING_URI_MAX_TTL_MILLIS + PAIRING_URI_CLOCK_SKEW_MILLIS
    }
    return expiresAtMillis <= maxInclusive
}
