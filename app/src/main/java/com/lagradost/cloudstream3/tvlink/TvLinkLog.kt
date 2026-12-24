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

/** Fixed-code pairing diagnostics: stage + code only; never addresses, keys, names, tokens or messages. */
internal object TvLinkPairingLog {
    private fun safeCode(code: String): String =
        code.takeIf { it.matches(Regex("[A-Za-z0-9_$]+")) } ?: "Exception"

    fun phone(stage: String, code: String = "failed") {
        TvLinkLog.log("pairing role=phone stage=$stage code=${safeCode(code)}")
    }

    fun tv(stage: String, code: String = "failed") {
        TvLinkLog.log("pairing role=tv stage=$stage code=${safeCode(code)}")
    }
}
