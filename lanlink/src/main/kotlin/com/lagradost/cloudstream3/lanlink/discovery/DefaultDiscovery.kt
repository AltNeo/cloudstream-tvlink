package com.lagradost.cloudstream3.lanlink.discovery

object DefaultDiscoveryCandidates : DiscoveryCandidates {
    override fun ordered(cached: ManualEndpoint?, resolved: List<ManualEndpoint>): List<ManualEndpoint> {
        val seen = LinkedHashSet<ManualEndpoint>()
        if (cached != null) seen += cached
        resolved.filterNot(::isIpv6).forEach(seen::add)
        resolved.filter(::isIpv6).forEach(seen::add)
        return seen.toList()
    }

    private fun isIpv6(endpoint: ManualEndpoint): Boolean = endpoint.host.contains(':')
}

class DefaultResolveQueue(
    apiLevel: Int,
    private val startResolve: (String) -> Unit,
) : ResolveQueue {
    private val maxConcurrent = if (apiLevel >= 34) MODERN_MAX_CONCURRENT else SERIAL_MAX_CONCURRENT
    private val pending = ArrayDeque<String>()
    private val active = LinkedHashSet<String>()

    override fun submit(serviceId: String) {
        if (serviceId in active || serviceId in pending) return
        pending.addLast(serviceId)
        startQueued()
    }

    override fun completed(serviceId: String) {
        if (!active.remove(serviceId)) return
        startQueued()
    }

    private fun startQueued() {
        while (active.size < maxConcurrent) {
            val next = pending.removeFirstOrNull() ?: return
            active += next
            startResolve(next)
        }
    }

    companion object {
        private const val SERIAL_MAX_CONCURRENT = 1
        private const val MODERN_MAX_CONCURRENT = 8
    }
}
