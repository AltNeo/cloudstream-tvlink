package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

@Serializable
data class WireEnvelope(
    val v: Int,
    val seq: Long,
    val re: String? = null,
    val t: String,
    val gen: Long? = null,
    val body: JsonElement,
)

@Serializable
data class Hello(
    val deviceId: String,
    val name: String,
    val appVersion: String,
    val proto: Int,
    val caps: List<String>,
)

@Serializable
data class Bye(val reason: String)

sealed interface WireMessage {
    data class Known(val envelope: WireEnvelope, val payload: Any) : WireMessage
    data object Ignore : WireMessage
    data class VersionMismatch(val bye: Bye) : WireMessage
}

class WireFormatException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

object WireCodec {
    const val ENVELOPE_VERSION = 1
    const val SUPPORTED_PROTOCOL_MAJOR = 1

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    fun helloEnvelope(value: Hello, sequence: Long): WireEnvelope {
        validateHello(value)
        return WireEnvelope(
            v = ENVELOPE_VERSION,
            seq = sequence,
            t = "Hello",
            body = json.encodeToJsonElement(Hello.serializer(), value),
        ).also(::validateEnvelope)
    }

    fun byeEnvelope(value: Bye, sequence: Long): WireEnvelope {
        validateBye(value)
        return WireEnvelope(
            v = ENVELOPE_VERSION,
            seq = sequence,
            t = "Bye",
            body = json.encodeToJsonElement(Bye.serializer(), value),
        ).also(::validateEnvelope)
    }

    fun encode(envelope: WireEnvelope): String {
        validateEnvelope(envelope)
        return json.encodeToString(WireEnvelope.serializer(), envelope)
    }

    fun decode(encoded: String): WireMessage {
        val envelope = try {
            json.decodeFromString(WireEnvelope.serializer(), encoded)
        } catch (error: SerializationException) {
            throw WireFormatException("invalid envelope", error)
        } catch (error: IllegalArgumentException) {
            throw WireFormatException("invalid envelope", error)
        }
        validateEnvelope(envelope)
        if (envelope.v != ENVELOPE_VERSION) {
            return WireMessage.VersionMismatch(Bye(VERSION_MISMATCH_REASON))
        }
        return when (envelope.t) {
            "Hello" -> {
                val hello = decodeBody(Hello.serializer(), envelope.body)
                validateHello(hello)
                if (hello.proto != SUPPORTED_PROTOCOL_MAJOR) {
                    WireMessage.VersionMismatch(Bye(VERSION_MISMATCH_REASON))
                } else {
                    WireMessage.Known(envelope, hello)
                }
            }
            "Bye" -> {
                val bye = decodeBody(Bye.serializer(), envelope.body)
                validateBye(bye)
                WireMessage.Known(envelope, bye)
            }
            else -> WireMessage.Ignore
        }
    }

    private fun validateEnvelope(envelope: WireEnvelope) {
        if (envelope.v < 1 || envelope.seq < 0 || envelope.t.isBlank()
            || (envelope.gen != null && envelope.gen < 0) || envelope.body !is JsonObject) {
            throw WireFormatException("invalid envelope fields")
        }
    }

    private fun validateHello(value: Hello) {
        if (value.deviceId.isBlank() || value.name.isBlank() || value.appVersion.isBlank()
            || value.proto < 1 || value.caps.any(String::isBlank)) {
            throw WireFormatException("invalid Hello fields")
        }
    }

    private fun validateBye(value: Bye) {
        if (value.reason.isBlank()) throw WireFormatException("invalid Bye fields")
    }

    private fun <T> decodeBody(serializer: kotlinx.serialization.KSerializer<T>, body: JsonElement): T =
        try {
            json.decodeFromJsonElement(serializer, body)
        } catch (error: SerializationException) {
            throw WireFormatException("invalid message body", error)
        } catch (error: IllegalArgumentException) {
            throw WireFormatException("invalid message body", error)
        }

    private const val VERSION_MISMATCH_REASON = "version"
}
