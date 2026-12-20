package com.lagradost.cloudstream3.tvlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TvLinkStateStoreTest {
    @Test
    fun oversized_trust_file_is_rejected_before_bulk_read() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        TvLinkStateStore(directory, SyntheticRandom(25))
        val trust = File(directory, TvLinkStateStore.TRUST_FILE)
        RandomAccessFile(trust, "rw").use { it.setLength(TvLinkStateLimits.TRUST_FILE_BYTES.toLong() + 1) }
        val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported)
        bean!!.isThreadAllocatedMemoryEnabled = true
        val before = bean.getThreadAllocatedBytes(Thread.currentThread().id)
        val reopened = TvLinkStateStore(directory, SyntheticRandom(26))
        val allocated = bean.getThreadAllocatedBytes(Thread.currentThread().id) - before
        assertTrue("oversized trust file must not be bulk-read", allocated < 4L * 1024 * 1024)
        assertTrue(reopened.requiresRepair)
        assertTrue(reopened.peers().isEmpty())
    }

    @Test
    fun unreadable_trust_path_requires_repair() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        TvLinkStateStore(directory, SyntheticRandom(18))
        assertTrue(File(directory, TvLinkStateStore.TRUST_FILE).mkdir())
        val reopened = TvLinkStateStore(directory, SyntheticRandom(19))
        assertTrue(reopened.requiresRepair)
        assertTrue(reopened.peers().isEmpty())
    }

    @Test
    fun failed_forget_keeps_peer_and_returns_false() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val closed = ArrayList<String>()
        val store = TvLinkStateStore(directory, SyntheticRandom(20)) { closed += it }
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }))
        assertTrue(File(directory, TvLinkStateStore.TRUST_FILE + ".new").mkdir())
        assertFalse(store.forgetPeer("tv-1"))
        assertTrue(closed.isEmpty())
        val reopened = TvLinkStateStore(directory, SyntheticRandom(21))
        assertNotNull(reopened.peer("tv-1"))
    }

    @Test
    fun forget_callback_runs_outside_store_lock() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        lateinit var store: TvLinkStateStore
        var callbackCouldRead = false
        store = TvLinkStateStore(directory, SyntheticRandom(22)) {
            val done = CountDownLatch(1)
            thread(isDaemon = true) { store.peers(); done.countDown() }
            callbackCouldRead = done.await(2, TimeUnit.SECONDS)
        }
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }))
        assertTrue(store.forgetPeer("tv-1"))
        assertTrue(callbackCouldRead)
    }

    @Test
    fun peer_text_limits_use_utf8_bytes() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val store = TvLinkStateStore(directory, SyntheticRandom(23))
        assertThrows(IllegalArgumentException::class.java) {
            store.trustPeer(TvLinkPeer("i".repeat(257), "Living Room TV", ByteArray(32) { 1 }))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.trustPeer(TvLinkPeer("tv-1", "n".repeat(257), ByteArray(32) { 1 }))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.trustPeer(TvLinkPeer("tv-1", "\u4f60".repeat(86), ByteArray(32) { 1 }))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }, "e".repeat(1025)))
        }
        assertTrue(store.peers().isEmpty())
    }

    @Test
    fun replacing_identity_clears_old_private_key() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val store = TvLinkStateStore(directory, SyntheticRandom(24))
        val field = TvLinkStateStore::class.java.getDeclaredField("privateKey").apply { isAccessible = true }
        val oldKey = field.get(store) as ByteArray
        assertTrue(oldKey.any { it != 0.toByte() })
        File(directory, TvLinkStateStore.IDENTITY_FILE).writeBytes(byteArrayOf(1))
        TvLinkStateStore::class.java.getDeclaredMethod("loadOrCreateIdentity").apply { isAccessible = true }.invoke(store)
        assertTrue(oldKey.all { it == 0.toByte() })
    }

    @Test
    fun modified_trust_bytes_require_repair() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val store = TvLinkStateStore(directory, SyntheticRandom(16))
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }))
        val file = File(directory, TvLinkStateStore.TRUST_FILE)
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val reopened = TvLinkStateStore(directory, SyntheticRandom(17))
        assertTrue(reopened.requiresRepair)
        assertTrue(reopened.peers().isEmpty())
    }

    @Test
    fun oversized_peer_fields_are_rejected_without_losing_trust() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val store = TvLinkStateStore(directory, SyntheticRandom(14))
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }))
        assertThrows(IllegalArgumentException::class.java) {
            store.trustPeer(TvLinkPeer("tv-2", "x".repeat(65_537), ByteArray(32) { 2 }))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.trustPeer(TvLinkPeer("tv-2", "Bedroom TV", ByteArray(32) { 2 }, grants = (1..65).map { "g$it" }.toSet()))
        }
        val reopened = TvLinkStateStore(directory, SyntheticRandom(15))
        assertFalse(reopened.requiresRepair)
        assertNotNull(reopened.peer("tv-1"))
        assertNull(reopened.peer("tv-2"))
    }

    @Test
    fun failed_replacement_preserves_previous_trust() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val store = TvLinkStateStore(directory, SyntheticRandom(10))
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }))
        val pending = File(directory, TvLinkStateStore.TRUST_FILE + ".new")
        assertTrue(pending.mkdir())
        assertThrows(IOException::class.java) {
            store.trustPeer(TvLinkPeer("tv-2", "Bedroom TV", ByteArray(32) { 2 }))
        }
        val reopened = TvLinkStateStore(directory, SyntheticRandom(11))
        assertFalse(reopened.requiresRepair)
        assertNotNull(reopened.peer("tv-1"))
        assertNull(reopened.peer("tv-2"))
    }

    @Test
    fun legacy_backup_is_recovered_on_relaunch() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val store = TvLinkStateStore(directory, SyntheticRandom(12))
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }))
        val trustFile = File(directory, TvLinkStateStore.TRUST_FILE)
        val backup = trustFile.readBytes()
        store.trustPeer(TvLinkPeer("tv-2", "Bedroom TV", ByteArray(32) { 2 }))
        File(directory, TvLinkStateStore.TRUST_FILE + ".bak").writeBytes(backup)
        val reopened = TvLinkStateStore(directory, SyntheticRandom(13))
        assertFalse(reopened.requiresRepair)
        assertNotNull(reopened.peer("tv-1"))
        assertNull(reopened.peer("tv-2"))
    }

    @Test
    fun unicode_peer_name_survives_relaunch() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val name = "\u4f60".repeat(80)
        val store = TvLinkStateStore(directory, SyntheticRandom(8))
        store.trustPeer(TvLinkPeer("tv-1", name, ByteArray(32) { 1 }))
        val reopened = TvLinkStateStore(directory, SyntheticRandom(9))
        assertFalse(reopened.requiresRepair)
        assertEquals(name, reopened.peer("tv-1")?.name)
    }

    @Test
    fun trust_survives_relaunch() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val peerKey = ByteArray(32) { (it + 7).toByte() }
        val peer = TvLinkPeer("tv-1", "Living Room TV", peerKey, "192.0.2.10:46910", setOf("play", "control"))
        val store = TvLinkStateStore(directory, SyntheticRandom(1))
        store.trustPeer(peer)
        val localKey = store.localPublicKey()
        val keyId = store.localKeyId()
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(localKey).copyOfRange(0, 16), keyId)

        val reopened = TvLinkStateStore(directory, SyntheticRandom(99))
        assertFalse(reopened.requiresRepair)
        assertArrayEquals(localKey, reopened.localPublicKey())
        assertArrayEquals(keyId, reopened.localKeyId())
        val loaded = reopened.peer("tv-1")
        assertNotNull(loaded)
        assertEquals("Living Room TV", loaded!!.name)
        assertArrayEquals(peerKey, loaded.staticPublicKey)
        assertEquals("192.0.2.10:46910", loaded.endpoint)
        assertEquals(setOf("play", "control"), loaded.grants)

        val expectedKey = peerKey.copyOf()
        peerKey.fill(0)
        assertArrayEquals("trusted key must be copied", expectedKey, reopened.peer("tv-1")!!.staticPublicKey)
        val returned = reopened.peer("tv-1")!!.staticPublicKey
        returned[0] = (returned[0].toInt() xor 1).toByte()
        assertArrayEquals("returned key must be a defensive copy", expectedKey, reopened.peer("tv-1")!!.staticPublicKey)
    }

    @Test
    fun forget_closes_session() {
        val directory = Files.createTempDirectory("tvlink-state").toFile()
        val closed = ArrayList<String>()
        val store = TvLinkStateStore(directory, SyntheticRandom(2)) { closed += it }
        store.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 1 }, "192.0.2.10:46910"))
        store.trustPeer(TvLinkPeer("tv-2", "Bedroom TV", ByteArray(32) { 2 }, "192.0.2.11:46910"))
        assertTrue(store.forgetPeer("tv-1"))
        assertNull(store.peer("tv-1"))
        assertNotNull(store.peer("tv-2"))
        assertEquals(listOf("tv-1"), closed)
        assertFalse(store.forgetPeer("tv-1"))
        assertEquals(listOf("tv-1"), closed)

        val reopened = TvLinkStateStore(directory, SyntheticRandom(9))
        assertNull(reopened.peer("tv-1"))
        assertNotNull(reopened.peer("tv-2"))

        assertThrows(IllegalArgumentException::class.java) {
            reopened.trustPeer(TvLinkPeer("bad-31", "Bad", ByteArray(31)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            reopened.trustPeer(TvLinkPeer("bad-33", "Bad", ByteArray(33)))
        }
        assertNull(reopened.peer("bad-31"))
        assertNull(reopened.peer("bad-33"))
    }

    @Test
    fun restore_mismatch_requires_repair() {
        val original = Files.createTempDirectory("tvlink-state").toFile()
        val source = TvLinkStateStore(original, SyntheticRandom(3))
        source.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 5 }, "192.0.2.10:46910"))

        val restored = Files.createTempDirectory("tvlink-state").toFile()
        TvLinkStateStore(restored, SyntheticRandom(4))
        File(restored, TvLinkStateStore.TRUST_FILE).writeBytes(File(original, TvLinkStateStore.TRUST_FILE).readBytes())
        val store = TvLinkStateStore(restored, SyntheticRandom(5))
        assertTrue(store.requiresRepair)
        assertNull(store.peer("tv-1"))
        assertTrue(store.peers().isEmpty())

        val repaired = TvLinkStateStore(restored, SyntheticRandom(6))
        assertFalse(repaired.requiresRepair)
        assertNull(repaired.peer("tv-1"))
        assertTrue(repaired.peers().isEmpty())

        val corrupted = Files.createTempDirectory("tvlink-state").toFile()
        File(corrupted, TvLinkStateStore.TRUST_FILE).writeBytes(byteArrayOf(1, 2, 3, 4))
        val corruptStore = TvLinkStateStore(corrupted, SyntheticRandom(7))
        assertTrue(corruptStore.requiresRepair)
        assertTrue(corruptStore.peers().isEmpty())
    }

    private class SyntheticRandom(seed: Int) : SecureRandom() {
        private val next = AtomicInteger(seed)
        override fun nextBytes(bytes: ByteArray) {
            bytes.indices.forEach { bytes[it] = next.getAndIncrement().toByte() }
        }
    }
}
