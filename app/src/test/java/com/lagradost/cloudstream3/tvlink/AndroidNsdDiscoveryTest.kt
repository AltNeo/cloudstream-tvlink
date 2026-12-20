package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidNsdDiscoveryTest {
    @Test
    fun android_nsd_browses_and_resolves() {
        val operations = FakeNsd()
        val received = mutableListOf<Pair<String, List<ManualEndpoint>>>()
        val discovery = AndroidNsdDiscovery(33, operations) { id, addresses -> received += id to addresses }
        discovery.acquireMulticastLock()
        discovery.startBrowse()
        assertEquals("_cstvlink._tcp", operations.serviceType)
        operations.found!!("Living Room TV")
        assertEquals(listOf("Living Room TV"), operations.resolving)
        val ipv6 = ManualEndpoint("2001:db8::1", 46910)
        val ipv4 = ManualEndpoint("192.0.2.10", 46910)
        operations.results.removeFirst()(listOf(ipv6, ipv4))
        assertEquals(listOf("Living Room TV" to listOf(ipv4, ipv6)), received)
        discovery.stopBrowse()
        discovery.releaseMulticastLock()
        assertEquals(listOf("acquire", "start", "stop", "release"), operations.calls)
    }

    @Test
    fun android_nsd_discards_late_results() {
        val operations = FakeNsd()
        val received = mutableListOf<String>()
        val discovery = AndroidNsdDiscovery(33, operations) { id, _ -> received += id }
        discovery.startBrowse()
        operations.found!!("Living Room TV")
        discovery.stopBrowse()
        operations.results.removeFirst()(listOf(ManualEndpoint("192.0.2.10", 46910)))
        assertEquals(emptyList<String>(), received)
    }

    @Test
    fun android_nsd_ignores_duplicate_resolve_callback() {
        val operations = FakeNsd()
        val received = mutableListOf<String>()
        val discovery = AndroidNsdDiscovery(33, operations) { id, _ -> received += id }
        discovery.startBrowse()
        operations.found!!("Living Room TV")
        val callback = operations.results.removeFirst()
        val endpoints = listOf(ManualEndpoint("192.0.2.10", 46910))
        callback(endpoints)
        callback(endpoints)
        assertEquals(listOf("Living Room TV"), received)
    }

    @Test
    fun android_nsd_callback_does_not_hold_discovery_lock() {
        val operations = FakeNsd()
        val stopped = CountDownLatch(1)
        var callbackReleased = false
        lateinit var discovery: AndroidNsdDiscovery
        discovery = AndroidNsdDiscovery(33, operations) { _, _ ->
            Thread {
                discovery.stopBrowse()
                stopped.countDown()
            }.start()
            callbackReleased = stopped.await(2, TimeUnit.SECONDS)
        }
        discovery.startBrowse()
        operations.found!!("Living Room TV")
        operations.results.removeFirst()(listOf(ManualEndpoint("192.0.2.10", 46910)))
        assertTrue("stopBrowse must complete while the callback runs", callbackReleased)
    }

    private class FakeNsd : NsdOperations {
        val calls = mutableListOf<String>()
        val resolving = mutableListOf<String>()
        val results = ArrayDeque<(List<ManualEndpoint>) -> Unit>()
        var serviceType: String? = null
        var found: ((String) -> Unit)? = null
        override fun acquireMulticastLock() { calls += "acquire" }
        override fun releaseMulticastLock() { calls += "release" }
        override fun startBrowse(serviceType: String, onFound: (String) -> Unit) {
            calls += "start"; this.serviceType = serviceType; found = onFound
        }
        override fun stopBrowse() { calls += "stop" }
        override fun resolve(serviceId: String, onResult: (List<ManualEndpoint>) -> Unit) {
            resolving += serviceId; results.addLast(onResult)
        }
    }
}
