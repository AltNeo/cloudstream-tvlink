package com.lagradost.cloudstream3.tvlink

/** Calls receiver actions synchronously from eligible foreground changes. */
internal fun receiverForeground(
    startReceiver: () -> Unit,
    invalidatePairingOffer: () -> Unit,
    stopReceiver: () -> Unit,
): ReceiverForeground = throw NotImplementedError("TVLINK-RED:receiver_start_requires_authorized_foreground_host")
