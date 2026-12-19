package com.lagradost.cloudstream3.lanlink.noise

class NoiseHandshake internal constructor(
    protocolName: String,
    private val role: NoiseRole,
    prologue: ByteArray,
    localStaticPrivateKey: ByteArray,
    remoteStaticPublicKey: ByteArray?,
    preSharedKeys: List<ByteArray>,
    ephemeralPrivateKey: ByteArray?,
) {
    private val xx = protocolName == XXPSK3
    private val initiator = role == NoiseRole.INITIATOR
    private val localStaticPrivate = localStaticPrivateKey.copyOf()
    private val remoteStaticPublic = remoteStaticPublicKey?.copyOf()
    private val preSharedKeys = preSharedKeys.map(ByteArray::copyOf)
    private val ephemeralPrivate = ephemeralPrivateKey?.copyOf()
    private var failed = false
    private var remoteKeyVerified = false

    init {
        try {
            require(protocolName == XXPSK3 || protocolName == IK) { "unsupported Noise protocol" }
            require(localStaticPrivateKey.size == KEY_SIZE) { "invalid static key" }
            require(remoteStaticPublic == null || remoteStaticPublic.size == KEY_SIZE) { "invalid remote static key" }
            require(!xx || remoteStaticPublic == null) { "XX does not accept a remote static key" }
            require(preSharedKeys.size == if (xx) 1 else 0) { "invalid PSK count" }
            require(preSharedKeys.all { it.size == KEY_SIZE }) { "invalid PSK length" }
            require(ephemeralPrivate == null || ephemeralPrivate.size == KEY_SIZE) { "invalid ephemeral key" }
            require(!initiator || xx || remoteStaticPublic != null) { "initiator requires responder static key" }
            // Keep construction side-effect free until later handshake slices use the transcript.
            prologue.size
        } catch (failure: NoiseException) {
            clearHandshakeSecrets()
            throw failure
        } catch (failure: Exception) {
            clearHandshakeSecrets()
            throw NoiseException("Noise handshake input rejected", failure)
        }
    }

    fun remoteStaticPublicKey(): ByteArray? {
        if (failed) throw NoiseException("Noise handshake has failed")
        return if (remoteKeyVerified) remoteStaticPublic?.copyOf() else null
    }

    fun close() {
        failed = true
        clearHandshakeSecrets()
    }

    @Suppress("UNUSED_PARAMETER")
    fun writeMessage(payload: ByteArray): ByteArray =
        throw NotImplementedError("TVLINK-RED:noise_xxpsk3_vector|noise_ik_vector|pair_rejects_wrong_psk_and_tv_key")

    @Suppress("UNUSED_PARAMETER")
    fun readMessage(ciphertext: ByteArray): ByteArray =
        throw NotImplementedError("TVLINK-RED:noise_xxpsk3_vector|noise_ik_vector|pair_rejects_wrong_psk_and_tv_key")

    fun handshakeHash(): ByteArray =
        throw NotImplementedError("TVLINK-RED:noise_xxpsk3_vector|noise_ik_vector")

    @Suppress("UNUSED_PARAMETER")
    fun requireRemoteKeyId(kid: ByteArray): Unit =
        throw NotImplementedError("TVLINK-RED:noise_xxpsk3_vector|pair_rejects_wrong_psk_and_tv_key")

    @Suppress("UNUSED_PARAMETER")
    fun requireRemoteStaticPublicKey(expected: ByteArray): ByteArray =
        throw NotImplementedError("TVLINK-RED:noise_ik_vector|pair_rejects_wrong_psk_and_tv_key")

    private fun clearHandshakeSecrets() {
        localStaticPrivate.fill(0)
        preSharedKeys.forEach { it.fill(0) }
        ephemeralPrivate?.fill(0)
        remoteStaticPublic?.fill(0)
        remoteKeyVerified = false
    }

    companion object {
        private const val KEY_SIZE = 32
        private const val XXPSK3 = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        private const val IK = "Noise_IK_25519_ChaChaPoly_SHA256"
    }
}

class NoiseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
