package com.lagradost.cloudstream3.lanlink.pairing

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PairingWindowTest {
    @Test
    fun pair_expired_replayed_and_concurrent_redemption() {
        val now = AtomicLong(100L)
        val window = PairingWindow({ now.get() }, SyntheticRandom()) { now.get() }

        val expired = window.issue()
        now.set(expired.expiresAtMillis)
        assertNull("expired token must not redeem", window.redeem(expired.token))

        val replay = window.issue()
        assertEquals(32, replay.token.size)
        val first = window.redeem(replay.token)
        assertArrayEquals(replay.token, first)
        assertNull("token must be consumed after one redemption", window.redeem(replay.token))

        val unknown = window.issue()
        val neverIssued = ByteArray(32) { 0x5a }
        assertNull("unknown token must not redeem", window.redeem(neverIssued))
        val flipped = unknown.token.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull("flipped token must not redeem", window.redeem(flipped))
        for (length in listOf(0, 31, 33)) {
            assertNull("wrong length token must not redeem", window.redeem(ByteArray(length)))
        }

        val copied = window.issue()
        val expected = copied.token
        val scratch = copied.token
        scratch[0] = (scratch[0].toInt() xor 1).toByte()
        assertArrayEquals("offer token must be a defensive copy", expected, copied.token)
        assertNull("mutated copy must not redeem", window.redeem(scratch))
        assertArrayEquals(expected, window.redeem(expected))

        val closedOffer = window.issue()
        window.close()
        assertNull("closed window must not redeem outstanding token", window.redeem(closedOffer.token))

        val concurrent = window.issue()
        val workers = 8
        val barrier = CyclicBarrier(workers)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val results = (0 until workers).map {
                pool.submit<ByteArray?> {
                    barrier.await(5, TimeUnit.SECONDS)
                    window.redeem(concurrent.token)
                }
            }
            val winners = results.mapNotNull { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, winners.size)
            assertArrayEquals(concurrent.token, winners.single())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun pair_wall_clock_jumps_do_not_extend_or_shorten_redemption() {
        val wall = AtomicLong(40_000L)
        val monotonic = AtomicLong(7_000L)
        val window = PairingWindow({ wall.get() }, SyntheticRandom()) { monotonic.get() }
        val forwardJump = window.issue()
        val wallExpiry = wall.get() + 5 * 60 * 1000L
        assertEquals("QR expiry stays wall-based on forward jump", wallExpiry, forwardJump.expiresAtMillis)

        wall.set(wallExpiry + 60_000L)
        monotonic.set(7_000L + 5 * 60 * 1000L - 1)
        assertArrayEquals("wall forward jump must not shorten monotonic redemption", forwardJump.token, window.redeem(forwardJump.token))

        val backwardJump = window.issue()
        assertEquals("QR expiry stays wall-based on backward jump", wall.get() + 5 * 60 * 1000L, backwardJump.expiresAtMillis)
        wall.set(1L)
        monotonic.set(7_000L + 2 * (5 * 60 * 1000L) - 2)
        assertArrayEquals("wall backward jump must not break monotonic redemption", backwardJump.token, window.redeem(backwardJump.token))

        val deadline = window.issue()
        wall.set(0L)
        monotonic.set(7_000L + 3 * (5 * 60 * 1000L))
        assertNull("deadline expiry is inclusive", window.redeem(deadline.token))
    }

    private class SyntheticRandom : SecureRandom() {
        private val next = AtomicInteger(1)
        override fun nextBytes(bytes: ByteArray) {
            bytes.indices.forEach { bytes[it] = next.getAndIncrement().toByte() }
        }
    }
}
