package com.lagradost.cloudstream3.lanlink.pairing

import java.security.SecureRandom

class PairingOffer internal constructor(
    token: ByteArray,
    val expiresAtMillis: Long,
) {
    val token: ByteArray get() =
        throw NotImplementedError("TVLINK-RED:pair_expired_replayed_and_concurrent_redemption")
}

class PairingWindow(
    @Suppress("UNUSED_PARAMETER") private val nowMillis: () -> Long = System::currentTimeMillis,
    @Suppress("UNUSED_PARAMETER") private val random: SecureRandom = SecureRandom(),
    @Suppress("UNUSED_PARAMETER") private val monotonicMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    fun issue(): PairingOffer =
        throw NotImplementedError("TVLINK-RED:pair_expired_replayed_and_concurrent_redemption")

    @Suppress("UNUSED_PARAMETER")
    fun redeem(token: ByteArray): ByteArray? =
        throw NotImplementedError("TVLINK-RED:pair_expired_replayed_and_concurrent_redemption")

    fun close(): Unit =
        throw NotImplementedError("TVLINK-RED:pair_expired_replayed_and_concurrent_redemption")

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
