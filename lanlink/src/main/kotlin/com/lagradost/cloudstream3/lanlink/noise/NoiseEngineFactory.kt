package com.lagradost.cloudstream3.lanlink.noise

class NoiseEngine internal constructor(val protocolName: String) {
    @Suppress("UNUSED_PARAMETER")
    fun newHandshake(
        role: NoiseRole,
        prologue: ByteArray,
        localStaticPrivateKey: ByteArray,
        remoteStaticPublicKey: ByteArray? = null,
        preSharedKeys: List<ByteArray> = emptyList(),
    ): NoiseHandshake = throw NotImplementedError("TVLINK-RED:noise_constructor_checks_keys_before_handshake")
}

object NoiseEngineFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(protocolName: String): NoiseEngine? =
        throw NotImplementedError("TVLINK-RED:noise_factory_accepts_only_qualified_protocol_names")
}

enum class NoiseRole { INITIATOR, RESPONDER }
