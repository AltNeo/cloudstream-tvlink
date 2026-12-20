package com.lagradost.cloudstream3.lanlink.noise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NoiseConstructionTest {
    @Test
    fun incomplete_handshake_hash_reports_noise_exception() = withIncompleteHandshake {
        assertThrows(NoiseException::class.java) { it.handshakeHash() }
    }

    @Test
    fun incomplete_handshake_split_reports_noise_exception() = withIncompleteHandshake {
        assertThrows(NoiseException::class.java) { it.toTransport() }
    }

    private fun withIncompleteHandshake(block: (NoiseHandshake) -> Unit) {
        val engine = NoiseEngine(XX)
        val handshake = engine.newHandshake(
            NoiseRole.INITIATOR, ByteArray(0), ByteArray(32) { 1 },
            preSharedKeys = listOf(ByteArray(32) { 2 }),
        )
        try {
            block(handshake)
        } finally {
            handshake.close()
        }
    }

    @Test
    fun noise_factory_accepts_only_qualified_protocol_names() {
        for (name in listOf(XX, IK)) {
            assertEquals(name, NoiseEngineFactory.create(name)?.protocolName)
        }
        for (name in listOf(
            "Noise_XX_25519_ChaChaPoly_SHA256",
            "Noise_XXpsk3_25519_AESGCM_SHA256",
            "Noise_IX_25519_ChaChaPoly_SHA256",
            "noise_xxpsk3_25519_ChaChaPoly_SHA256",
            " Noise_XXpsk3_25519_ChaChaPoly_SHA256",
            "Noise_XXpsk3_25519_ChaChaPoly_SHA256 ",
            "",
            "Noise_XXpsk2_25519_ChaChaPoly_SHA256",
        )) {
            assertNull(NoiseEngineFactory.create(name))
        }
    }

    @Test
    fun noise_constructor_checks_keys_before_handshake() {
        val xx = NoiseEngine(XX)
        val ik = NoiseEngine(IK)
        val static = ByteArray(32) { (it + 1).toByte() }
        val pairingSecret = ByteArray(32) { (it + 32).toByte() }
        val peer = ByteArray(32) { (it + 64).toByte() }
        val prologue = "TV Link synthetic fixture".encodeToByteArray()

        val valid = listOf(
            xx.newHandshake(NoiseRole.INITIATOR, prologue, static, preSharedKeys = listOf(pairingSecret)),
            ik.newHandshake(NoiseRole.INITIATOR, prologue, static, remoteStaticPublicKey = peer),
            ik.newHandshake(NoiseRole.RESPONDER, prologue, static),
        )
        for (handshake in valid) {
            try {
                assertNull("Peer key stays private before authentication completes", handshake.remoteStaticPublicKey())
            } finally {
                handshake.close()
            }
        }

        assertThrows(NoiseException::class.java) { xx.newHandshake(NoiseRole.INITIATOR, prologue, static) }
        assertThrows(NoiseException::class.java) {
            xx.newHandshake(NoiseRole.INITIATOR, prologue, static, preSharedKeys = listOf(ByteArray(31)))
        }
        assertThrows(NoiseException::class.java) {
            xx.newHandshake(NoiseRole.INITIATOR, prologue, static, preSharedKeys = listOf(ByteArray(33)))
        }
        assertThrows(NoiseException::class.java) {
            xx.newHandshake(NoiseRole.INITIATOR, prologue, static, preSharedKeys = listOf(pairingSecret, pairingSecret))
        }
        assertThrows(NoiseException::class.java) {
            xx.newHandshake(NoiseRole.INITIATOR, prologue, ByteArray(31), preSharedKeys = listOf(pairingSecret))
        }
        assertThrows(NoiseException::class.java) {
            xx.newHandshake(NoiseRole.INITIATOR, prologue, ByteArray(33), preSharedKeys = listOf(pairingSecret))
        }
        assertThrows(NoiseException::class.java) {
            xx.newHandshake(NoiseRole.INITIATOR, prologue, static, peer, listOf(pairingSecret))
        }
        assertThrows(NoiseException::class.java) { ik.newHandshake(NoiseRole.INITIATOR, prologue, static) }
        assertThrows(NoiseException::class.java) {
            ik.newHandshake(NoiseRole.INITIATOR, prologue, static, ByteArray(31))
        }
        assertThrows(NoiseException::class.java) {
            ik.newHandshake(NoiseRole.INITIATOR, prologue, static, ByteArray(33))
        }
        assertThrows(NoiseException::class.java) {
            ik.newHandshake(NoiseRole.INITIATOR, prologue, ByteArray(31), peer)
        }
        assertThrows(NoiseException::class.java) {
            ik.newHandshake(NoiseRole.INITIATOR, prologue, static, peer, listOf(pairingSecret))
        }
        assertThrows(NoiseException::class.java) { ik.newHandshake(NoiseRole.RESPONDER, prologue, ByteArray(31)) }
        assertThrows(NoiseException::class.java) { ik.newHandshake(NoiseRole.RESPONDER, prologue, ByteArray(33)) }
        assertThrows(NoiseException::class.java) {
            ik.newHandshake(NoiseRole.RESPONDER, prologue, static, preSharedKeys = listOf(pairingSecret))
        }
    }

    private companion object {
        const val XX = "Noise_XXpsk3_25519_ChaChaPoly_SHA256"
        const val IK = "Noise_IK_25519_ChaChaPoly_SHA256"
    }
}
