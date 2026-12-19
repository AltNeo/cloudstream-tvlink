package com.lagradost.cloudstream3.lanlink.session

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake

class PinnedIkReconnect(
    @Suppress("UNUSED_PARAMETER") localStaticPrivateKey: ByteArray?,
    @Suppress("UNUSED_PARAMETER") peerStaticPublicKey: ByteArray?,
) : AutoCloseable {
    @Suppress("UNUSED_PARAMETER")
    fun newPhoneHandshake(prologue: ByteArray): NoiseHandshake =
        throw NotImplementedError("TVLINK-RED:noise_ik_vector|ik_requires_both_pinned_keys")

    @Suppress("UNUSED_PARAMETER")
    fun beginPhoneHandshake(prologue: ByteArray): PhoneIkStart =
        throw NotImplementedError("TVLINK-RED:noise_ik_vector|ik_requires_both_pinned_keys")

    override fun close(): Unit =
        throw NotImplementedError("TVLINK-RED:ik_requires_both_pinned_keys")
}

data class PhoneIkStart(val handshake: NoiseHandshake, val messageOne: ByteArray)

class IkSessionLifetime(
    @Suppress("UNUSED_PARAMETER") private val nowMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    fun needsReconnect(): Boolean =
        throw NotImplementedError("TVLINK-RED:session_reestablishes_at_limits")

    fun recordAuthenticatedMessage(): Boolean =
        throw NotImplementedError("TVLINK-RED:session_reestablishes_at_limits")

    internal fun fresh(): IkSessionLifetime =
        throw NotImplementedError("TVLINK-RED:session_reestablishes_at_limits")

    companion object {
        const val MAX_AGE_MILLIS = 60 * 60 * 1000L
        const val MAX_MESSAGES = 1L shl 20
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
