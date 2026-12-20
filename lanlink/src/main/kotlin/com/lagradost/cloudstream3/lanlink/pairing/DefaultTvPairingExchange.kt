package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole

class DefaultTvPairingExchange(
    source: PairingHandshakeSource,
    secret: ByteArray,
    private val window: PairingWindow,
) : TvPairingExchange {
    private val ownedSecret = secret.copyOf()
    private val handshake: NoiseHandshake = try {
        source.create(NoiseRole.RESPONDER, ownedSecret)
    } catch (failure: Throwable) {
        ownedSecret.fill(0)
        throw failure
    }
    private var closed = false

    override fun respond(first: ByteArray): ByteArray = guard {
        expectEmptyPayload(handshake.readMessage(first))
        handshake.writeMessage(ByteArray(0))
    }

    override fun finish(finalMessage: ByteArray): TvPairingStep = guard {
        expectEmptyPayload(handshake.readMessage(finalMessage))
        val peerStaticKey = handshake.remoteStaticPublicKey()
            ?: throw NoiseException("Noise peer key is unavailable")
        val transport = handshake.toTransport()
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
