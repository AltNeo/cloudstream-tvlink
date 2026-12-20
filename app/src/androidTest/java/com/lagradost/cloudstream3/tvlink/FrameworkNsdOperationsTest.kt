package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FrameworkNsdOperationsTest {
    @Test
    fun android_framework_browse_resolves_registered_service() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val operations = frameworkNsdOperations(context)
        val manager = requireNotNull(context.getSystemService(NsdManager::class.java))
        val registered = CountDownLatch(1)
        val registrationFailure = AtomicReference<Int>()
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { registered.countDown() }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                registrationFailure.set(code)
                registered.countDown()
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }

        ServerSocket(0).use { listener ->
            val service = NsdServiceInfo().apply {
                serviceName = "TV Link instrumentation fixture"
                serviceType = "_cstvlink._tcp"
                port = listener.localPort
            }
            manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, registration)
            try {
                assertTrue("NSD registration timed out", registered.await(10, TimeUnit.SECONDS))
                check(registrationFailure.get() == null) { "NSD registration failed with code ${registrationFailure.get()}" }
                val endpointFound = CountDownLatch(1)
                val endpoints = AtomicReference<List<ManualEndpoint>>()
                operations.acquireMulticastLock()
                try {
                    val discovery = AndroidNsdDiscovery(android.os.Build.VERSION.SDK_INT, operations) { _, resolved ->
                        if (resolved.any { it.port == listener.localPort }) {
                            endpoints.set(resolved)
                            endpointFound.countDown()
                        }
                    }
                    discovery.startBrowse()
                    try {
                        assertTrue("NSD resolution timed out", endpointFound.await(20, TimeUnit.SECONDS))
                        val resolutions = endpoints.get()
                        assertTrue(resolutions.any { it.port == listener.localPort && it.host.isNotBlank() })
                    } finally {
                        discovery.stopBrowse()
                    }
                } finally {
                    operations.releaseMulticastLock()
                }
            } finally {
                runCatching { manager.unregisterService(registration) }
            }
        }
    }
}
