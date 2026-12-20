package com.lagradost.cloudstream3.lanlink.noise

import com.lagradost.cloudstream3.lanlink.internal.bc.math.ec.rfc7748.X25519

object QualifiedIdentityPublicKey : IdentityPublicKeyDeriver {
    override fun publicKey(privateKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_SIZE) { "invalid X25519 private key" }
        return ByteArray(KEY_SIZE).also { X25519.generatePublicKey(privateKey, 0, it, 0) }
    }

    private const val KEY_SIZE = 32
}
