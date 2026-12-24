package com.lagradost.cloudstream3.lanlink.remote

import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand

enum class TvPlayerCommandDecision { ACCEPTED, STALE_GENERATION, DUPLICATE_ID }

/**
 * Bounded per-live-generation duplicate id cache for TV commands. A new player generation
 * invalidates both the cache and every command targeting an older generation.
 */
class TvPlayerCommandGate(private val maxIdsPerGeneration: Int = 64) {
    private var generation: String? = null
    private val seen = LinkedHashSet<String>()

    fun observeGeneration(currentGeneration: String?) {
        if (currentGeneration == generation) return
        generation = currentGeneration
        seen.clear()
    }

    fun decide(currentGeneration: String?, command: PlayerCommand): TvPlayerCommandDecision =
        decide(currentGeneration, command.id, command.playerGen)

    fun decide(
        currentGeneration: String?,
        commandId: String,
        commandGeneration: String,
    ): TvPlayerCommandDecision {
        if (currentGeneration == null) return TvPlayerCommandDecision.STALE_GENERATION
        observeGeneration(currentGeneration)
        if (commandGeneration != currentGeneration) return TvPlayerCommandDecision.STALE_GENERATION
        if (!seen.add(commandId)) return TvPlayerCommandDecision.DUPLICATE_ID
        while (seen.size > maxIdsPerGeneration.coerceAtLeast(1)) {
            val oldest = seen.first()
            seen.remove(oldest)
        }
        return TvPlayerCommandDecision.ACCEPTED
    }
}
