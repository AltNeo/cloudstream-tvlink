package com.lagradost.cloudstream3.tvlink.cw

import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResultCode
import com.lagradost.cloudstream3.tvlink.BindingConsentText

internal object ContinueWatchingText {
    const val MISSING_EXTENSION = "Your phone doesn't have the extension for this title"
    const val EPISODE_NOT_FOUND = "Couldn't find this episode on your phone"
    const val NO_ANSWER =
        "Your phone didn't answer. Open CloudStream on your phone and try again."
    const val NO_PHONE = "Open CloudStream on your phone to keep watching"
    const val CANCEL = "Cancel"

    fun asking(phoneName: String): String {
        val safe = phoneName.trim().takeIf { it.isNotEmpty() }
            ?.let { BindingConsentText.clean(it, "Phone") }
            ?: "Phone"
        return "Asking $safe to open this…"
    }

    fun forResult(code: ContinueWatchingResultCode): String = when (code) {
        ContinueWatchingResultCode.missing_extension -> MISSING_EXTENSION
        ContinueWatchingResultCode.episode_not_found -> EPISODE_NOT_FOUND
        ContinueWatchingResultCode.resolve_failed -> NO_ANSWER
    }
}
