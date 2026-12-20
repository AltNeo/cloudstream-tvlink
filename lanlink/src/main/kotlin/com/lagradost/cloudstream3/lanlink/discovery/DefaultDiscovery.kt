package com.lagradost.cloudstream3.lanlink.discovery

object DefaultDiscoveryCandidates : DiscoveryCandidates {
    override fun ordered(cached: ManualEndpoint?, resolved: List<ManualEndpoint>): List<ManualEndpoint> =
        throw NotImplementedError("TVLINK-RED:discovery_cached_endpoint_fallback|nsd_prefers_ipv4")
}

class DefaultResolveQueue(
    @Suppress("UNUSED_PARAMETER") apiLevel: Int,
    @Suppress("UNUSED_PARAMETER") startResolve: (String) -> Unit,
) : ResolveQueue {
    override fun submit(serviceId: String) = throw NotImplementedError("TVLINK-RED:nsd_serial_resolves_pre34")
    override fun completed(serviceId: String) = throw NotImplementedError("TVLINK-RED:nsd_serial_resolves_pre34")
}
