package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom

class PairingExchangeTest {
    private val phoneKey = ByteArray(32) { (it + 1).toByte() }
    private val tvKey = ByteArray(32) { (it + 33).toByte() }
    private val tvKeyId = MessageDigest.getInstance("SHA-256")
        .digest(QualifiedIdentityPublicKey.publicKey(tvKey)).copyOfRange(0, 16)

    @Test
    fun pairing_exchange_authenticates_both_peers() {
        val window = PairingWindow(nowMillis = { 1000 }, random = FixedRandom(), monotonicMillis = { 1000 })
        val offer = window.issue()
        val phone = DefaultPhonePairingExchange(source(phoneKey), offer.token, tvKeyId)
        val tv = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val response = tv.respond(phone.firstMessage())
        val phoneStep = phone.finish(response)
        val tvStep = tv.finish(phoneStep.finalMessage)
        assertArrayEquals(QualifiedIdentityPublicKey.publicKey(tvKey), phoneStep.tvStaticKey)
        assertArrayEquals(QualifiedIdentityPublicKey.publicKey(phoneKey), tvStep.phoneStaticKey)
        val acknowledgement = byteArrayOf(1, 2, 3)
        assertArrayEquals(acknowledgement, phoneStep.transport.readMessage(tvStep.transport.writeMessage(acknowledgement)))
        assertNull(window.redeem(offer.token))
        phone.close()
        tv.close()
        phoneStep.transport.close()
        tvStep.transport.close()
    }

    @Test
    fun pairing_exchange_redeems_once() {
        val window = PairingWindow(nowMillis = { 1000 }, random = FixedRandom(), monotonicMillis = { 1000 })
        val offer = window.issue()
        val phone1 = DefaultPhonePairingExchange(source(phoneKey), offer.token, tvKeyId)
        val phone2 = DefaultPhonePairingExchange(source(phoneKey), offer.token, tvKeyId)
        val tv1 = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val tv2 = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val response1 = tv1.respond(phone1.firstMessage())
        val response2 = tv2.respond(phone2.firstMessage())
        val first = phone1.finish(response1)
        val accepted = tv1.finish(first.finalMessage)
        val replay = phone2.finish(response2)
        assertThrows(NoiseException::class.java) { tv2.finish(replay.finalMessage) }
        first.transport.close(); accepted.transport.close(); replay.transport.close()
        phone1.close(); phone2.close(); tv1.close(); tv2.close()
    }

    @Test
    fun pairing_exchange_rejects_wrong_tv_key_id() {
        val window = PairingWindow(nowMillis = { 1000 }, random = FixedRandom(), monotonicMillis = { 1000 })
        val offer = window.issue()
        val wrong = tvKeyId.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val phone = DefaultPhonePairingExchange(source(phoneKey), offer.token, wrong)
        val tv = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val response = tv.respond(phone.firstMessage())
        assertThrows(NoiseException::class.java) { phone.finish(response) }
        phone.close(); tv.close()
    }

    private fun source(key: ByteArray) = PairingHandshakeSource { role: NoiseRole, secret: ByteArray ->
        requireNotNull(NoiseEngineFactory.create("Noise_XXpsk3_25519_ChaChaPoly_SHA256"))
            .newHandshake(role, "TV Link pairing".encodeToByteArray(), key, preSharedKeys = listOf(secret))
    }

    private class FixedRandom : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) { bytes.indices.forEach { bytes[it] = (it + 5).toByte() } }
    }
}
