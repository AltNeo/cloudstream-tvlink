package com.lagradost.cloudstream3.lanlink.pairing

import java.security.MessageDigest
import java.security.SecureRandom

class PairingOffer internal constructor(
    token: ByteArray,
    val expiresAtMillis: Long,
) {
    private val tokenBytes = token.copyOf()
    val token: ByteArray get() = tokenBytes.copyOf()
}

class PairingWindow(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    private val monotonicMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private var currentToken: ByteArray? = null
    private var currentExpiry = 0L
    private var currentDeadline = 0L

    @Synchronized
    fun issue(): PairingOffer {
        val expiry = Math.addExact(nowMillis(), WINDOW_MILLIS)
        val deadline = Math.addExact(monotonicMillis(), WINDOW_MILLIS)
        val token = ByteArray(TOKEN_SIZE).also(random::nextBytes)
        clearCurrent()
        currentToken = token.copyOf()
        currentExpiry = expiry
        currentDeadline = deadline
        val offer = PairingOffer(token, currentExpiry)
        token.fill(0)
        return offer
    }

    @Synchronized
    internal fun isCurrent(token: ByteArray): Boolean {
        val stored = currentToken ?: return false
        if (monotonicMillis() >= currentDeadline) return false
        return token.size == TOKEN_SIZE && MessageDigest.isEqual(stored, token)
    }

    @Synchronized
    fun redeem(token: ByteArray): ByteArray? {
        val stored = currentToken ?: return null
        if (monotonicMillis() >= currentDeadline) {
            clearCurrent()
            return null
        }
        if (token.size != TOKEN_SIZE || !MessageDigest.isEqual(stored, token)) return null
        val redeemed = stored.copyOf()
        clearCurrent()
        return redeemed
    }

    @Synchronized
    fun close() = clearCurrent()

    private fun clearCurrent() {
        currentToken?.fill(0)
        currentToken = null
        currentExpiry = 0L
        currentDeadline = 0L
    }

    private companion object {
        const val TOKEN_SIZE = 32
        const val WINDOW_MILLIS = 5 * 60 * 1000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
