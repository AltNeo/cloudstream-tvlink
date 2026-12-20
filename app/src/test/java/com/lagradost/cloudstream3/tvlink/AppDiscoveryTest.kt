package com.lagradost.cloudstream3.tvlink

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import org.junit.Assert.assertEquals
import org.junit.Test

class AppDiscoveryTest {
    @Test
    fun app_discovery_wires_foreground_and_paired_peers() {
        val owner = TestOwner()
        val operations = RecordingNsd()
        val resolved = mutableListOf<Pair<String, List<ManualEndpoint>>>()
        val discovery = bindAppDiscovery(owner.lifecycle, 23, operations) { serviceId, endpoints ->
            resolved += serviceId to endpoints
        }
        discovery.setPairedCount(1)
        assertEquals(emptyList<String>(), operations.calls)

        owner.lifecycle.currentState = Lifecycle.State.STARTED
        assertEquals(listOf("lock", "browse:_cstvlink._tcp"), operations.calls)
        operations.onFound("Living Room TV")
        val endpoint = ManualEndpoint("192.0.2.11", 46910)
        assertEquals(listOf("Living Room TV" to listOf(endpoint)), resolved)

        discovery.setPairedCount(0)
        assertEquals(listOf("stop", "release"), operations.calls.takeLast(2))
        discovery.setPairedCount(2)
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        assertEquals(listOf("stop", "release"), operations.calls.takeLast(2))

        owner.lifecycle.currentState = Lifecycle.State.STARTED
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        assertEquals(listOf("stop", "release"), operations.calls.takeLast(2))
        val callsAtDestroy = operations.calls.toList()
        discovery.setPairedCount(3)
        discovery.close()
        assertEquals(callsAtDestroy, operations.calls)
        assertEquals(3, operations.calls.count { it == "browse:_cstvlink._tcp" })
    }

    private class TestOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    private class RecordingNsd : NsdOperations {
        val calls = mutableListOf<String>()
        lateinit var onFound: (String) -> Unit

        override fun acquireMulticastLock() { calls += "lock" }
        override fun releaseMulticastLock() { calls += "release" }
        override fun startBrowse(serviceType: String, onFound: (String) -> Unit) {
            calls += "browse:$serviceType"
            this.onFound = onFound
        }
        override fun stopBrowse() { calls += "stop" }
        override fun resolve(serviceId: String, onResult: (List<ManualEndpoint>) -> Unit) {
            onResult(listOf(ManualEndpoint("192.0.2.11", 46910)))
        }
    }
}
