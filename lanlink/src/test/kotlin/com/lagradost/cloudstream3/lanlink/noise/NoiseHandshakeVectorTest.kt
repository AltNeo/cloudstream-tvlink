package com.lagradost.cloudstream3.lanlink.noise

import com.lagradost.cloudstream3.lanlink.internal.bc.math.ec.rfc7748.X25519
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class NoiseHandshakeVectorTest {
    @Test
    fun noise_xxpsk3_vector() {
        verifyXxpsk3(snowGeneratedXx())
        val published = root().getValue("cacophony_xxpsk3_published").jsonObject
        verifyXxpsk3(published)
    }

    @Test
    fun noise_ik_vector() {
        val published = root().getValue("snow_published_ik").jsonObject
        val replay = root().getValue("snow_reproduced_ik").jsonObject
        val initiatorStatic = hex(text(published, "init_static"))
        val engine = requireNotNull(NoiseEngineFactory.create(text(published, "protocol_name")))
        val initiator = engine.newHandshakeForTest(
            NoiseRole.INITIATOR,
            hex(text(published, "init_prologue")),
            initiatorStatic,
            hex(text(published, "init_remote_static")),
            emptyList(),
            hex(text(published, "init_ephemeral")),
        )
        val responder = engine.newHandshakeForTest(
            NoiseRole.RESPONDER,
            hex(text(published, "resp_prologue")),
            hex(text(published, "resp_static")),
            null,
            emptyList(),
            hex(text(published, "resp_ephemeral")),
        )
        val messages = published.getValue("messages").jsonArray
        exchangeHandshake(initiator, responder, messages, 0, 1, responderPin = publicKey(initiatorStatic))
        val expectedHash = hex(text(replay, "handshake_hash"))
        assertArrayEquals(expectedHash, initiator.handshakeHash())
        assertArrayEquals(expectedHash, responder.handshakeHash())

        val cacophony = root().getValue("cacophony_ik_published").jsonObject
        val cacophonyEngine = requireNotNull(NoiseEngineFactory.create(text(cacophony, "protocol_name")))
        val cacophonyInitiator = cacophonyEngine.newHandshakeForTest(
            NoiseRole.INITIATOR,
            hex(text(cacophony, "init_prologue")),
            hex(text(cacophony, "init_static")),
            hex(text(cacophony, "init_remote_static")),
            emptyList(),
            hex(text(cacophony, "init_ephemeral")),
        )
        val cacophonyResponder = cacophonyEngine.newHandshakeForTest(
            NoiseRole.RESPONDER,
            hex(text(cacophony, "resp_prologue")),
            hex(text(cacophony, "resp_static")),
            null,
            emptyList(),
            hex(text(cacophony, "resp_ephemeral")),
        )
        exchangeHandshake(
            cacophonyInitiator,
            cacophonyResponder,
            cacophony.getValue("messages").jsonArray,
            0,
            1,
            responderPin = publicKey(hex(text(cacophony, "init_static"))),
        )
        assertArrayEquals(hex(text(cacophony, "handshake_hash")), cacophonyInitiator.handshakeHash())
        assertArrayEquals(hex(text(cacophony, "handshake_hash")), cacophonyResponder.handshakeHash())
    }

    @Test
    fun pair_rejects_wrong_psk_and_tv_key() {
        val snow = snowGeneratedXx()
        val seeds = snow.getValue("synthetic_input_seeds").jsonObject
        val correctPsk = sequence(seeds.getValue("psk").jsonPrimitive.content.toInt())
        val wrongPsk = correctPsk.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val engine = requireNotNull(NoiseEngineFactory.create(text(snow, "protocol_name")))
        val initiator = engine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(snow, "prologue_initiator")),
            sequence(seeds.getValue("initiator_static").jsonPrimitive.content.toInt()), null, listOf(wrongPsk),
            sequence(seeds.getValue("initiator_ephemeral").jsonPrimitive.content.toInt()),
        )
        val responder = engine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(snow, "prologue_responder")),
            sequence(seeds.getValue("responder_static").jsonPrimitive.content.toInt()), null, listOf(correctPsk),
            sequence(seeds.getValue("responder_ephemeral").jsonPrimitive.content.toInt()),
        )
        val messages = snow.getValue("messages").jsonArray
        responder.readMessage(initiator.writeMessage(hex(text(messages[0].jsonObject, "payload"))))
        initiator.readMessage(responder.writeMessage(hex(text(messages[1].jsonObject, "payload"))))
        initiator.requireRemoteKeyId(keyIdForPrivateKey(sequence(seeds.getValue("responder_static").jsonPrimitive.content.toInt())))
        val third = initiator.writeMessage(hex(text(messages[2].jsonObject, "payload")))
        assertThrows(NoiseException::class.java) { responder.readMessage(third) }

        val kidPair = xxPairAfterSecondMessage(correctPsk)
        val correctKid = keyIdForPrivateKey(sequence(seeds.getValue("responder_static").jsonPrimitive.content.toInt()))
        val wrongKid = correctKid.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(NoiseException::class.java) { kidPair.first.requireRemoteKeyId(wrongKid) }
        assertThrows(NoiseException::class.java) {
            kidPair.first.writeMessage(hex(text(messages[2].jsonObject, "payload")))
        }

        val ik = root().getValue("snow_published_ik").jsonObject
        val ikEngine = requireNotNull(NoiseEngineFactory.create(text(ik, "protocol_name")))
        val wrongTvKey = hex(text(ik, "init_remote_static")).also { it[0] = (it[0].toInt() xor 1).toByte() }
        val ikInitiator = ikEngine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(ik, "init_prologue")), hex(text(ik, "init_static")), wrongTvKey,
            emptyList(), hex(text(ik, "init_ephemeral")),
        )
        val ikResponder = ikEngine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(ik, "resp_prologue")), hex(text(ik, "resp_static")), null,
            emptyList(), hex(text(ik, "resp_ephemeral")),
        )
        val first = ikInitiator.writeMessage(hex(text(ik.getValue("messages").jsonArray[0].jsonObject, "payload")))
        assertThrows(NoiseException::class.java) { ikResponder.readMessage(first) }

        val ikPin = root().getValue("snow_published_ik").jsonObject
        val pinEngine = requireNotNull(NoiseEngineFactory.create(text(ikPin, "protocol_name")))
        val initiatorStatic = hex(text(ikPin, "init_static"))
        val pinnedInitiator = pinEngine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(ikPin, "init_prologue")), initiatorStatic,
            hex(text(ikPin, "init_remote_static")), emptyList(), hex(text(ikPin, "init_ephemeral")),
        )
        val pinnedResponder = pinEngine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(ikPin, "resp_prologue")), hex(text(ikPin, "resp_static")), null,
            emptyList(), hex(text(ikPin, "resp_ephemeral")),
        )
        val ikMessages = ikPin.getValue("messages").jsonArray
        pinnedResponder.readMessage(
            pinnedInitiator.writeMessage(hex(text(ikMessages[0].jsonObject, "payload"))),
        )
        val wrongInitiator = publicKey(initiatorStatic).also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(NoiseException::class.java) { pinnedResponder.requireRemoteStaticPublicKey(wrongInitiator) }
        assertThrows(NoiseException::class.java) {
            pinnedResponder.writeMessage(hex(text(ikMessages[1].jsonObject, "payload")))
        }
    }

    private fun xxPairAfterSecondMessage(psk: ByteArray): Pair<NoiseHandshake, NoiseHandshake> {
        val snow = snowGeneratedXx()
        val seeds = snow.getValue("synthetic_input_seeds").jsonObject
        val engine = requireNotNull(NoiseEngineFactory.create(text(snow, "protocol_name")))
        val initiator = engine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(snow, "prologue_initiator")),
            sequence(seeds.getValue("initiator_static").jsonPrimitive.content.toInt()), null, listOf(psk),
            sequence(seeds.getValue("initiator_ephemeral").jsonPrimitive.content.toInt()),
        )
        val responder = engine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(snow, "prologue_responder")),
            sequence(seeds.getValue("responder_static").jsonPrimitive.content.toInt()), null, listOf(psk),
            sequence(seeds.getValue("responder_ephemeral").jsonPrimitive.content.toInt()),
        )
        val messages = snow.getValue("messages").jsonArray
        responder.readMessage(initiator.writeMessage(hex(text(messages[0].jsonObject, "payload"))))
        initiator.readMessage(responder.writeMessage(hex(text(messages[1].jsonObject, "payload"))))
        return initiator to responder
    }

    private fun verifyXxpsk3(fixture: JsonObject) {
        val engine = requireNotNull(NoiseEngineFactory.create(text(fixture, "protocol_name")))
        val seeds = fixture["synthetic_input_seeds"]?.jsonObject
        val initiatorStatic = seeds?.let { sequence(it.getValue("initiator_static").jsonPrimitive.content.toInt()) }
            ?: hex(text(fixture, "init_static"))
        val initiatorEphemeral = seeds?.let { sequence(it.getValue("initiator_ephemeral").jsonPrimitive.content.toInt()) }
            ?: hex(text(fixture, "init_ephemeral"))
        val responderStatic = seeds?.let { sequence(it.getValue("responder_static").jsonPrimitive.content.toInt()) }
            ?: hex(text(fixture, "resp_static"))
        val responderEphemeral = seeds?.let { sequence(it.getValue("responder_ephemeral").jsonPrimitive.content.toInt()) }
            ?: hex(text(fixture, "resp_ephemeral"))
        val psk = seeds?.let { sequence(it.getValue("psk").jsonPrimitive.content.toInt()) }
            ?: hex(fixture.getValue("init_psks").jsonArray[0].jsonPrimitive.content)
        val initiatorPrologue = if (seeds != null) "prologue_initiator" else "init_prologue"
        val responderPrologue = if (seeds != null) "prologue_responder" else "resp_prologue"
        val initiator = engine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(fixture, initiatorPrologue)), initiatorStatic, null, listOf(psk), initiatorEphemeral,
        )
        val responder = engine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(fixture, responderPrologue)), responderStatic, null, listOf(psk), responderEphemeral,
        )
        val messages = fixture.getValue("messages").jsonArray
        exchangeHandshake(initiator, responder, messages, 0, 2, initiatorPin = keyIdForPrivateKey(responderStatic))
        assertArrayEquals(hex(text(fixture, "handshake_hash")), initiator.handshakeHash())
        assertArrayEquals(hex(text(fixture, "handshake_hash")), responder.handshakeHash())
    }

    private fun exchangeHandshake(
        initiator: NoiseHandshake,
        responder: NoiseHandshake,
        messages: List<kotlinx.serialization.json.JsonElement>,
        first: Int,
        last: Int,
        responderPin: ByteArray? = null,
        initiatorPin: ByteArray? = null,
    ) {
        for (index in first..last) {
            if (index == last && responderPin != null) responder.requireRemoteStaticPublicKey(responderPin)
            if (index == last && initiatorPin != null) initiator.requireRemoteKeyId(initiatorPin)
            val message = messages[index].jsonObject
            val sender = if (index % 2 == first % 2) initiator else responder
            val receiver = if (index % 2 == first % 2) responder else initiator
            val payload = hex(text(message, "payload"))
            val ciphertext = sender.writeMessage(payload)
            assertArrayEquals(hex(text(message, "ciphertext")), ciphertext)
            assertArrayEquals(payload, receiver.readMessage(ciphertext))
        }
    }

    private fun snowGeneratedXx(): JsonObject = root().getValue("snow_generated_xxpsk3").jsonObject

    private fun root(): JsonObject {
        val bytes = File("../design/lanlink/fixtures/noise/noise-independent-vectors.json").readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("f6f3131e549689313886da50322b7ec3930423575b02ea9f6844efe6540c34dd", digest)
        return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    }

    private fun text(value: JsonObject, key: String): String = value.getValue(key).jsonPrimitive.content

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun publicKey(privateKey: ByteArray): ByteArray = ByteArray(32).also {
        X25519.generatePublicKey(privateKey, 0, it, 0)
    }

    private fun keyIdForPrivateKey(privateKey: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(publicKey(privateKey)).copyOfRange(0, 16)

    private fun sequence(seed: Int): ByteArray = ByteArray(32) { (seed + it).toByte() }
}
