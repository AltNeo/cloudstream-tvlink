package com.lagradost.cloudstream3.tvlink

import java.io.File
import java.security.SecureRandom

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

class TvLinkStateStore(
    @Suppress("UNUSED_PARAMETER") private val directory: File,
    @Suppress("UNUSED_PARAMETER") random: SecureRandom = SecureRandom(),
    @Suppress("UNUSED_PARAMETER") private val onSessionClose: (String) -> Unit = {},
) {
    fun localPublicKey(): ByteArray =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    fun localKeyId(): ByteArray =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    fun peer(deviceId: String): TvLinkPeer? =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    fun peers(): List<TvLinkPeer> =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    fun trustPeer(peer: TvLinkPeer): Unit =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|forget_closes_session")

    fun forgetPeer(deviceId: String): Boolean =
        throw NotImplementedError("TVLINK-RED:forget_closes_session")

    val requiresRepair: Boolean get() =
        throw NotImplementedError("TVLINK-RED:restore_mismatch_requires_repair")

    companion object {
        const val IDENTITY_FILE = "identity.bin"
        const val TRUST_FILE = "trust.bin"
    }
}
