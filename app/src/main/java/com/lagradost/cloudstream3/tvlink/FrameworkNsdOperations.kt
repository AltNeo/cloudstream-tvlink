package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

/** Returns the Android NSD and multicast operations backed by application context. */
internal fun frameworkNsdOperations(context: Context): NsdOperations =
    FrameworkNsdOperations(context.applicationContext ?: context)

private class FrameworkNsdOperations(
    private val context: Context,
) : NsdOperations {
    private val lock = Any()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var browse: BrowseSession? = null
    private val activeResolves = LinkedHashSet<ResolveRequest>()

    private val nsdManager: NsdManager by lazy {
        context.getSystemService(NsdManager::class.java)
            ?: error("NsdManager is unavailable")
    }

    private val wifiManager: WifiManager by lazy {
        context.getSystemService(WifiManager::class.java)
            ?: error("WifiManager is unavailable")
    }

    private inner class BrowseSession(
        val onFound: (String) -> Unit,
    ) {
        var active = true
        var listener: NsdManager.DiscoveryListener? = null
        val services = HashMap<String, NsdServiceInfo>()
    }

    private inner class ResolveRequest(
        val serviceId: String,
        val onResult: (List<ManualEndpoint>) -> Unit,
    ) {
        var completed = false
        var listener: NsdManager.ResolveListener? = null
    }

    override fun acquireMulticastLock() {
        synchronized(lock) {
            val existing = multicastLock
            if (existing != null && existing.isHeld) return
            val target = existing ?: wifiManager.createMulticastLock(LOCK_TAG).also {
                it.setReferenceCounted(false)
                multicastLock = it
            }
            try {
                target.acquire()
            } catch (error: Throwable) {
                if (multicastLock === target && !target.isHeld) multicastLock = null
                throw error
            }
        }
    }

    override fun releaseMulticastLock() {
        val target = synchronized(lock) {
            val current = multicastLock
            multicastLock = null
            current
        } ?: return
        try {
            if (target.isHeld) target.release()
        } catch (_: RuntimeException) {
            // The lock reference is already cleared; do not mask caller cleanup.
        }
    }

    override fun startBrowse(serviceType: String, onFound: (String) -> Unit) {
        val manager = nsdManager
        val next = BrowseSession(onFound)
        val previous = synchronized(lock) {
            val old = browse
            if (old != null) {
                old.active = false
                old.services.clear()
            }
            browse = next
            old
        }
        if (previous != null) {
            previous.listener?.let { listener ->
                runCatching { manager.stopServiceDiscovery(listener) }
            }
        }
        cancelResolves(manager, notify = false)

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) {
                clearSession(next)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                val accepted = synchronized(lock) {
                    if (browse !== next || !next.active) {
                        false
                    } else {
                        next.services[name] = serviceInfo
                        true
                    }
                }
                if (accepted) next.onFound(name)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                synchronized(lock) {
                    if (browse === next && next.active) next.services.remove(name)
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                clearSession(next)
                cancelResolves(manager, notify = false)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                clearSession(next)
            }
        }
        next.listener = listener
        try {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: Throwable) {
            clearSession(next)
            throw error
        }
    }

    override fun stopBrowse() {
        val manager = runCatching { nsdManager }.getOrNull()
        val session: BrowseSession?
        val canceled: List<ResolveRequest>
        synchronized(lock) {
            session = browse
            browse = null
            if (session != null) {
                session.active = false
                session.services.clear()
            }
            canceled = activeResolves.toList()
            activeResolves.clear()
            canceled.forEach { it.completed = true }
        }
        if (manager != null) {
            session?.listener?.let { listener ->
                try {
                    manager.stopServiceDiscovery(listener)
                } catch (_: IllegalArgumentException) {
                    // Discovery already stopped or never started.
                }
            }
            canceled.forEach { stopResolution(manager, it) }
        }
    }

    override fun resolve(serviceId: String, onResult: (List<ManualEndpoint>) -> Unit) {
        val manager = nsdManager
        val serviceInfo = synchronized(lock) {
            val session = browse
            if (session == null || !session.active) null else session.services[serviceId]
        }
        if (serviceInfo == null) {
            onResult(emptyList())
            return
        }

        val request = ResolveRequest(serviceId, onResult)
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                complete(request, emptyList())
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val endpoints = runCatching { endpointsOf(serviceInfo) }.getOrDefault(emptyList())
                complete(request, endpoints)
            }
        }
        request.listener = listener

        try {
            synchronized(lock) {
                if (request.completed) return
                activeResolves += request
                if (Build.VERSION.SDK_INT >= 34) {
                    manager.resolveService(serviceInfo, context.mainExecutor, listener)
                } else {
                    @Suppress("DEPRECATION")
                    manager.resolveService(serviceInfo, listener)
                }
            }
        } catch (_: Throwable) {
            complete(request, emptyList())
        }
    }

    private fun clearSession(session: BrowseSession) {
        synchronized(lock) {
            session.active = false
            session.services.clear()
            if (browse === session) browse = null
        }
    }

    private fun complete(request: ResolveRequest, endpoints: List<ManualEndpoint>) {
        val shouldNotify = synchronized(lock) {
            if (request.completed) {
                false
            } else {
                request.completed = true
                activeResolves.remove(request)
                true
            }
        }
        if (shouldNotify) request.onResult(endpoints)
    }

    private fun cancelResolves(manager: NsdManager, notify: Boolean) {
        val canceled: List<ResolveRequest>
        synchronized(lock) {
            canceled = activeResolves.toList()
            activeResolves.clear()
            canceled.forEach { it.completed = true }
        }
        canceled.forEach { stopResolution(manager, it) }
        if (notify) canceled.forEach { it.onResult(emptyList()) }
    }

    private fun stopResolution(manager: NsdManager, request: ResolveRequest) {
        if (Build.VERSION.SDK_INT < 34) return
        val listener = request.listener ?: return
        runCatching { manager.stopServiceResolution(listener) }
    }

    private fun endpointsOf(serviceInfo: NsdServiceInfo): List<ManualEndpoint> {
        val port = serviceInfo.port
        if (port !in 1..65535) return emptyList()
        val hosts = LinkedHashSet<String>()
        if (Build.VERSION.SDK_INT >= 34) {
            val addresses = serviceInfo.hostAddresses
            if (addresses != null) {
                for (address in addresses) {
                    val host = address?.hostAddress
                    if (!host.isNullOrBlank()) hosts += host
                }
            }
        }
        if (hosts.isEmpty()) {
            val host = serviceInfo.host?.hostAddress
            if (!host.isNullOrBlank()) hosts += host
        }
        return hosts.map { ManualEndpoint(it, port) }
    }

    private companion object {
        const val LOCK_TAG = "tvlink-discovery"
    }
}
