package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import org.junit.Assert.assertEquals
import org.junit.Test

class DiscoveryEndpointHintsTest {
    @Test
    fun discovery_hints_replace_and_deduplicate_resolutions() {
        val hints = discoveryEndpointHints()
        val tv = ManualEndpoint("192.0.2.3", 46910)
        val updated = ManualEndpoint("192.0.2.4", 46910)
        hints.resolved("Living Room TV", listOf(tv, tv))
        hints.resolved("Den TV", listOf(tv))
        assertEquals(listOf(tv), hints.endpoints.value)

        hints.resolved("Living Room TV", listOf(updated))
        assertEquals(setOf(updated, tv), hints.endpoints.value.toSet())
        hints.resolved("Den TV", emptyList())
        assertEquals(listOf(updated), hints.endpoints.value)
        hints.clear()
        assertEquals(emptyList<ManualEndpoint>(), hints.endpoints.value)
    }

    @Test
    fun discovery_hints_evict_old_services_when_bound_is_reached() {
        val hints = discoveryEndpointHints(maxServices = 2)
        val first = ManualEndpoint("192.0.2.3", 46910)
        val renewed = ManualEndpoint("192.0.2.4", 46910)
        val other = ManualEndpoint("192.0.2.5", 46910)
        val newcomer = ManualEndpoint("192.0.2.6", 46910)
        hints.resolved("Living Room TV", listOf(first))
        hints.resolved("Den TV", listOf(other))
        hints.resolved("Living Room TV", listOf(renewed))
        hints.resolved("Kitchen TV", listOf(newcomer))
        assertEquals(setOf(renewed, newcomer), hints.endpoints.value.toSet())
    }
}
