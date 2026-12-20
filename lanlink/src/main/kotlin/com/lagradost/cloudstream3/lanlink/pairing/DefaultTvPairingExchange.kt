package com.lagradost.cloudstream3.lanlink.pairing

class DefaultTvPairingExchange(
    @Suppress("UNUSED_PARAMETER") source: PairingHandshakeSource,
    @Suppress("UNUSED_PARAMETER") secret: ByteArray,
    @Suppress("UNUSED_PARAMETER") window: PairingWindow,
) : TvPairingExchange {
    override fun respond(first: ByteArray): ByteArray = throw NotImplementedError("TVLINK-RED:pairing_exchange_authenticates_both_peers")
    override fun finish(finalMessage: ByteArray): TvPairingStep = throw NotImplementedError("TVLINK-RED:pairing_exchange_redeems_once")
    override fun close(): Unit = throw NotImplementedError("TVLINK-RED:pairing_exchange_redeems_once")
}
