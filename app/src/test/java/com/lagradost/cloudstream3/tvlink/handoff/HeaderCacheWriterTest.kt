package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HeaderCacheWriterTest {
    private class MemoryCachePort(
        private val failWrite: Boolean = false,
    ) : HeaderCachePort {
        val entries = LinkedHashMap<String, DownloadObjects.DownloadHeaderCached>()
        val writtenIds = mutableListOf<String>()
        val threads = mutableListOf<Thread>()
        var readOverride: ((String) -> DownloadObjects.DownloadHeaderCached?)? = null

        override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) {
            threads += Thread.currentThread()
            if (failWrite) {
                throw IllegalStateException("https://media.example/write-failure")
            }
            writtenIds += id
            entries[id] = header
        }

        override fun read(id: String): DownloadObjects.DownloadHeaderCached? {
            threads += Thread.currentThread()
            val override = readOverride
            return if (override != null) override(id) else entries[id]
        }
    }

    private fun header(
        id: Int = 4242,
        type: WireMediaType = WireMediaType.TvSeries,
    ): WireHeader = WireHeader(
        apiName = "PlaceholderProvider",
        url = "https://media.example/watch",
        type = type,
        name = "Placeholder Show",
        poster = "https://media.example/poster.jpg",
        id = id,
    )

    @Test
    fun header_cache_round_trips_download_header_cached_fields() = runBlocking {
        val port = MemoryCachePort()
        val other = DownloadObjects.DownloadHeaderCached(
            apiName = "OtherProvider",
            url = "https://media.example/other",
            type = TvType.Movie,
            name = "Other Show",
            poster = null,
            cacheTime = 111L,
            id = 9999,
        )
        port.entries["9999"] = other
        val fixedTime = 1_700_000_000_000L
        val writer = HeaderCacheWriter(
            cachePort = port,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { fixedTime },
        )
        val header = header()

        val result = writer.write(header)

        assertTrue(result.ready)
        assertEquals(header.id, result.id)
        assertEquals(listOf(header.id.toString()), port.writtenIds)
        assertEquals(setOf("9999", header.id.toString()), port.entries.keys)
        assertEquals(other, port.entries["9999"])
        val stored = requireNotNull(port.entries[header.id.toString()])
        assertEquals(header.apiName, stored.apiName)
        assertEquals(header.url, stored.url)
        assertEquals(TvType.TvSeries, stored.type)
        assertEquals(header.name, stored.name)
        assertEquals(header.poster, stored.poster)
        assertEquals(header.id, stored.id)
        assertEquals(fixedTime, stored.cacheTime)
        assertFalse(result.toString().contains("media.example"))

        WireMediaType.entries.forEach { type ->
            val mapped = HeaderCacheWriter.toDownloadHeaderCached(
                header.copy(type = type),
                fixedTime,
            )
            assertEquals(TvType.valueOf(type.name), mapped.type)
        }
    }

    @Test
    fun header_cache_write_failure_does_not_report_ready() = runBlocking {
        val port = MemoryCachePort(failWrite = true)
        val writer = HeaderCacheWriter(
            cachePort = port,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { 123L },
        )

        val result = writer.write(header())

        assertFalse(result.ready)
        assertEquals(
            HeaderCacheWriteFailure.WRITE_FAILED,
            (result as HeaderCacheWriteResult.NotReady).failure,
        )
        assertFalse(result.toString().contains("media.example"))
        assertTrue(port.entries.isEmpty())
        assertTrue(port.writtenIds.isEmpty())
    }

    @Test
    fun header_cache_requires_readback_matching_id() = runBlocking {
        val requested = header(id = 4242)
        val mismatched = HeaderCacheWriter.toDownloadHeaderCached(header(id = 5151), 123L)
        val mismatchPort = MemoryCachePort().apply {
            readOverride = { mismatched }
        }
        val mismatchResult = HeaderCacheWriter(
            cachePort = mismatchPort,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { 123L },
        ).write(requested)
        assertFalse(mismatchResult.ready)
        assertEquals(
            HeaderCacheWriteFailure.READBACK_MISMATCH,
            (mismatchResult as HeaderCacheWriteResult.NotReady).failure,
        )
        assertEquals(listOf("4242"), mismatchPort.writtenIds)

        val missingPort = MemoryCachePort().apply {
            readOverride = { null }
        }
        val missingResult = HeaderCacheWriter(
            cachePort = missingPort,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { 123L },
        ).write(requested)
        assertFalse(missingResult.ready)
        assertEquals(
            HeaderCacheWriteFailure.READBACK_MISMATCH,
            (missingResult as HeaderCacheWriteResult.NotReady).failure,
        )

        val failingReadPort = MemoryCachePort().apply {
            readOverride = { throw IllegalStateException("https://media.example/read-failure") }
        }
        val failingReadResult = HeaderCacheWriter(
            cachePort = failingReadPort,
            ioDispatcher = Dispatchers.Unconfined,
            nowMillis = { 123L },
        ).write(requested)
        assertFalse(failingReadResult.ready)
        assertEquals(
            HeaderCacheWriteFailure.READBACK_FAILED,
            (failingReadResult as HeaderCacheWriteResult.NotReady).failure,
        )
    }

    @Test
    fun header_cache_writes_on_injected_io_dispatcher() = runBlocking {
        val caller = Thread.currentThread()
        val port = MemoryCachePort()
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { dispatcher ->
            val ioThread = executor.submit<Thread> { Thread.currentThread() }
                .get(3, TimeUnit.SECONDS)
            val result = HeaderCacheWriter(
                cachePort = port,
                ioDispatcher = dispatcher,
                nowMillis = { 123L },
            ).write(header())

            assertTrue(result.ready)
            assertEquals(2, port.threads.size)
            port.threads.forEach { thread ->
                assertSame(ioThread, thread)
            }
            assertFalse(port.threads.contains(caller))
        }
    }
}
