package com.lagradost.cloudstream3.lanlink.pairing

interface PairingInvite {
    val host: String
    val port: Int
    val keyId: ByteArray
    val secret: ByteArray
    val expiresAtMillis: Long
    val name: String
}

interface PairingUriCodec {
    fun encode(invite: PairingInvite): String
    fun parse(value: String, nowMillis: Long): PairingInvite?
}
