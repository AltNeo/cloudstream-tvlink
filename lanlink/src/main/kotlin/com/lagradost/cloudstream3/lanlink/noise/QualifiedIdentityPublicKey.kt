package com.lagradost.cloudstream3.lanlink.noise

object QualifiedIdentityPublicKey : IdentityPublicKeyDeriver {
    override fun publicKey(privateKey: ByteArray): ByteArray =
        throw NotImplementedError("TVLINK-RED:identity_public_key_matches_rfc_vector|identity_public_key_rejects_invalid_length")
}
