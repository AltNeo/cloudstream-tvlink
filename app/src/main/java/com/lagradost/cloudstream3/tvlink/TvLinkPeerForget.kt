package com.lagradost.cloudstream3.tvlink

/** Fail closed before trust deletion; a failed approval deletion must never report Forget success. */
internal fun forgetTvPeer(
    peerId: String,
    fence: (String) -> Unit,
    forgetBinding: (String) -> Boolean,
    forgetTrust: (String) -> Boolean,
): Boolean = try {
    fence(peerId)
    forgetBinding(peerId) && forgetTrust(peerId)
} catch (_: Exception) {
    false
}
