package com.lagradost.cloudstream3.lanlink.pairing

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.noise.QualifiedIdentityPublicKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val copies = listOf(ownedBytes(phone, "ownedSecret"), ownedBytes(phone, "ownedKeyId"), ownedBytes(tv, "ownedSecret"))
        val response = tv.respond(phone.firstMessage())
        val phoneStep = phone.finish(response)
        val tvStep = tv.finish(phoneStep.finalMessage)
        assertTrue(copies.all { bytes -> bytes.all { it == 0.toByte() } })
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
        val copies = listOf(ownedBytes(phone, "ownedSecret"), ownedBytes(phone, "ownedKeyId"))
        val tv = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val response = tv.respond(phone.firstMessage())
        assertThrows(NoiseException::class.java) { phone.finish(response) }
        assertTrue(copies.all { bytes -> bytes.all { it == 0.toByte() } })
        phone.close(); tv.close()
    }

    @Test
    fun pairing_exchange_rejects_different_secrets() {
        val window = PairingWindow(nowMillis = { 1000 }, random = FixedRandom(), monotonicMillis = { 1000 })
        val offer = window.issue()
        val wrong = offer.token.also { it[0] = (it[0].toInt() xor 1).toByte() }
        val phone = DefaultPhonePairingExchange(source(phoneKey), wrong, tvKeyId)
        val tv = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val response = tv.respond(phone.firstMessage())
        val final = phone.finish(response)
        assertThrows(NoiseException::class.java) { tv.finish(final.finalMessage) }
        final.transport.close()
        phone.close(); tv.close()
    }

    @Test
    fun tv_rejects_expired_offer_before_reading_first_message() {
        var clock = 1000L
        val window = PairingWindow(nowMillis = { clock }, random = FixedRandom(), monotonicMillis = { clock })
        val offer = window.issue()
        val phone = DefaultPhonePairingExchange(source(phoneKey), offer.token, tvKeyId)
        val tv = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val first = phone.firstMessage()
        clock += 300_000
        assertThrows(NoiseException::class.java) { tv.respond(first) }
        phone.close(); tv.close()
    }

    @Test
    fun tv_rejects_expiry_between_response_and_finish() {
        var clock = 1000L
        val window = PairingWindow(nowMillis = { clock }, random = FixedRandom(), monotonicMillis = { clock })
        val offer = window.issue()
        val phone = DefaultPhonePairingExchange(source(phoneKey), offer.token, tvKeyId)
        val tv = DefaultTvPairingExchange(source(tvKey), offer.token, window)
        val final = phone.finish(tv.respond(phone.firstMessage()))
        clock += 300_000
        assertThrows(NoiseException::class.java) { tv.finish(final.finalMessage) }
        final.transport.close(); phone.close(); tv.close()
    }

    @Test
    fun tv_closes_transport_when_redeem_fails() {
        var clock = 1000L
        val window = PairingWindow(nowMillis = { clock }, random = FixedRandom(), monotonicMillis = { clock })
        val offer = window.issue()
        var captured: NoiseTransport? = null
        val split: (NoiseHandshake) -> NoiseTransport = { handshake ->
            handshake.toTransport().also { captured = it }
        }
        val constructor = DefaultTvPairingExchange::class.java.getDeclaredConstructor(
            PairingHandshakeSource::class.java, ByteArray::class.java, PairingWindow::class.java, Function1::class.java,
        ).also { it.isAccessible = true }
        val tv = constructor.newInstance(source(tvKey), offer.token, window, split)
        val phone = DefaultPhonePairingExchange(source(phoneKey), offer.token, tvKeyId)
        val final = phone.finish(tv.respond(phone.firstMessage()))
        clock += 300_000
        assertThrows(NoiseException::class.java) { tv.finish(final.finalMessage) }
        assertTrue(captured != null && captured!!.ownedKeysClearedForTest())
        assertThrows(NoiseException::class.java) { captured!!.writeMessage(byteArrayOf(1)) }
        final.transport.close(); phone.close(); tv.close()
    }

    @Test
    fun pairing_exchange_clears_owned_copies_after_close_and_failure() {
        val secret = ByteArray(32) { 7 }
        val kid = tvKeyId.copyOf()
        val phone = DefaultPhonePairingExchange(source(phoneKey), secret, kid)
        val phoneSecret = ownedBytes(phone, "ownedSecret")
        val phoneKid = ownedBytes(phone, "ownedKeyId")
        phone.close()
        assertTrue(phoneSecret.all { it == 0.toByte() })
        assertTrue(phoneKid.all { it == 0.toByte() })
        val window = PairingWindow(nowMillis = { 1000 }, random = FixedRandom(), monotonicMillis = { 1000 })
        val tv = DefaultTvPairingExchange(source(tvKey), secret, window)
        val tvSecret = ownedBytes(tv, "ownedSecret")
        assertThrows(NoiseException::class.java) { tv.respond(ByteArray(0)) }
        assertTrue(tvSecret.all { it == 0.toByte() })
        val secondTv = DefaultTvPairingExchange(source(tvKey), secret, window)
        val secondSecret = ownedBytes(secondTv, "ownedSecret")
        secondTv.close()
        assertTrue(secondSecret.all { it == 0.toByte() })
        assertTrue(secret.all { it == 7.toByte() })
    }

    private fun ownedBytes(instance: Any, field: String): ByteArray =
        instance.javaClass.getDeclaredField(field).also { it.isAccessible = true }.get(instance) as ByteArray

    private fun source(key: ByteArray) = PairingHandshakeSource { role: NoiseRole, secret: ByteArray ->
        requireNotNull(NoiseEngineFactory.create("Noise_XXpsk3_25519_ChaChaPoly_SHA256"))
            .newHandshake(role, "TV Link pairing".encodeToByteArray(), key, preSharedKeys = listOf(secret))
    }

    private class FixedRandom : SecureRandom() {
        override fun nextBytes(bytes: ByteArray) { bytes.indices.forEach { bytes[it] = (it + 5).toByte() } }
    }
}
