package com.lagradost.cloudstream3.tvlink

/** Converts a UI request into a result without retaining a submitted pairing invite. */
internal suspend fun dispatchTvLinkEffect(
    effect: TvLinkUiEffect,
    actions: TvLinkPairingActions,
    nowMillis: () -> Long = System::currentTimeMillis,
): TvLinkUiEvent? = throw NotImplementedError("TVLINK-RED:pairing_effect_parses_uri_and_waits_for_authenticated_result")
