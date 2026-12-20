package com.lagradost.cloudstream3.tvlink

/** In-memory endpoint hints. Only an authenticated reconnect can establish peer identity. */
internal fun discoveryEndpointHints(maxServices: Int = 8): DiscoveryEndpointHints =
    throw NotImplementedError("TVLINK-RED:discovery_hints_replace_and_deduplicate_resolutions")
