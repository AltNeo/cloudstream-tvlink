package com.lagradost.cloudstream3.tvlink

/** Calls receiver actions synchronously from eligible foreground changes. */
internal fun receiverForeground(
    isMainThread: () -> Boolean,
    startReceiver: () -> Unit,
    invalidatePairingOffer: () -> Unit,
    stopReceiver: () -> Unit,
): ReceiverForeground = throw NotImplementedError("TVLINK-RED:receiver_ready_across_settings")
