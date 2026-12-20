package com.lagradost.cloudstream3.lanlink.pairing

object DefaultPairingUriCodec : PairingUriCodec {
    override fun encode(invite: PairingInvite): String =
        throw NotImplementedError("TVLINK-RED:pairing_uri_round_trip|pairing_uri_rejects_invalid_or_expired")

    override fun parse(value: String, nowMillis: Long): PairingInvite? =
        throw NotImplementedError("TVLINK-RED:pairing_uri_round_trip|pairing_uri_rejects_invalid_or_expired")
}
