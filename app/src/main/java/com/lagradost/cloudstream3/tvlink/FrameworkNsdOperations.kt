package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint

/** Returns the Android NSD and multicast operations backed by application context. */
internal fun frameworkNsdOperations(context: Context): NsdOperations {
    val appContext = context.applicationContext ?: context
    return FrameworkNsdOperations(AndroidFrameworkNsdDriver(appContext))
}

private class AndroidFrameworkNsdDriver(
    private val context: Context,
) : FrameworkNsdDriver {
    private val driverLock = Any()
    private var multicastLock: WifiManager.MulticastLock? = null

    private val nsdManager: NsdManager by lazy {
        context.getSystemService(NsdManager::class.java)
            ?: error("NsdManager is unavailable")
    }

    private val wifiManager: WifiManager by lazy {
        context.getSystemService(WifiManager::class.java)
            ?: error("WifiManager is unavailable")
    }

    override fun acquireMulticastLock() {
        val target = wifiManager.createMulticastLock(LOCK_TAG).also {
            it.setReferenceCounted(false)
        }
        synchronized(driverLock) {
            multicastLock = target
        }
        try {
            target.acquire()
        } catch (error: Throwable) {
            synchronized(driverLock) {
                if (multicastLock === target) multicastLock = null
            }
            throw error
        }
    }

    override fun releaseMulticastLock() {
        val target = synchronized(driverLock) {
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

    override fun discover(serviceType: String, listener: NsdManager.DiscoveryListener) {
        nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    override fun stopDiscovery(listener: NsdManager.DiscoveryListener) {
        try {
            nsdManager.stopServiceDiscovery(listener)
        } catch (_: IllegalArgumentException) {
            // Discovery already stopped or never started.
        }
    }

    @Suppress("DEPRECATION")
    override fun resolve(info: NsdServiceInfo, listener: NsdManager.ResolveListener) {
        if (Build.VERSION.SDK_INT >= 34) {
            nsdManager.resolveService(info, context.mainExecutor, listener)
        } else {
            nsdManager.resolveService(info, listener)
        }
    }

    override fun stopResolution(listener: NsdManager.ResolveListener) {
        if (Build.VERSION.SDK_INT < 34) return
        runCatching { nsdManager.stopServiceResolution(listener) }
    }

    private companion object {
        const val LOCK_TAG = "tvlink-discovery"
    }
}

internal class FrameworkNsdOperations(
    private val driver: FrameworkNsdDriver,
) : NsdOperations {
    private val lock = Any()
    private var multicastHeld = false
    private var browse: BrowseSession? = null

    private inner class BrowseSession(
        val onFound: (String) -> Unit,
    ) {
        var active = true
        var listener: NsdManager.DiscoveryListener? = null
        val services = HashMap<String, NsdServiceInfo>()
        val resolves = LinkedHashSet<ResolveRequest>()
    }

    private inner class ResolveRequest(
        val session: BrowseSession,
        val serviceId: String,
        val onResult: (List<ManualEndpoint>) -> Unit,
    ) {
        var completed = false
        var finished = false
        var stopPending = false
        var stopSent = false
        var listener: NsdManager.ResolveListener? = null
    }

    private class ClosedSession(
        val listener: NsdManager.DiscoveryListener?,
        val resolves: List<ResolveRequest>,
    )

    override fun acquireMulticastLock() {
        synchronized(lock) {
            if (multicastHeld) return
            driver.acquireMulticastLock()
            multicastHeld = true
        }
    }

    override fun releaseMulticastLock() {
        synchronized(lock) {
            if (!multicastHeld) return
            multicastHeld = false
            runCatching { driver.releaseMulticastLock() }
        }
    }

    override fun startBrowse(serviceType: String, onFound: (String) -> Unit) {
        val next = BrowseSession(onFound)
        val previous = synchronized(lock) {
            val old = browse
            browse = next
            if (old != null) closeSessionLocked(old) else null
        }
        if (previous != null) {
            previous.listener?.let { listener ->
                runCatching { driver.stopDiscovery(listener) }
            }
            previous.resolves.forEach { stopResolution(it) }
        }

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
                failSession(next)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                failSession(next)
            }
        }
        next.listener = listener
        try {
            driver.discover(serviceType, listener)
        } catch (error: Throwable) {
            val closed = synchronized(lock) {
                if (browse === next) {
                    browse = null
                    val closed = closeSessionLocked(next)
                    releaseMulticastLocked()
                    closed
                } else {
                    null
                }
            }
            if (closed != null) closed.resolves.forEach { stopResolution(it) }
            throw error
        }
    }

    override fun stopBrowse() {
        val session: ClosedSession?
        synchronized(lock) {
            val current = browse
            browse = null
            session = if (current != null) closeSessionLocked(current) else null
        }
        session?.listener?.let { listener ->
            try {
                driver.stopDiscovery(listener)
            } catch (_: IllegalArgumentException) {
                // Discovery already stopped or never started.
            }
        }
        session?.resolves?.forEach { stopResolution(it) }
    }

    override fun resolve(serviceId: String, onResult: (List<ManualEndpoint>) -> Unit) {
        val sessionAndInfo = synchronized(lock) {
            val session = browse
            if (session == null || !session.active) {
                null
            } else {
                session.services[serviceId]?.let { session to it }
            }
        }
        if (sessionAndInfo == null) {
            onResult(emptyList())
            return
        }
        val (session, serviceInfo) = sessionAndInfo
        val request = ResolveRequest(session, serviceId, onResult)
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

        val accepted = synchronized(lock) {
            if (browse !== session || !session.active || request.completed) {
                false
            } else {
                session.resolves += request
                true
            }
        }
        if (!accepted) {
            complete(request, emptyList())
            return
        }
        try {
            driver.resolve(serviceInfo, listener)
        } catch (_: Throwable) {
            complete(request, emptyList())
        }
        val shouldStop = synchronized(lock) {
            request.finished = true
            if (request.stopPending && !request.stopSent) {
                request.stopSent = true
                true
            } else {
                false
            }
        }
        if (shouldStop) stopResolution(request)
    }

    private fun clearSession(session: BrowseSession) {
        val closed = synchronized(lock) {
            if (browse === session && session.active) closeSessionLocked(session) else null
        }
        closed?.resolves?.forEach { stopResolution(it) }
    }

    private fun failSession(session: BrowseSession) {
        val closed = synchronized(lock) {
            if (browse !== session || !session.active) {
                null
            } else {
                browse = null
                val closed = closeSessionLocked(session)
                releaseMulticastLocked()
                closed
            }
        } ?: return
        closed.resolves.forEach { stopResolution(it) }
    }

    private fun closeSessionLocked(session: BrowseSession): ClosedSession {
        session.active = false
        session.services.clear()
        val resolves = session.resolves.toList()
        session.resolves.clear()
        val immediateStops = ArrayList<ResolveRequest>()
        for (request in resolves) {
            request.completed = true
            if (request.finished) {
                if (!request.stopSent) {
                    request.stopSent = true
                    immediateStops += request
                }
            } else {
                request.stopPending = true
            }
        }
        if (browse === session) browse = null
        return ClosedSession(session.listener, immediateStops)
    }

    private fun releaseMulticastLocked() {
        if (!multicastHeld) return
        multicastHeld = false
        runCatching { driver.releaseMulticastLock() }
    }

    private fun complete(request: ResolveRequest, endpoints: List<ManualEndpoint>) {
        val shouldNotify = synchronized(lock) {
            if (request.completed) {
                false
            } else {
                request.completed = true
                request.session.resolves.remove(request)
                true
            }
        }
        if (shouldNotify) request.onResult(endpoints)
    }

    private fun stopResolution(request: ResolveRequest) {
        val listener = request.listener ?: return
        runCatching { driver.stopResolution(listener) }
    }

    @Suppress("DEPRECATION")
    private fun endpointsOf(serviceInfo: NsdServiceInfo): List<ManualEndpoint> {
        val port = serviceInfo.port
        if (port !in 1..65535) return emptyList()
        val hosts = LinkedHashSet<String>()
        if (Build.VERSION.SDK_INT >= 34) {
            for (address in serviceInfo.hostAddresses) {
                val host = address?.hostAddress
                if (!host.isNullOrBlank()) hosts += host
            }
        }
        if (hosts.isEmpty()) {
            val host = serviceInfo.host?.hostAddress
            if (!host.isNullOrBlank()) hosts += host
        }
        return hosts.map { ManualEndpoint(it, port) }
    }
}
