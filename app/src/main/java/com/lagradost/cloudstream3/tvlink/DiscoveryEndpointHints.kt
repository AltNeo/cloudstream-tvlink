package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import kotlinx.coroutines.flow.StateFlow

internal interface DiscoveryEndpointHints {
    val endpoints: StateFlow<List<ManualEndpoint>>
    fun resolved(serviceId: String, endpoints: List<ManualEndpoint>)
    fun setActive(active: Boolean)
    fun clear()
}
