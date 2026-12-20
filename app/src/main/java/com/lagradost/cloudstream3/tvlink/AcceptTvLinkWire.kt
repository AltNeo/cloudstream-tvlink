package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseTransport
import com.lagradost.cloudstream3.lanlink.pairing.TvPairingExchange
import com.lagradost.cloudstream3.lanlink.wire.Hello

/** Owns the exchange. On success, transfer the live negotiated transport to the caller. */
internal fun acceptTvLinkPairing(
    socket: TvLinkSocket,
    exchange: TvPairingExchange,
    admit: (authenticatedStatic: ByteArray) -> Hello?,
): NoiseTransport? = throw NotImplementedError("TVLINK-RED:receiver_accepts_authorized_xxpsk3_peer_over_tcp")

/** Owns the responder handshake and requires authorization for the authenticated pinned key. */
internal fun acceptTvLinkReconnect(
    socket: TvLinkSocket,
    handshake: NoiseHandshake,
    admit: (authenticatedStatic: ByteArray) -> Hello?,
): NoiseTransport? = throw NotImplementedError("TVLINK-RED:receiver_accepts_pinned_ik_peer_over_tcp")
