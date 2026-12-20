package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

interface NsdOperations {
    fun acquireMulticastLock()
    fun releaseMulticastLock()
    fun startBrowse(serviceType: String, onFound: (String) -> Unit)
    fun stopBrowse()
    fun resolve(serviceId: String, onResult: (List<ManualEndpoint>) -> Unit)
}
