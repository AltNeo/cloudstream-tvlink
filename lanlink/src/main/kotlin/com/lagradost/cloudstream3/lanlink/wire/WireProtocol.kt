package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.json.JsonElement

data class WireEnvelope(
    val v: Int,
    val seq: Long,
    val re: String? = null,
    val t: String,
    val gen: Long? = null,
    val body: JsonElement,
)

data class Hello(
    val deviceId: String,
    val name: String,
    val appVersion: String,
    val proto: Int,
    val caps: List<String>,
)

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

    @Suppress("UNUSED_PARAMETER")
    fun helloEnvelope(value: Hello, sequence: Long): WireEnvelope =
        throw NotImplementedError("TVLINK-RED:wire_hello_bye_round_trip")

    @Suppress("UNUSED_PARAMETER")
    fun byeEnvelope(value: Bye, sequence: Long): WireEnvelope =
        throw NotImplementedError("TVLINK-RED:wire_hello_bye_round_trip")

    @Suppress("UNUSED_PARAMETER")
    fun encode(envelope: WireEnvelope): String =
        throw NotImplementedError("TVLINK-RED:wire_hello_bye_round_trip|wire_unknown_type_and_major_mismatch")

    @Suppress("UNUSED_PARAMETER")
    fun decode(encoded: String): WireMessage =
        throw NotImplementedError("TVLINK-RED:wire_hello_bye_round_trip|wire_unknown_type_and_major_mismatch|wire_rejects_malformed_envelope")
}
