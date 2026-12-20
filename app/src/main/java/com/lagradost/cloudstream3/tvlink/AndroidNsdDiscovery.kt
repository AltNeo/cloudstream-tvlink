package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

class AndroidNsdDiscovery(
    @Suppress("UNUSED_PARAMETER") apiLevel: Int,
    @Suppress("UNUSED_PARAMETER") operations: NsdOperations,
    @Suppress("UNUSED_PARAMETER") onResolved: (String, List<ManualEndpoint>) -> Unit,
) : DiscoveryPlatform {
    override fun acquireMulticastLock(): Unit = throw NotImplementedError("TVLINK-RED:android_nsd_browses_and_resolves")
    override fun startBrowse(): Unit = throw NotImplementedError("TVLINK-RED:android_nsd_browses_and_resolves")
    override fun stopBrowse(): Unit = throw NotImplementedError("TVLINK-RED:android_nsd_discards_late_results")
    override fun releaseMulticastLock(): Unit = throw NotImplementedError("TVLINK-RED:android_nsd_discards_late_results")
}
