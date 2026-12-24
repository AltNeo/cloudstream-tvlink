package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.pairing.DefaultPairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.PairingUriCodec
import com.lagradost.cloudstream3.lanlink.pairing.isPairingUriExpiryAcceptable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
): TvLinkUiEvent? = withContext(ioDispatcher) {
    when (effect) {
        is TvLinkUiEffect.RequestQr -> {
            val payload = actions.issueQr()
            if (payload == null) {
                TvLinkUiEvent.QrIssueFailed(effect.generation)
            } else {
                TvLinkUiEvent.QrIssued(effect.generation, payload)
            }
        }

        is TvLinkUiEffect.PairUri -> {
            val now = nowMillis()
            val invite = codec.parse(effect.uri, now)
            if (invite == null) {
                val failure = if (codec.isExpired(effect.uri, nowMillis())) {
                    TvLinkPairingFailure.CODE_EXPIRED
                } else {
                    TvLinkPairingFailure.OTHER
                }
                TvLinkUiEvent.PairingFinished(null, failure)
            } else {
                try {
                    if (!isPairingUriExpiryAcceptable(invite.expiresAtMillis, nowMillis())) {
                        TvLinkUiEvent.PairingFinished(null, TvLinkPairingFailure.CODE_EXPIRED)
                    } else {
                        when (val outcome = actions.pairDetailed(invite)) {
                            is TvLinkPairingOutcome.Success -> TvLinkUiEvent.PairingFinished(outcome.peerId)
                            is TvLinkPairingOutcome.Failed ->
                                TvLinkUiEvent.PairingFinished(null, outcome.failure)
                        }
                    }
                } finally {
                    invite.close()
                }
            }
        }

        is TvLinkUiEffect.Reconnect -> {
            val ready = actions.reconnect(effect.peerId, effect.endpoint)
            TvLinkUiEvent.ReconnectFinished(ready)
        }

        // Handled by TvLinkUiController, which owns the saved-peer actions.
        is TvLinkUiEffect.ReconnectSaved,
        is TvLinkUiEffect.ForgetPeer,
        TvLinkUiEffect.InvalidateOffer,
        -> null
    }
}
