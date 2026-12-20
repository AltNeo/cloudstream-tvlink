package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole

/**
 * Single-thread owned: callers must not access this exchange concurrently.
 * The returned transport is provisional until the session owner completes an authenticated acknowledgement.
 */
class DefaultPhonePairingExchange(
    source: PairingHandshakeSource,
    secret: ByteArray,
    expectedKeyId: ByteArray,
) : PhonePairingExchange {
    private val ownedSecret = secret.copyOf()
    private val ownedKeyId = expectedKeyId.copyOf()
    private val handshake: NoiseHandshake = try {
        source.create(NoiseRole.INITIATOR, ownedSecret)
    } catch (failure: Throwable) {
        clearOwned()
        throw failure
    }
    private var closed = false

    override fun firstMessage(): ByteArray = guard {
        handshake.writeMessage(ByteArray(0))
    }

    override fun finish(response: ByteArray): PhonePairingStep = guard {
        expectEmptyPayload(handshake.readMessage(response))
        handshake.requireRemoteKeyId(ownedKeyId)
        val finalMessage = handshake.writeMessage(ByteArray(0))
        val tvStaticKey = handshake.remoteStaticPublicKey()
            ?: throw NoiseException("Noise peer key is unavailable")
        val transport = handshake.toTransport()
        clearOwned()
        handshake.close()
        closed = true
        PhonePairingStep(finalMessage, tvStaticKey, transport)
    }

    override fun close() {
        if (closed) return
        closed = true
        handshake.close()
        clearOwned()
    }

    private inline fun <T> guard(operation: () -> T): T {
        if (closed) throw NoiseException("Pairing exchange is closed")
        return try {
            operation()
        } catch (failure: Throwable) {
            closed = true
            handshake.close()
            clearOwned()
            throw failure
        }
    }

    private fun clearOwned() {
        ownedSecret.fill(0)
        ownedKeyId.fill(0)
    }

    private fun expectEmptyPayload(payload: ByteArray) {
        if (payload.isNotEmpty()) throw NoiseException("Unexpected pairing payload")
    }
}
