package com.lagradost.cloudstream3.lanlink.discovery

import org.junit.Assert.assertEquals
import org.junit.Test

class DiscoveryTest {
    @Test
    fun nsd_modern_resolves_are_bounded() {
        val started = mutableListOf<String>()
        val queue = DefaultResolveQueue(34) { started += it }
        (1..9).forEach { queue.submit("service-$it") }
        assertEquals((1..8).map { "service-$it" }, started)
        queue.completed("unknown")
        assertEquals(8, started.size)
        queue.completed("service-1")
        queue.completed("service-1")
        assertEquals((1..9).map { "service-$it" }, started)
    }

    @Test
    fun discovery_cached_endpoint_fallback() {
        val cached = ManualEndpoint("192.0.2.1", 46910)
        val replacement = ManualEndpoint("192.0.2.2", 46910)
        assertEquals(listOf(cached, replacement), DefaultDiscoveryCandidates.ordered(cached, listOf(replacement, cached)))
        assertEquals(listOf(replacement), DefaultDiscoveryCandidates.ordered(null, listOf(replacement)))
        assertEquals(listOf(cached), DefaultDiscoveryCandidates.ordered(cached, emptyList()))
    }

    @Test
    fun nsd_prefers_ipv4() {
        val v6 = ManualEndpoint("2001:db8::1", 46910)
        val v4 = ManualEndpoint("198.51.100.1", 46910)
        assertEquals(listOf(v4, v6), DefaultDiscoveryCandidates.ordered(null, listOf(v6, v4)))
        assertEquals(listOf(v6, v4), DefaultDiscoveryCandidates.ordered(v6, listOf(v4, v6)))
    }

    @Test
    fun nsd_serial_resolves_pre34() {
        val started = mutableListOf<String>()
        val queue = DefaultResolveQueue(33) { started += it }
        queue.submit("one")
        queue.submit("two")
        queue.submit("three")
        assertEquals(listOf("one"), started)
        queue.completed("two")
        assertEquals(listOf("one"), started)
        queue.completed("one")
        queue.completed("one")
        assertEquals(listOf("one", "two"), started)
        queue.completed("two")
        assertEquals(listOf("one", "two", "three"), started)

        val modernStarted = mutableListOf<String>()
        val modern = DefaultResolveQueue(34) { modernStarted += it }
        modern.submit("one")
        modern.submit("two")
        assertEquals(listOf("one", "two"), modernStarted)
    }
}
