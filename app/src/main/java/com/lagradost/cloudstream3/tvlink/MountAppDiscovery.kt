package com.lagradost.cloudstream3.tvlink

import androidx.lifecycle.Lifecycle
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Connects app foreground state and committed peer counts to the phone browser.
 * The caller supplies a main-thread scope and releases the binding with the app owner.
 */
internal fun mountAppDiscovery(
    role: TvLinkUiRole,
    lifecycle: Lifecycle,
    scope: CoroutineScope,
    pairedPeerCount: StateFlow<Int>,
    apiLevel: Int,
    operations: NsdOperations,
    onResolved: (String, List<ManualEndpoint>) -> Unit,
): AutoCloseable {
    if (role != TvLinkUiRole.PHONE) return AutoCloseable { }
    val discovery = bindAppDiscovery(lifecycle, apiLevel, operations, onResolved)
    val observation = scope.launch {
        pairedPeerCount.collect { count -> discovery.setPairedCount(count) }
    }
    observation.invokeOnCompletion { discovery.close() }
    return AutoCloseable {
        observation.cancel()
        discovery.close()
    }
}
