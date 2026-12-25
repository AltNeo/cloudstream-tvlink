package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.ui.result.ResultEpisode

/**
 * One shared episode ordering for TV neighbor metadata and phone adjacent resolution:
 * regular seasons in ascending (season, episode) order, then specials (season <= 0); provider
 * order index is only a tie-break for duplicate episode numbers. Null seasons behave as regular
 * season 1 so providers that omit season metadata still order consistently.
 */
internal object TvLinkEpisodeOrder {
    private fun seasonOf(ep: ResultEpisode): Int? = ep.seasonIndex ?: ep.season

    private fun isSpecial(season: Int?): Boolean = season != null && season <= 0

    fun compare(a: ResultEpisode, b: ResultEpisode): Int {
        val aSeason = seasonOf(a)
        val bSeason = seasonOf(b)
        val aSpecial = isSpecial(aSeason)
        val bSpecial = isSpecial(bSeason)
        if (aSpecial != bSpecial) return if (aSpecial) 1 else -1
        val aRank = aSeason ?: 1
        val bRank = bSeason ?: 1
        if (aRank != bRank) return aRank.compareTo(bRank)
        if (a.episode != b.episode) return a.episode.compareTo(b.episode)
        return a.index.compareTo(b.index)
    }
}
