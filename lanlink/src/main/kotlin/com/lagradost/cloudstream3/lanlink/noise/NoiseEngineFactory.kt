package com.lagradost.cloudstream3.lanlink.noise

/** A Noise protocol selection that has passed the product's allowlist. */
class NoiseEngine internal constructor(val protocolName: String) {
    fun newHandshake(
        role: NoiseRole,
        prologue: ByteArray,
        localStaticPrivateKey: ByteArray,
        remoteStaticPublicKey: ByteArray? = null,
        preSharedKeys: List<ByteArray> = emptyList(),
    ): NoiseHandshake = constructHandshake {
        NoiseHandshake(protocolName, role, prologue, localStaticPrivateKey, remoteStaticPublicKey, preSharedKeys, null)
    }

    internal fun newHandshakeForTest(
        role: NoiseRole,
        prologue: ByteArray,
        localStaticPrivateKey: ByteArray,
        remoteStaticPublicKey: ByteArray? = null,
        preSharedKeys: List<ByteArray> = emptyList(),
        ephemeralPrivateKey: ByteArray,
    ): NoiseHandshake = constructHandshake {
        NoiseHandshake(protocolName, role, prologue, localStaticPrivateKey, remoteStaticPublicKey, preSharedKeys, ephemeralPrivateKey)
    }
}

private inline fun constructHandshake(create: () -> NoiseHandshake): NoiseHandshake = try {
    create()
} catch (failure: NoiseException) {
    throw failure
} catch (failure: Exception) {
    throw NoiseException("Noise handshake input rejected", failure)
}

object NoiseEngineFactory {
    private val supportedProtocols = setOf(
        "Noise_XXpsk3_25519_ChaChaPoly_SHA256",
        "Noise_IK_25519_ChaChaPoly_SHA256",
    )

    fun create(protocolName: String): NoiseEngine? =
        if (protocolName in supportedProtocols) NoiseEngine(protocolName) else null
}

enum class NoiseRole { INITIATOR, RESPONDER }
