package com.lagradost.cloudstream3.lanlink.noise

interface IdentityPublicKeyDeriver {
    fun publicKey(privateKey: ByteArray): ByteArray
}
