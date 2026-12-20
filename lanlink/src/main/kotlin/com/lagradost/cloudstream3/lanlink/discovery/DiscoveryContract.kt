package com.lagradost.cloudstream3.lanlink.discovery

interface DiscoveryCandidates {
    fun ordered(cached: ManualEndpoint?, resolved: List<ManualEndpoint>): List<ManualEndpoint>
}

interface ResolveQueue {
    fun submit(serviceId: String)
    fun completed(serviceId: String)
}
