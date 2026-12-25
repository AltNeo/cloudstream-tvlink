package com.lagradost.cloudstream3.tvlink

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Process-wide "a local phone player is open" presence. Registered from the phone's real
 * GeneratorPlayer fragment lifecycle; tests may drive the same state directly.
 */
internal object TvLinkLocalPlayer {
    private val lock = Any()
    private val ownersByHost = HashMap<Any, LinkedHashSet<Any>>()
    private var simulatedOpen = false
    private val mutable = MutableStateFlow(false)
    val open: StateFlow<Boolean> = mutable
    val isOpen: Boolean get() = mutable.value

    fun onPlayerOpened(host: Any, owner: Any) {
        synchronized(lock) {
            ownersByHost.getOrPut(host) { LinkedHashSet() }.add(owner)
            publishLocked()
        }
    }

    fun onPlayerClosed(host: Any, owner: Any) {
        synchronized(lock) {
            ownersByHost[host]?.let { owners ->
                owners.remove(owner)
                if (owners.isEmpty()) ownersByHost.remove(host)
            }
            publishLocked()
        }
    }

    fun clearHost(host: Any) {
        synchronized(lock) {
            ownersByHost.remove(host)
            publishLocked()
        }
    }

    internal fun setForTest(open: Boolean) {
        synchronized(lock) {
            simulatedOpen = open
            publishLocked()
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            ownersByHost.clear()
            simulatedOpen = false
            publishLocked()
        }
    }

    private fun publishLocked() {
        mutable.value = simulatedOpen || ownersByHost.isNotEmpty()
    }
}
