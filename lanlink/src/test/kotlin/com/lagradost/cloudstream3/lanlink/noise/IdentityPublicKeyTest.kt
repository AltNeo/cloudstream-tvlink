package com.lagradost.cloudstream3.lanlink.noise

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IdentityPublicKeyTest {
    @Test
    fun identity_public_key_matches_rfc_vector() {
        val privateKey = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val original = privateKey.copyOf()
        val expected = hex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        assertArrayEquals(expected, QualifiedIdentityPublicKey.publicKey(privateKey))
        assertArrayEquals(original, privateKey)
    }

    @Test
    fun identity_public_key_rejects_invalid_length() {
        for (size in listOf(0, 31, 33)) {
            assertThrows(IllegalArgumentException::class.java) {
                QualifiedIdentityPublicKey.publicKey(ByteArray(size))
            }
        }
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
