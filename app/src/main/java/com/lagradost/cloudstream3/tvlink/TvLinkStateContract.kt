package com.lagradost.cloudstream3.tvlink

data class TvLinkPeer(
    val deviceId: String,
    val name: String,
    val staticPublicKey: ByteArray,
    val endpoint: String? = null,
    val grants: Set<String> = DEFAULT_GRANTS,
) {
    companion object {
        val DEFAULT_GRANTS = setOf("play", "control", "sync", "extSuggest")
    }
}

interface TvLinkStateContract {
    fun localPublicKey(): ByteArray
    fun localKeyId(): ByteArray
    fun peer(deviceId: String): TvLinkPeer?
    fun peers(): List<TvLinkPeer>
    fun trustPeer(peer: TvLinkPeer)
    fun forgetPeer(deviceId: String): Boolean
    val requiresRepair: Boolean
}

object TvLinkStateLimits {
    const val MAX_PEERS = 4096
    const val MAX_GRANTS = 64
    const val ID_NAME_BYTES = 256
    const val ENDPOINT_BYTES = 1024
    const val GRANT_BYTES = 256
    const val TRUST_FILE_BYTES = 60 + MAX_PEERS * (
        4 + ID_NAME_BYTES + 4 + ID_NAME_BYTES + 4 + 32 + 1 + 4 + ENDPOINT_BYTES + 4 +
            MAX_GRANTS * (4 + GRANT_BYTES)
        )
}
