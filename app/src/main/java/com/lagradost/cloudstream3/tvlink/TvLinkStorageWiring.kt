package com.lagradost.cloudstream3.tvlink

import android.content.Context
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import java.io.File

internal interface TvLinkReceiverNoise {
    fun createHandshake(
        protocolName: String,
        role: NoiseRole,
        prologue: ByteArray,
        preSharedKeys: List<ByteArray> = emptyList(),
    ): NoiseHandshake
}

internal data class OpenedTvLinkRuntime(
    val state: TvLinkStateContract,
    val noise: TvLinkReceiverNoise,
)

internal fun onTvLinkPeerForgotten(peerId: String) {
    TvLinkReceiverBridge.onPeerForgotten(peerId)
    TvLinkPhoneBridge.onPeerForgotten(peerId)
}

internal fun openTvLinkRuntime(context: Context): OpenedTvLinkRuntime {
    val store = TvLinkStateStore(
        File(context.applicationContext.noBackupFilesDir, "tvlink"),
        onSessionClose = ::onTvLinkPeerForgotten,
    )
    val noise = object : TvLinkReceiverNoise {
        override fun createHandshake(
            protocolName: String,
            role: NoiseRole,
            prologue: ByteArray,
            preSharedKeys: List<ByteArray>,
        ): NoiseHandshake = store.createReceiverHandshake(protocolName, role, prologue, preSharedKeys)
    }
    return OpenedTvLinkRuntime(store, noise)
}

/** Opens TV Link state under the application's no-backup directory. Call off the main thread. */
fun openTvLinkState(context: Context): TvLinkStateContract = openTvLinkRuntime(context).state
