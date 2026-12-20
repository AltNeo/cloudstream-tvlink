package com.lagradost.cloudstream3.lanlink.session

import com.lagradost.cloudstream3.lanlink.noise.NoiseEngineFactory
import com.lagradost.cloudstream3.lanlink.noise.NoiseException
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

class IkReconnectPolicyTest {
    @Test
    fun noise_ik_vector() {
        val fixture = fixture().getValue("snow_published_ik").jsonObject
        val engine = requireNotNull(NoiseEngineFactory.create(text(fixture, "protocol_name")))
        val phoneKey = hex(text(fixture, "init_static"))
        val tvPublic = hex(text(fixture, "init_remote_static"))
        val pinned = PinnedIkReconnect(phoneKey, tvPublic)
        val phone = pinned.newPhoneHandshake(hex(text(fixture, "init_prologue")))
        val tv = engine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(fixture, "resp_prologue")), hex(text(fixture, "resp_static")),
            null, emptyList(), hex(text(fixture, "resp_ephemeral")),
        )
        val messages = fixture.getValue("messages").jsonArray
        val payload0 = hex(text(messages[0].jsonObject, "payload"))
        assertArrayEquals(payload0, tv.readMessage(phone.writeMessage(payload0)))
        val phonePeer = tv.authenticatedInitiatorStaticPublicKeyForLookup()
        assertArrayEquals(publicKey(phoneKey), phonePeer)
        tv.requireRemoteStaticPublicKey(requireNotNull(phonePeer))
        val payload1 = hex(text(messages[1].jsonObject, "payload"))
        assertArrayEquals(payload1, phone.readMessage(tv.writeMessage(payload1)))
        assertArrayEquals(tvPublic, phone.remoteStaticPublicKey())
        assertArrayEquals(phone.handshakeHash(), tv.handshakeHash())
        phone.close()
        tv.close()
        pinned.close()
    }

    @Test
    fun ik_requires_both_pinned_keys() {
        val phonePrivate = syntheticKey(11)
        val tvPrivate = syntheticKey(71)
        val tvPublic = publicKey(tvPrivate)
        val probe = PinnedIkReconnect(phonePrivate, tvPublic)
        probe.newPhoneHandshake(byteArrayOf(4, 5)).close()
        val start = probe.beginPhoneHandshake(byteArrayOf(4, 5))
        val probeTv = requireNotNull(NoiseEngineFactory.create(IK)).newHandshake(
            NoiseRole.RESPONDER, byteArrayOf(4, 5), tvPrivate,
        )
        probeTv.readMessage(start.messageOne)
        val startPeer = probeTv.authenticatedInitiatorStaticPublicKeyForLookup()
        assertArrayEquals(publicKey(phonePrivate), startPeer)
        probeTv.requireRemoteStaticPublicKey(requireNotNull(startPeer))
        start.handshake.readMessage(probeTv.writeMessage(ByteArray(0)))
        assertArrayEquals(tvPublic, start.handshake.remoteStaticPublicKey())
        assertArrayEquals(start.handshake.handshakeHash(), probeTv.handshakeHash())
        start.handshake.close()
        probeTv.close()
        probe.close()
        assertThrows(NoiseException::class.java) { probe.newPhoneHandshake(byteArrayOf(4, 5)) }
        assertThrows(NoiseException::class.java) { probe.beginPhoneHandshake(byteArrayOf(4, 5)) }

        assertThrows(NoiseException::class.java) { PinnedIkReconnect(null, tvPublic) }
        assertThrows(NoiseException::class.java) { PinnedIkReconnect(phonePrivate, null) }
        assertThrows(NoiseException::class.java) { PinnedIkReconnect(phonePrivate, ByteArray(31)) }
        assertThrows(NoiseException::class.java) { PinnedIkReconnect(ByteArray(31), tvPublic) }
        assertThrows(NoiseException::class.java) { PinnedIkReconnect(ByteArray(33), tvPublic) }
        assertThrows(NoiseException::class.java) { PinnedIkReconnect(phonePrivate, ByteArray(33)) }
        com.lagradost.cloudstream3.lanlink.noise.ConstructionCleanupTest.assertReconnectCopiesCleared()

        val phone = PinnedIkReconnect(phonePrivate, tvPublic).newPhoneHandshake(byteArrayOf(4, 5))
        val tv = requireNotNull(NoiseEngineFactory.create(IK)).newHandshake(
            NoiseRole.RESPONDER, byteArrayOf(4, 5), tvPrivate,
        )
        val first = phone.writeMessage(ByteArray(0))
        tv.readMessage(first)
        val phonePeer = tv.authenticatedInitiatorStaticPublicKeyForLookup()
        assertArrayEquals(publicKey(phonePrivate), phonePeer)
        tv.requireRemoteStaticPublicKey(requireNotNull(phonePeer))
        val second = tv.writeMessage(ByteArray(0))
        phone.readMessage(second)
        assertArrayEquals(tvPublic, phone.remoteStaticPublicKey())
        phone.close()
        tv.close()

        val wrongPin = PinnedIkReconnect(phonePrivate, publicKey(syntheticKey(99)))
        val wrongPhone = wrongPin.newPhoneHandshake(byteArrayOf(4, 5))
        val honestTv = requireNotNull(NoiseEngineFactory.create(IK)).newHandshake(
            NoiseRole.RESPONDER, byteArrayOf(4, 5), tvPrivate,
        )
        val wrongFirst = wrongPhone.writeMessage(ByteArray(0))
        assertThrows(NoiseException::class.java) { honestTv.readMessage(wrongFirst) }
        wrongPhone.close()
        honestTv.close()
        wrongPin.close()

        val mutablePrivate = syntheticKey(11)
        val mutablePublic = publicKey(tvPrivate)
        val defensive = PinnedIkReconnect(mutablePrivate, mutablePublic)
        mutablePrivate.fill(0)
        mutablePublic.fill(0)
        val defensivePhone = defensive.newPhoneHandshake(byteArrayOf(4, 5))
        val defensiveTv = requireNotNull(NoiseEngineFactory.create(IK)).newHandshake(
            NoiseRole.RESPONDER, byteArrayOf(4, 5), tvPrivate,
        )
        defensiveTv.readMessage(defensivePhone.writeMessage(ByteArray(0)))
        assertArrayEquals(publicKey(syntheticKey(11)), defensiveTv.authenticatedInitiatorStaticPublicKeyForLookup())
        defensivePhone.close()
        defensiveTv.close()
        defensive.close()
    }

    @Test
    fun session_reestablishes_at_limits() {
        val now = AtomicLong(100L)
        val byAge = IkSessionLifetime { now.get() }
        now.set(100L + IkSessionLifetime.MAX_AGE_MILLIS - 1)
        assertFalse(byAge.needsReconnect())
        now.incrementAndGet()
        assertTrue(byAge.needsReconnect())
        val ageReset = byAge.fresh()
        assertFalse(ageReset.needsReconnect())
        now.addAndGet(IkSessionLifetime.MAX_AGE_MILLIS)
        assertTrue(ageReset.needsReconnect())

        val byCount = IkSessionLifetime { 1_000L }
        assertTrue((1 until IkSessionLifetime.MAX_MESSAGES).all { byCount.recordAuthenticatedMessage() })
        assertFalse(byCount.needsReconnect())
        assertTrue(byCount.recordAuthenticatedMessage())
        assertTrue(byCount.needsReconnect())
        assertFalse(byCount.recordAuthenticatedMessage())
        val fresh = byCount.fresh()
        assertFalse(fresh.needsReconnect())
    }

    private fun fixture(): JsonObject {
        val bytes = File("../design/lanlink/fixtures/noise/noise-independent-vectors.json").readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("f6f3131e549689313886da50322b7ec3930423575b02ea9f6844efe6540c34dd", digest)
        return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    }

    private fun text(value: JsonObject, key: String): String = value.getValue(key).jsonPrimitive.content

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun syntheticKey(seed: Int) = ByteArray(32) { (seed + it).toByte() }

    private fun publicKey(privateKey: ByteArray): ByteArray =
        com.lagradost.cloudstream3.lanlink.internal.bc.crypto.params.X25519PrivateKeyParameters(privateKey)
            .generatePublicKey().encoded

    private companion object {
        const val IK = "Noise_IK_25519_ChaChaPoly_SHA256"
    }
}
