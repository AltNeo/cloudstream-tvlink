package com.lagradost.cloudstream3.tvlink

import android.util.Log

/** Single diagnostic tag for receiver start/attach/stop. Messages carry no peer, address or key data. */
internal object TvLinkLog {
    const val TAG = "TvLinkRecv"

    @Volatile
    var sink: (String) -> Unit = { Log.i(TAG, it) }

    fun log(message: String) {
        try {
            sink(message)
        } catch (_: Throwable) {
            // Logging must never affect the receiver lifecycle.
        }
    }
}
