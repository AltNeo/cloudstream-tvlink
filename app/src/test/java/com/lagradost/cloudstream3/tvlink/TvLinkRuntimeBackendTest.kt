package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.discovery.ManualEndpoint
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TvLinkRuntimeBackendTest {
    private class FakePhone(
        var outcome: TvLinkPairingOutcome,
        private val delegatePair: String? = null,
    ) : TvLinkPhoneActions, TvLinkPairingActions {
        override val phoneState: StateFlow<TvLinkPhoneState> = MutableStateFlow(TvLinkPhoneState())
        override suspend fun issueQr(): TvLinkQrPayload? = null
        override suspend fun pair(invite: PairingInvite): String? = delegatePair
        override suspend fun pairDetailed(invite: PairingInvite): TvLinkPairingOutcome = outcome
        override suspend fun reconnect(peerId: String, endpoint: ManualEndpoint): Boolean = false
        override suspend fun reconnectSaved(peerId: String): Boolean = false
        override suspend fun connectManual(peerId: String, address: String): Boolean = false
        override suspend fun forgetPeer(peerId: String): Boolean = false
        override fun setForeground(foreground: Boolean) = Unit
        override fun setPairedPeerCount(count: Int) = Unit
        override fun close() = Unit
    }

    private fun invite() = object : PairingInvite {
        override val host = "192.0.2.14"
        override val port = 46910
        override val keyId = ByteArray(16)
        override val secret = ByteArray(32)
        override val expiresAtMillis = 1_000L
        override val name = "Living Room TV"
        override fun close() = Unit
    }

    @Test
    fun production_backend_forwards_typed_pair_detailed_and_defaults_other_without_phone() = runBlocking {
        val phone = FakePhone(TvLinkPairingOutcome.Failed(TvLinkPairingFailure.CANNOT_REACH))
        val backend = TvLinkRuntimeBackend(phoneOverride = { phone })
        assertEquals(TvLinkPairingOutcome.Failed(TvLinkPairingFailure.CANNOT_REACH), backend.pairDetailed(invite()))
        phone.outcome = TvLinkPairingOutcome.Failed(TvLinkPairingFailure.CODE_EXPIRED)
        assertEquals(TvLinkPairingOutcome.Failed(TvLinkPairingFailure.CODE_EXPIRED), backend.pairDetailed(invite()))
        phone.outcome = TvLinkPairingOutcome.Success("tv-1")
        assertEquals(TvLinkPairingOutcome.Success("tv-1"), backend.pairDetailed(invite()))

        val unavailable = TvLinkRuntimeBackend(phoneOverride = { null })
        assertEquals(TvLinkPairingOutcome.Failed(TvLinkPairingFailure.OTHER), unavailable.pairDetailed(invite()))
    }
}
