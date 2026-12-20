package com.lagradost.cloudstream3.tvlink

object DefaultTvLinkUiReducer : TvLinkUiReducer {
    override fun reduce(state: TvLinkUiState, event: TvLinkUiEvent): TvLinkUiUpdate =
        throw NotImplementedError("TVLINK-RED:tv_pairing_qr_state|phone_pairing_requires_success|manual_connect_requires_saved_peer")
}
