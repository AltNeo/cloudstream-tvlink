package com.lagradost.cloudstream3.tvlink

import androidx.lifecycle.Lifecycle
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

/** Binds foreground browsing to the phone's lifecycle and current trusted peer count. */
internal fun bindAppDiscovery(
    lifecycle: Lifecycle,
    apiLevel: Int,
    operations: NsdOperations,
    onResolved: (String, List<ManualEndpoint>) -> Unit,
): AppDiscovery = throw NotImplementedError("TVLINK-RED:app_discovery_wires_foreground_and_paired_peers")
