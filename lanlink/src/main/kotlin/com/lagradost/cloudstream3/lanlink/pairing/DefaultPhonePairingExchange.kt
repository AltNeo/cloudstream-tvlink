package com.lagradost.cloudstream3.lanlink.pairing

class DefaultPhonePairingExchange(
    @Suppress("UNUSED_PARAMETER") source: PairingHandshakeSource,
    @Suppress("UNUSED_PARAMETER") secret: ByteArray,
    @Suppress("UNUSED_PARAMETER") expectedKeyId: ByteArray,
) : PhonePairingExchange {
    override fun firstMessage(): ByteArray = throw NotImplementedError("TVLINK-RED:pairing_exchange_authenticates_both_peers")
    override fun finish(response: ByteArray): PhonePairingStep = throw NotImplementedError("TVLINK-RED:pairing_exchange_authenticates_both_peers")
    override fun close(): Unit = throw NotImplementedError("TVLINK-RED:pairing_exchange_authenticates_both_peers")
}
