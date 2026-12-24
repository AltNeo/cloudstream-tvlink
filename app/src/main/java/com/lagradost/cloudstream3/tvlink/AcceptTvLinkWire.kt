package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.pairing.TvPairingExchange
import com.lagradost.cloudstream3.lanlink.wire.Hello
import com.lagradost.cloudstream3.lanlink.wire.WireCodec

/** Owns the exchange. On success, transfer the live negotiated transport to the caller. */
internal fun acceptTvLinkPairing(
    socket: TvLinkSocket,
    exchange: TvPairingExchange,
    admit: (authenticatedStatic: ByteArray) -> Hello?,
): NoiseTransport? = acceptTvLinkPairing(socket, exchange, takeQuietly(socket), admit)

internal fun acceptTvLinkPairing(
    socket: TvLinkSocket,
    exchange: TvPairingExchange,
    first: ByteArray?,
    admit: (authenticatedStatic: ByteArray) -> Hello?,
): NoiseTransport? {
    var transport: NoiseTransport? = null
    var accepted = false
    try {
        if (first == null) { TvLinkPairingLog.tv("timeout", "no_first"); return null }
        val response = exchange.respond(first)
        socket.send(response)
        val finalMessage = socket.take() ?: run { TvLinkPairingLog.tv("timeout", "no_final"); return null }
        val step = exchange.finish(finalMessage)
        transport = step.transport
        val hello = admit(step.phoneStaticKey) ?: run { TvLinkPairingLog.tv("trust_rejected", "admit"); return null }
        val acknowledgement = sealHello(step.transport, hello)
        socket.send(acknowledgement)
        socket.completeHandshake()
        val live = step.transport
        transport = null
        accepted = true
        return live
    } catch (_: Exception) {
        TvLinkPairingLog.tv("handshake_failed", "exception")
        return null
    } finally {
        transport?.close()
        exchange.close()
        if (!accepted) closeQuietly(socket)
    }
}

/** Owns the responder handshake and requires authorization for the authenticated pinned key. */
internal fun acceptTvLinkReconnect(
    socket: TvLinkSocket,
    handshake: NoiseHandshake,
    admit: (authenticatedStatic: ByteArray) -> Hello?,
): NoiseTransport? = acceptTvLinkReconnect(socket, handshake, takeQuietly(socket), admit)

internal fun acceptTvLinkReconnect(
    socket: TvLinkSocket,
    handshake: NoiseHandshake,
    first: ByteArray?,
    admit: (authenticatedStatic: ByteArray) -> Hello?,
): NoiseTransport? {
    var transport: NoiseTransport? = null
    var accepted = false
    try {
        if (first == null) return null
        if (handshake.readMessage(first).isNotEmpty()) return null
        val authenticated = handshake.authenticatedInitiatorStaticPublicKeyForLookup() ?: return null
        val hello = admit(authenticated) ?: return null
        handshake.requireRemoteStaticPublicKey(authenticated)
        socket.send(handshake.writeMessage(ByteArray(0)))
        val negotiated = handshake.toTransport()
        transport = negotiated
        val acknowledgement = sealHello(negotiated, hello)
        socket.send(acknowledgement)
        socket.completeHandshake()
        transport = null
        accepted = true
        return negotiated
    } catch (_: Exception) {
        return null
    } finally {
        transport?.close()
        handshake.close()
        if (!accepted) closeQuietly(socket)
    }
}

private fun sealHello(transport: NoiseTransport, hello: Hello): ByteArray {
    val encoded = WireCodec.encode(WireCodec.helloEnvelope(hello, 0L))
    return transport.writeMessage(encoded.toByteArray(Charsets.UTF_8))
}

private fun takeQuietly(socket: TvLinkSocket): ByteArray? = try {
    socket.take()
} catch (_: Exception) {
    null
}

private fun closeQuietly(socket: TvLinkSocket) {
    try {
        socket.close()
    } catch (_: Exception) {
        // Cleanup is best effort; the rejection outcome is returned to the caller.
    }
}
