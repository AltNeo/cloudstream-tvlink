package com.lagradost.cloudstream3.tvlink

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class MountAppDiscoveryTest {
    @Test
    fun app_mount_uses_persisted_peer_count_and_foreground() {
        val owner = TestOwner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val counts = MutableStateFlow(1)
        val operations = RecordingOperations()
        try {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            mountAppDiscovery(TvLinkUiRole.PHONE, owner.lifecycle, scope, counts, 23, operations) { _, _ -> }
                .use {
                    assertEquals(listOf("lock", "begin"), operations.events)
                    counts.value = 0
                    assertEquals(listOf("end", "release"), operations.events.takeLast(2))

                    owner.lifecycle.currentState = Lifecycle.State.CREATED
                    counts.value = 1
                    assertEquals(1, operations.events.count { it == "begin" })
                    owner.lifecycle.currentState = Lifecycle.State.STARTED
                    assertEquals(2, operations.events.count { it == "begin" })
                }
            assertEquals(listOf("end", "release"), operations.events.takeLast(2))
            counts.value = 0
            counts.value = 1
            assertEquals(2, operations.events.count { it == "begin" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun app_mount_does_not_browse_from_tv_role() {
        val owner = TestOwner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val counts = MutableStateFlow(1)
        val operations = RecordingOperations()
        try {
            mountAppDiscovery(TvLinkUiRole.TV, owner.lifecycle, scope, counts, 23, operations) { _, _ -> }
                .use {
                    owner.lifecycle.currentState = Lifecycle.State.STARTED
                    counts.value = 2
                    assertEquals(emptyList<String>(), operations.events)
                }
        } finally {
            scope.cancel()
        }
    }

    private class TestOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }

    private class RecordingOperations : NsdOperations {
        val events = mutableListOf<String>()

        override fun acquireMulticastLock() { events += "lock" }
        override fun releaseMulticastLock() { events += "release" }
        override fun startBrowse(serviceType: String, onFound: (String) -> Unit) { events += "begin" }
        override fun stopBrowse() { events += "end" }
        override fun resolve(serviceId: String, onResult: (List<ManualEndpoint>) -> Unit) {
            onResult(emptyList())
        }
    }
}
