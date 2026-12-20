package com.lagradost.cloudstream3.tvlink

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FrameworkNsdLifecycleTest {
    @Test
    fun framework_nsd_stale_failure_keeps_current_session() {
        val driver = RecordingDriver()
        val operations = frameworkNsdOperations(driver)
        operations.acquireMulticastLock()
        operations.startBrowse(SERVICE_TYPE) {}
        val previous = driver.discovery
        operations.stopBrowse()
        operations.releaseMulticastLock()
        operations.acquireMulticastLock()
        operations.startBrowse(SERVICE_TYPE) {}
        val service = NsdServiceInfo().apply { serviceName = "Living Room TV" }
        driver.discovery.onServiceFound(service)

        var completed = false
        operations.resolve(service.serviceName) { completed = true }
        previous.onStartDiscoveryFailed(SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        driver.resolution.onResolveFailed(service, NsdManager.FAILURE_INTERNAL_ERROR)

        assertTrue(completed)
        assertEquals(1, driver.multicastReleases)
        assertEquals(0, driver.resolutionStops)
        operations.stopBrowse()
        operations.releaseMulticastLock()
        assertEquals(2, driver.multicastReleases)
    }

    @Test
    fun framework_nsd_current_async_start_failure_releases_multicast() {
        val driver = RecordingDriver()
        val operations = frameworkNsdOperations(driver)
        operations.acquireMulticastLock()
        operations.startBrowse(SERVICE_TYPE) {}
        driver.discovery.onStartDiscoveryFailed(SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        assertEquals(1, driver.multicastReleases)
        operations.stopBrowse()
        operations.releaseMulticastLock()
        assertEquals(1, driver.multicastReleases)
    }

    @Test
    fun framework_nsd_old_cleanup_cannot_release_newly_acquired_multicast() {
        val driver = RecordingDriver()
        val operations = frameworkNsdOperations(driver)
        operations.acquireMulticastLock()
        operations.startBrowse(SERVICE_TYPE) {}
        val previous = driver.discovery
        val service = NsdServiceInfo().apply { serviceName = "Living Room TV" }
        previous.onServiceFound(service)
        operations.resolve(service.serviceName) {}

        driver.duringResolutionStop = {
            operations.releaseMulticastLock()
            operations.acquireMulticastLock()
            operations.startBrowse(SERVICE_TYPE) {}
        }
        previous.onStartDiscoveryFailed(SERVICE_TYPE, NsdManager.FAILURE_INTERNAL_ERROR)
        assertEquals(1, driver.multicastReleases)

        operations.stopBrowse()
        operations.releaseMulticastLock()
        assertEquals(2, driver.multicastReleases)
    }

    private class RecordingDriver : FrameworkNsdDriver {
        lateinit var discovery: NsdManager.DiscoveryListener
        lateinit var resolution: NsdManager.ResolveListener
        var multicastReleases = 0
        var resolutionStops = 0
        var duringResolutionStop: () -> Unit = {}

        override fun acquireMulticastLock() = Unit
        override fun releaseMulticastLock() { multicastReleases++ }
        override fun discover(serviceType: String, listener: NsdManager.DiscoveryListener) {
            discovery = listener
        }
        override fun stopDiscovery(listener: NsdManager.DiscoveryListener) = Unit
        override fun resolve(info: NsdServiceInfo, listener: NsdManager.ResolveListener) {
            resolution = listener
        }
        override fun stopResolution(listener: NsdManager.ResolveListener) {
            resolutionStops++
            duringResolutionStop()
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_cstvlink._tcp"
    }
}
