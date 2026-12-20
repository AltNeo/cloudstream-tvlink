package com.lagradost.cloudstream3.tvlink

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

/** Binds foreground browsing to the phone's lifecycle and current trusted peer count. */
internal fun bindAppDiscovery(
    lifecycle: Lifecycle,
    apiLevel: Int,
    operations: NsdOperations,
    onResolved: (String, List<ManualEndpoint>) -> Unit,
): AppDiscovery = BoundAppDiscovery(
    lifecycle,
    ForegroundDiscovery(AndroidNsdDiscovery(apiLevel, operations, onResolved)),
).apply { start() }

private class BoundAppDiscovery(
    private val lifecycle: Lifecycle,
    private val discovery: ForegroundDiscovery,
) : AppDiscovery, LifecycleEventObserver {
    private var pairedCount = 0
    private var closed = false

    fun start() {
        lifecycle.addObserver(this)
        refresh()
    }

    override fun setPairedCount(pairedCount: Int) {
        if (closed) return
        this.pairedCount = pairedCount
        refresh()
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        if (closed) return
        if (event == Lifecycle.Event.ON_DESTROY) {
            close()
        } else {
            refresh()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        lifecycle.removeObserver(this)
        discovery.close()
    }

    private fun refresh() {
        if (closed) return
        val foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        discovery.update(foreground, pairedCount)
    }
}
