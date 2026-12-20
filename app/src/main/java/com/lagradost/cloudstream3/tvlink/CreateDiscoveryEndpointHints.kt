package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** In-memory endpoint hints. Only an authenticated reconnect can establish peer identity. */
internal fun discoveryEndpointHints(maxServices: Int = 8): DiscoveryEndpointHints =
    DefaultDiscoveryEndpointHints(maxServices)

private class DefaultDiscoveryEndpointHints(
    maxServices: Int,
) : DiscoveryEndpointHints {
    private val maxServices = maxServices.also {
        require(it > 0) { "maxServices must be positive" }
    }
    private val lock = Any()
    private val services = LinkedHashMap<String, List<ManualEndpoint>>()
    private val state = MutableStateFlow<List<ManualEndpoint>>(emptyList())
    private var active = false

    override val endpoints: StateFlow<List<ManualEndpoint>> = state

    override fun resolved(serviceId: String, endpoints: List<ManualEndpoint>) {
        synchronized(lock) {
            if (!active) return
            services.remove(serviceId)
            if (endpoints.isNotEmpty()) {
                services[serviceId] = endpoints.distinct()
                while (services.size > maxServices) {
                    val oldest = services.keys.first()
                    services.remove(oldest)
                }
            }
            publishLocked()
        }
    }

    override fun setActive(active: Boolean) {
        synchronized(lock) {
            this.active = active
            if (!active) {
                services.clear()
                publishLocked()
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            services.clear()
            publishLocked()
        }
    }

    private fun publishLocked() {
        val candidates = LinkedHashSet<ManualEndpoint>()
        for (serviceEndpoints in services.values) {
            candidates += serviceEndpoints
        }
        state.value = candidates.toList()
    }
}
