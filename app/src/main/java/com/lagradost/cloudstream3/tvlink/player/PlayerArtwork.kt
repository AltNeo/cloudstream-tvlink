package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode

/** TV-side poster metadata extraction; URL/headers stay local and never reach the remote wire. */
internal object PlayerArtwork {
    data class Metadata(
        val url: String?,
        val headers: Map<String, String>? = null,
    ) {
        override fun toString(): String =
            "PlayerArtwork.Metadata(hasUrl=${!url.isNullOrBlank()}, headerCount=${headers?.size ?: 0})"
    }

    fun metadata(meta: Any?, response: LoadResponse?): Metadata? {
        val episode = meta as? ResultEpisode
        val url = episode?.poster?.takeIf { it.isNotBlank() }
            ?: response?.posterUrl?.takeIf { it.isNotBlank() }
            ?: response?.logoUrl?.takeIf { it.isNotBlank() }
            ?: return null
        return Metadata(url, response?.posterHeaders)
    }
}
