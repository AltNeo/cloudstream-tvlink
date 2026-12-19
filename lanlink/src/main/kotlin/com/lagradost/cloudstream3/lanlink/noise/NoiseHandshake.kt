package com.lagradost.cloudstream3.lanlink.noise

class NoiseHandshake internal constructor() {
    fun remoteStaticPublicKey(): ByteArray? =
        throw NotImplementedError("TVLINK-RED:noise_constructor_checks_keys_before_handshake")

    fun close(): Unit =
        throw NotImplementedError("TVLINK-RED:noise_constructor_checks_keys_before_handshake")
}

class NoiseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
