package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.DefaultDiscoveryCandidates
import com.lagradost.cloudstream3.lanlink.discovery.DefaultResolveQueue
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

class AndroidNsdDiscovery(
    private val apiLevel: Int,
    private val operations: NsdOperations,
    private val onResolved: (String, List<ManualEndpoint>) -> Unit,
) : DiscoveryPlatform {
    private val lock = Any()
    private var session: BrowseSession? = null
    private val pendingStarts = ArrayDeque<PendingStart>()

    private class ResolveRequest(val serviceId: String) {
        var completed = false
    }

    private class PendingStart(val source: BrowseSession, val serviceId: String)

    private inner class BrowseSession {
        var active = true
        val queue = DefaultResolveQueue(apiLevel) { serviceId ->
            pendingStarts.addLast(PendingStart(this, serviceId))
        }
    }

    override fun acquireMulticastLock() = operations.acquireMulticastLock()

    override fun startBrowse() {
        val next = BrowseSession()
        synchronized(lock) {
            session?.active = false
            session = next
        }
        try {
            operations.startBrowse(SERVICE_TYPE) { serviceId ->
                synchronized(lock) {
                    if (!next.active || session !== next) return@startBrowse
                    next.queue.submit(serviceId)
                }
                drainStarts()
            }
        } catch (error: Throwable) {
            synchronized(lock) {
                if (session === next) {
                    next.active = false
                    session = null
                }
            }
            throw error
        }
    }

    override fun stopBrowse() {
        synchronized(lock) {
            session?.active = false
            session = null
        }
        operations.stopBrowse()
    }

    override fun releaseMulticastLock() = operations.releaseMulticastLock()

    private fun drainStarts() {
        while (true) {
            val next = synchronized(lock) {
                var result: PendingStart? = null
                while (pendingStarts.isNotEmpty()) {
                    val candidate = pendingStarts.removeFirst()
                    if (candidate.source.active && session === candidate.source) {
                        result = candidate
                        break
                    }
                }
                result
            } ?: return
            startResolve(next)
        }
    }

    private fun startResolve(start: PendingStart) {
        val request = ResolveRequest(start.serviceId)
        try {
            operations.resolve(start.serviceId) { endpoints ->
                handleResolved(start.source, request, endpoints)
            }
        } catch (error: Throwable) {
            synchronized(lock) {
                if (start.source.active && session === start.source) {
                    start.source.queue.completed(start.serviceId)
                }
            }
            drainStarts()
            throw error
        }
    }

    private fun handleResolved(
        source: BrowseSession,
        request: ResolveRequest,
        endpoints: List<ManualEndpoint>,
    ) {
        synchronized(lock) {
            if (!source.active || session !== source || request.completed) return
            request.completed = true
        }
        try {
            onResolved(
                request.serviceId,
                DefaultDiscoveryCandidates.ordered(cached = null, resolved = endpoints),
            )
        } finally {
            synchronized(lock) {
                if (source.active && session === source) source.queue.completed(request.serviceId)
            }
            drainStarts()
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_cstvlink._tcp"
    }
}
