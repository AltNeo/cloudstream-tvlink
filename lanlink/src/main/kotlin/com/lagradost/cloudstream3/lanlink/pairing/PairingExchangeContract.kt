package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole

fun interface PairingHandshakeSource {
    fun create(role: NoiseRole, secret: ByteArray): NoiseHandshake
}

data class PhonePairingStep(val finalMessage: ByteArray, val tvStaticKey: ByteArray)

interface PhonePairingExchange : AutoCloseable {
    fun firstMessage(): ByteArray
    fun finish(response: ByteArray): PhonePairingStep
}

interface TvPairingExchange : AutoCloseable {
    fun respond(first: ByteArray): ByteArray
    fun finish(finalMessage: ByteArray): ByteArray
}
