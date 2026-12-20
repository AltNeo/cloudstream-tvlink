package com.lagradost.cloudstream3.lanlink.session

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole

class PinnedIkReconnect(
    localStaticPrivateKey: ByteArray?,
    peerStaticPublicKey: ByteArray?,
) : AutoCloseable {
    private val localPrivate = localStaticPrivateKey?.copyOf()
    private val peerPublic = peerStaticPublicKey?.copyOf()
    private var closed = false

    init {
        if (localPrivate?.size != KEY_SIZE || peerPublic?.size != KEY_SIZE) {
            localPrivate?.fill(0)
            peerPublic?.fill(0)
            throw NoiseException("IK reconnect requires both pinned static keys")
        }
    }

    @Synchronized
    fun newPhoneHandshake(prologue: ByteArray): NoiseHandshake {
        if (closed) throw NoiseException("IK reconnect pins are closed")
        return requireNotNull(NoiseEngineFactory.create(IK)).newHandshake(
            NoiseRole.INITIATOR,
            prologue,
            requireNotNull(localPrivate),
            requireNotNull(peerPublic),
        )
    }

    fun beginPhoneHandshake(prologue: ByteArray): PhoneIkStart {
        val handshake = newPhoneHandshake(prologue)
        return PhoneIkStart(handshake, handshake.writeMessage(ByteArray(0)))
    }

    @Synchronized
    override fun close() {
        localPrivate?.fill(0)
        peerPublic?.fill(0)
        closed = true
    }

    private companion object {
        const val KEY_SIZE = 32
        const val IK = "Noise_IK_25519_ChaChaPoly_SHA256"
    }
}

data class PhoneIkStart(val handshake: NoiseHandshake, val messageOne: ByteArray)

class IkSessionLifetime(
    private val nowMillis: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val establishedAt = nowMillis()
    private var authenticatedMessages = 0L

    @Synchronized
    fun needsReconnect(): Boolean =
        nowMillis() - establishedAt >= MAX_AGE_MILLIS || authenticatedMessages >= MAX_MESSAGES

    @Synchronized
    fun recordAuthenticatedMessage(): Boolean {
        if (needsReconnect()) return false
        authenticatedMessages++
        return true
    }

    internal fun fresh(): IkSessionLifetime = IkSessionLifetime(nowMillis)

    companion object {
        const val MAX_AGE_MILLIS = 60 * 60 * 1000L
        const val MAX_MESSAGES = 1L shl 20
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
