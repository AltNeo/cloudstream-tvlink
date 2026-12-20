package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport

/**
 * Single-thread owned: callers must not access this exchange concurrently.
 */
class DefaultTvPairingExchange internal constructor(
    source: PairingHandshakeSource,
    secret: ByteArray,
    private val window: PairingWindow,
    private val split: (NoiseHandshake) -> NoiseTransport,
) : TvPairingExchange {
    constructor(
        source: PairingHandshakeSource,
        secret: ByteArray,
        window: PairingWindow,
    ) : this(source, secret, window, { handshake -> handshake.toTransport() })

    private val ownedSecret = secret.copyOf()
    private val handshake: NoiseHandshake = try {
        source.create(NoiseRole.RESPONDER, ownedSecret)
    } catch (failure: Throwable) {
        ownedSecret.fill(0)
        throw failure
    }
    private var closed = false

    override fun respond(first: ByteArray): ByteArray = guard {
        if (!window.isCurrent(ownedSecret)) {
            throw NoiseException("Pairing offer is unavailable")
        }
        expectEmptyPayload(handshake.readMessage(first))
        handshake.writeMessage(ByteArray(0))
    }

    override fun finish(finalMessage: ByteArray): TvPairingStep = guard {
        expectEmptyPayload(handshake.readMessage(finalMessage))
        val peerStaticKey = handshake.remoteStaticPublicKey()
            ?: throw NoiseException("Noise peer key is unavailable")
        val transport = split(handshake)
        val redeemed = try {
            window.redeem(ownedSecret)
                ?: throw NoiseException("Pairing offer is unavailable")
        } catch (failure: Throwable) {
            transport.close()
            throw failure
        }
        redeemed.fill(0)
        clearOwned()
        handshake.close()
        closed = true
        TvPairingStep(peerStaticKey, transport)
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
    }

    private fun expectEmptyPayload(payload: ByteArray) {
        if (payload.isNotEmpty()) throw NoiseException("Unexpected pairing payload")
    }
}
