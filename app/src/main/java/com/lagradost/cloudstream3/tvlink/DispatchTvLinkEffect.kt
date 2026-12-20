package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.PairingUriCodec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Runs blocking work on ioDispatcher and releases the raw URI reference after dispatch.
 * The immutable String cannot be wiped. Use the wall clock for exp, so TV/phone clock skew applies.
 * Close the parsed invite even if time advances past exp before the pairing action starts.
 */
internal suspend fun dispatchTvLinkEffect(
    effect: TvLinkUiEffect,
    actions: TvLinkPairingActions,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    codec: PairingUriCodec = DefaultPairingUriCodec,
    nowMillis: () -> Long = System::currentTimeMillis,
): TvLinkUiEvent? = throw NotImplementedError("TVLINK-RED:pairing_effect_parses_uri_and_waits_for_authenticated_result")
