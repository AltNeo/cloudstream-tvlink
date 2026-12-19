package com.lagradost.cloudstream3.lanlink.noise

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class NoiseTransportTest {
    @Test
    fun noise_transport_matches_independent_vectors() {
        val root = root()
        val snowXx = root.getValue("snow_generated_xxpsk3").jsonObject
        val snowSeeds = snowXx.getValue("synthetic_input_seeds").jsonObject
        val snowPsk = sequence(snowSeeds.getValue("psk").jsonPrimitive.content.toInt())
        val snowEngine = requireNotNull(NoiseEngineFactory.create(text(snowXx, "protocol_name")))
        val snowInitiator = snowEngine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(snowXx, "prologue_initiator")),
            sequence(snowSeeds.getValue("initiator_static").jsonPrimitive.content.toInt()), null, listOf(snowPsk),
            sequence(snowSeeds.getValue("initiator_ephemeral").jsonPrimitive.content.toInt()),
        )
        val snowResponder = snowEngine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(snowXx, "prologue_responder")),
            sequence(snowSeeds.getValue("responder_static").jsonPrimitive.content.toInt()), null, listOf(snowPsk),
            sequence(snowSeeds.getValue("responder_ephemeral").jsonPrimitive.content.toInt()),
        )
        exchangeHandshake(
            snowInitiator, snowResponder, snowXx.getValue("messages").jsonArray, 0, 2,
            initiatorPin = keyIdForPrivateKey(sequence(snowSeeds.getValue("responder_static").jsonPrimitive.content.toInt())),
        )
        exchangeTransport(snowInitiator, snowResponder, snowXx.getValue("messages").jsonArray, 3, 4)

        val cacophonyXx = root.getValue("cacophony_xxpsk3_published").jsonObject
        val cacophonyXxReplay = root.getValue("snow_reproduced_cacophony_xxpsk3").jsonObject
        val cacophonyPsk = hex(cacophonyXx.getValue("init_psks").jsonArray[0].jsonPrimitive.content)
        val cacophonyEngine = requireNotNull(NoiseEngineFactory.create(text(cacophonyXx, "protocol_name")))
        val cacophonyInitiator = cacophonyEngine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(cacophonyXx, "init_prologue")), hex(text(cacophonyXx, "init_static")),
            null, listOf(cacophonyPsk), hex(text(cacophonyXx, "init_ephemeral")),
        )
        val cacophonyResponder = cacophonyEngine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(cacophonyXx, "resp_prologue")), hex(text(cacophonyXx, "resp_static")),
            null, listOf(cacophonyPsk), hex(text(cacophonyXx, "resp_ephemeral")),
        )
        exchangeHandshake(
            cacophonyInitiator, cacophonyResponder, cacophonyXx.getValue("messages").jsonArray, 0, 2,
            initiatorPin = keyIdForPrivateKey(hex(text(cacophonyXx, "resp_static"))),
        )
        exchangeTransport(
            cacophonyInitiator, cacophonyResponder,
            cacophonyXxReplay.getValue("messages").jsonArray, 3, 5,
        )

        val ik = root.getValue("snow_published_ik").jsonObject
        val ikReplay = root.getValue("snow_reproduced_ik").jsonObject
        val ikEngine = requireNotNull(NoiseEngineFactory.create(text(ik, "protocol_name")))
        val ikInitiator = ikEngine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(ik, "init_prologue")), hex(text(ik, "init_static")),
            hex(text(ik, "init_remote_static")), emptyList(), hex(text(ik, "init_ephemeral")),
        )
        val ikResponder = ikEngine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(ik, "resp_prologue")), hex(text(ik, "resp_static")),
            null, emptyList(), hex(text(ik, "resp_ephemeral")),
        )
        exchangeHandshake(
            ikInitiator, ikResponder, ikReplay.getValue("messages").jsonArray, 0, 1,
            responderPin = publicKey(hex(text(ik, "init_static"))),
        )
        exchangeTransport(ikInitiator, ikResponder, ikReplay.getValue("messages").jsonArray, 2, 3)

        val (senderHandshake, receiverHandshake) = completedXxPair()
        val sender = senderHandshake.toTransport()
        val receiver = receiverHandshake.toTransport()
        val valid = sender.writeMessage(byteArrayOf(7, 8))
        val tampered = valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(NoiseException::class.java) { receiver.readMessage(tampered) }
        assertThrows(NoiseException::class.java) { receiver.readMessage(valid) }

        val (replaySenderHandshake, replayReceiverHandshake) = completedXxPair()
        val replaySender = replaySenderHandshake.toTransport()
        val replayReceiver = replayReceiverHandshake.toTransport()
        val first = replaySender.writeMessage(byteArrayOf(9))
        assertArrayEquals(byteArrayOf(9), replayReceiver.readMessage(first))
        assertThrows(NoiseException::class.java) { replayReceiver.readMessage(first) }
    }

    @Test
    fun noise_transport_rejects_reserved_nonce() {
        val key = ByteArray(32) { 7 }
        val controlSender = NoiseTransport(key.copyOf(), key.copyOf())
        val controlReceiver = NoiseTransport(key.copyOf(), key.copyOf())
        assertArrayEquals(byteArrayOf(1), controlReceiver.readMessage(controlSender.writeMessage(byteArrayOf(1))))
        val sender = NoiseTransport(key.copyOf(), key.copyOf())
        val writeNonce = sender.javaClass.getDeclaredField("writeNonce").also { it.isAccessible = true }
        writeNonce.setLong(sender, -1L)
        assertThrows(NoiseException::class.java) { sender.writeMessage(byteArrayOf(3)) }
        assertEquals(-1L, writeNonce.getLong(sender))
        assertThrows(NoiseException::class.java) { sender.writeMessage(byteArrayOf(4)) }

        val receiver = NoiseTransport(key.copyOf(), key.copyOf())
        val readNonce = receiver.javaClass.getDeclaredField("readNonce").also { it.isAccessible = true }
        readNonce.setLong(receiver, -1L)
        assertThrows(NoiseException::class.java) { receiver.readMessage(ByteArray(32)) }
        assertEquals(-1L, readNonce.getLong(receiver))
    }

    @Test
    fun noise_clears_owned_secrets() {
        completedXxPair().first.toTransport().close()
        val snow = root().getValue("snow_generated_xxpsk3").jsonObject
        val seeds = snow.getValue("synthetic_input_seeds").jsonObject
        val psk = sequence(seeds.getValue("psk").jsonPrimitive.content.toInt())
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
        val xxMessages = snow.getValue("messages").jsonArray
        responder.readMessage(initiator.writeMessage(hex(text(xxMessages[0].jsonObject, "payload"))))
        assertThrows(IllegalStateException::class.java) { responder.toTransport() }
        initiator.readMessage(responder.writeMessage(hex(text(xxMessages[1].jsonObject, "payload"))))
        assertThrows(IllegalStateException::class.java) { initiator.toTransport() }

        val ik = root().getValue("snow_published_ik").jsonObject
        val ikEngine = requireNotNull(NoiseEngineFactory.create(text(ik, "protocol_name")))
        val ikInitiator = ikEngine.newHandshakeForTest(
            NoiseRole.INITIATOR, hex(text(ik, "init_prologue")), hex(text(ik, "init_static")),
            hex(text(ik, "init_remote_static")), emptyList(), hex(text(ik, "init_ephemeral")),
        )
        val ikResponder = ikEngine.newHandshakeForTest(
            NoiseRole.RESPONDER, hex(text(ik, "resp_prologue")), hex(text(ik, "resp_static")),
            null, emptyList(), hex(text(ik, "resp_ephemeral")),
        )
        ikResponder.readMessage(ikInitiator.writeMessage(hex(text(ik.getValue("messages").jsonArray[0].jsonObject, "payload"))))
        assertThrows(IllegalStateException::class.java) { ikResponder.toTransport() }

        val (successfulHandshake, _) = completedXxPair()
        val transport = successfulHandshake.toTransport()
        assertTrue("split must clear owned handshake key material", successfulHandshake.ownedKeyMaterialClearedForTest())
        assertThrows(NoiseException::class.java) { successfulHandshake.toTransport() }
        transport.close()
        assertTrue("close must clear both transport keys", transport.ownedKeysClearedForTest())
        assertThrows(NoiseException::class.java) { transport.writeMessage(byteArrayOf(1)) }
        assertThrows(NoiseException::class.java) { transport.readMessage(ByteArray(1)) }

        val failedHandshake = responder
        initiator.requireRemoteKeyId(keyIdForPrivateKey(sequence(seeds.getValue("responder_static").jsonPrimitive.content.toInt())))
        val third = initiator.writeMessage(hex(text(xxMessages[2].jsonObject, "payload")))
        val tampered = third.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(NoiseException::class.java) { failedHandshake.readMessage(tampered) }
        assertTrue(
            "failed handshake must clear owned key material and transcript",
            failedHandshake.ownedKeyMaterialClearedForTest(includeTranscript = true),
        )

        val (closedHandshake, _) = completedXxPair()
        closedHandshake.close()
        assertTrue("closed handshake must clear owned key material and transcript", closedHandshake.ownedKeyMaterialClearedForTest(includeTranscript = true))
        assertThrows(NoiseException::class.java) { closedHandshake.toTransport() }
        assertThrows(NoiseException::class.java) { closedHandshake.writeMessage(byteArrayOf(1)) }

        val source = ByteArray(32) { (it + 1).toByte() }
        val temporary = PskHashTemporary(source.copyOf())
        var mixed = ByteArray(0)
        temporary.mixInto { mixed = it.copyOf() }
        assertArrayEquals(source, mixed)
        assertTrue("PSK hash temporary must be cleared after mixing", temporary.isClearedForTest())
    }

    private fun completedXxPair(): Pair<NoiseHandshake, NoiseHandshake> {
        val snow = root().getValue("snow_generated_xxpsk3").jsonObject
        val seeds = snow.getValue("synthetic_input_seeds").jsonObject
        val psk = sequence(seeds.getValue("psk").jsonPrimitive.content.toInt())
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
        exchangeHandshake(
            initiator, responder, snow.getValue("messages").jsonArray, 0, 2,
            initiatorPin = keyIdForPrivateKey(sequence(seeds.getValue("responder_static").jsonPrimitive.content.toInt())),
        )
        return initiator to responder
    }

    private fun exchangeHandshake(
        initiator: NoiseHandshake,
        responder: NoiseHandshake,
        messages: JsonArray,
        first: Int,
        last: Int,
        responderPin: ByteArray? = null,
        initiatorPin: ByteArray? = null,
    ) {
        for (index in first..last) {
            if (index == last && responderPin != null) responder.requireRemoteStaticPublicKey(responderPin)
            if (index == last && initiatorPin != null) initiator.requireRemoteKeyId(initiatorPin)
            val message = messages[index].jsonObject
            val initiatorToResponder = direction(message) ?: (index % 2 == first % 2)
            val sender = if (initiatorToResponder) initiator else responder
            val receiver = if (initiatorToResponder) responder else initiator
            val payload = hex(text(message, "payload"))
            val ciphertext = sender.writeMessage(payload)
            assertArrayEquals(hex(text(message, "ciphertext")), ciphertext)
            assertArrayEquals(payload, receiver.readMessage(ciphertext))
        }
    }

    private fun exchangeTransport(
        initiator: NoiseHandshake,
        responder: NoiseHandshake,
        messages: JsonArray,
        first: Int,
        last: Int,
    ) {
        val initiatorTransport = initiator.toTransport()
        val responderTransport = responder.toTransport()
        assertThrows(NoiseException::class.java) { initiator.toTransport() }
        for (index in first..last) {
            val message = messages[index].jsonObject
            val initiatorToResponder = requireNotNull(direction(message))
            val sender = if (initiatorToResponder) initiatorTransport else responderTransport
            val receiver = if (initiatorToResponder) responderTransport else initiatorTransport
            val payload = hex(text(message, "payload"))
            val ciphertext = sender.writeMessage(payload)
            assertArrayEquals(hex(text(message, "ciphertext")), ciphertext)
            assertArrayEquals(payload, receiver.readMessage(ciphertext))
        }
    }

    private fun direction(value: JsonObject): Boolean? =
        value["direction"]?.jsonPrimitive?.content?.let { it == "initiator_to_responder" }

    private fun root(): JsonObject {
        val bytes = File("../design/lanlink/fixtures/noise/noise-independent-vectors.json").readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("f6f3131e549689313886da50322b7ec3930423575b02ea9f6844efe6540c34dd", digest)
        return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    }

    private fun text(value: JsonObject, key: String): String = value.getValue(key).jsonPrimitive.content

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun publicKey(privateKey: ByteArray): ByteArray = ByteArray(32).also {
        com.lagradost.cloudstream3.lanlink.internal.bc.math.ec.rfc7748.X25519.generatePublicKey(privateKey, 0, it, 0)
    }

    private fun keyIdForPrivateKey(privateKey: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(publicKey(privateKey)).copyOfRange(0, 16)

    private fun sequence(seed: Int): ByteArray = ByteArray(32) { (seed + it).toByte() }
}
