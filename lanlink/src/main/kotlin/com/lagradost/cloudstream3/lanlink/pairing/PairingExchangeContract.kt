package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport

fun interface PairingHandshakeSource {
    fun create(role: NoiseRole, secret: ByteArray): NoiseHandshake
}

data class PhonePairingStep(val finalMessage: ByteArray, val tvStaticKey: ByteArray, val transport: NoiseTransport)
data class TvPairingStep(val phoneStaticKey: ByteArray, val transport: NoiseTransport)

interface PhonePairingExchange : AutoCloseable {
    fun firstMessage(): ByteArray
    fun finish(response: ByteArray): PhonePairingStep
}

interface TvPairingExchange : AutoCloseable {
    fun respond(first: ByteArray): ByteArray
    fun finish(finalMessage: ByteArray): TvPairingStep
}
