package com.lagradost.cloudstream3.tvlink

import java.io.File
import java.security.SecureRandom

class TvLinkStateStore(
    @Suppress("UNUSED_PARAMETER") private val directory: File,
    @Suppress("UNUSED_PARAMETER") random: SecureRandom = SecureRandom(),
    @Suppress("UNUSED_PARAMETER") private val onSessionClose: (String) -> Unit = {},
) : TvLinkStateContract {
    override fun localPublicKey(): ByteArray =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    override fun localKeyId(): ByteArray =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    override fun peer(deviceId: String): TvLinkPeer? =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    override fun peers(): List<TvLinkPeer> =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|restore_mismatch_requires_repair")

    override fun trustPeer(peer: TvLinkPeer): Unit =
        throw NotImplementedError("TVLINK-RED:trust_survives_relaunch|forget_closes_session")

    override fun forgetPeer(deviceId: String): Boolean =
        throw NotImplementedError("TVLINK-RED:forget_closes_session")

    override val requiresRepair: Boolean get() =
        throw NotImplementedError("TVLINK-RED:restore_mismatch_requires_repair")

    companion object {
        const val IDENTITY_FILE = "identity.bin"
        const val TRUST_FILE = "trust.bin"
    }
}
