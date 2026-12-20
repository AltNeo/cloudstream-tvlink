package com.lagradost.cloudstream3.tvlink

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/** Platform calls used by the Android NSD implementation, including its real callbacks. */
internal interface FrameworkNsdDriver {
    fun acquireMulticastLock()
    fun releaseMulticastLock()
    fun discover(serviceType: String, listener: NsdManager.DiscoveryListener)
    fun stopDiscovery(listener: NsdManager.DiscoveryListener)
    fun resolve(info: NsdServiceInfo, listener: NsdManager.ResolveListener)
    fun stopResolution(listener: NsdManager.ResolveListener)
}
