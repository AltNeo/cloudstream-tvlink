package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverServiceLifecycleTest {
    @Test
    fun receiver_offer_exists_only_after_explicit_request_on_visible_screen() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val issued = AtomicInteger()
        val window = PairingWindow(random = object : SecureRandom() {
            override fun nextBytes(bytes: ByteArray) {
                bytes.fill(issued.incrementAndGet().toByte())
            }
        })
        val listener = listener { entered.countDown(); release.await(3, TimeUnit.SECONDS) }
        runtime(window, listener) {}.use { runtime ->
            runtime.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals("TVLINK-RED:receiver_offer_exists_only_after_explicit_request_on_visible_screen", 0, issued.get())
            assertNull(runtime.issuePairingOffer())
            runtime.setPairingScreenVisible(true)
            assertEquals(0, issued.get())
            val offer = requireNotNull(runtime.issuePairingOffer())
            assertEquals(1, issued.get())
            runtime.setPairingScreenVisible(false)
            assertNull(window.redeem(offer.token))
            assertNull(runtime.issuePairingOffer())
            release.countDown()
        }
    }

    @Test
    fun receiver_stops_when_current_listener_returns_normally() {
        val stopped = CountDownLatch(1)
        runtime(PairingWindow(), listener {}) { stopped.countDown() }.use {
            it.start()
            assertTrue("TVLINK-RED:receiver_stops_when_current_listener_returns_normally", stopped.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun receiver_service_stops_and_reports_when_runtime_is_missing() {
        val calls = mutableListOf<String>()
        var reported: IOException? = null
        val missing = startReceiverServiceRuntime<Any>(
            create = { null },
            start = { error("Missing runtime started") },
            stopService = { calls += "stop" },
            publishError = { calls += "error"; reported = it },
        )
        assertNull(missing)
        assertEquals(listOf("stop", "error"), calls)
        assertNotNull(reported)

        val ready = Any()
        assertEquals(ready, startReceiverServiceRuntime(
            create = { ready },
            start = { assertTrue(it === ready); calls += "start" },
            stopService = { error("Live runtime stopped") },
            publishError = { error("Unexpected startup error") },
        ))
        assertEquals(listOf("stop", "error", "start"), calls)
    }

    private fun runtime(
        window: PairingWindow,
        listener: TvLinkReceiverListener,
        stop: () -> Unit,
    ) = TvLinkReceiverRuntime(
        state = object : ObservedTvLinkState {
            override val pairedPeerCount = MutableStateFlow(0)
            override fun localPublicKey() = error("No identity expected")
            override fun localKeyId() = error("No identity expected")
            override fun peer(deviceId: String): TvLinkPeer? = null
            override fun peers(): List<TvLinkPeer> = emptyList()
            override fun trustPeer(peer: TvLinkPeer) = error("No pairing expected")
            override fun forgetPeer(deviceId: String) = false
            override val requiresRepair = false
        },
        noise = object : TvLinkReceiverNoise {
            override fun createHandshake(
                protocolName: String,
                role: NoiseRole,
                prologue: ByteArray,
                preSharedKeys: List<ByteArray>,
            ): NoiseHandshake = error("No handshake expected")
        },
        pairingWindow = window,
        authorization = receiverLiveAuthorization().also { it.authorizeMain() },
        stopReceiver = stop,
        publishError = { throw AssertionError(it) },
        listenerForTest = { listener },
    )

    private fun listener(run: () -> Unit) = object : TvLinkReceiverListener {
        override val localPort = 46910
        override fun runListener() = run()
        override fun close() = Unit
    }
}
