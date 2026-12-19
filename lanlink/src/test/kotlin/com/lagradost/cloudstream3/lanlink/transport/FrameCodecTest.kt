package com.lagradost.cloudstream3.lanlink.transport

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class FrameCodecTest {
    private class ChunkSource(private val data: ByteArray, private val chunk: Int) : FrameSource {
        var consumed = 0
            private set

        override fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (consumed == data.size) return -1
            val count = minOf(length, chunk, data.size - consumed)
            data.copyInto(destination, offset, consumed, consumed + count)
            consumed += count
            return count
        }
    }

    private class ChunkSink(private val chunk: Int) : FrameSink {
        private val output = ByteArrayOutputStream()

        override fun write(source: ByteArray, offset: Int, length: Int): Int {
            val count = minOf(length, chunk)
            output.write(source, offset, count)
            return count
        }

        fun bytes(): ByteArray = output.toByteArray()
    }

    private fun header(length: Long): ByteArray =
        ByteArray(4) { index -> (length ushr (24 - 8 * index)).toByte() }

    private fun <T> verify(assertion: String, action: () -> T): T =
        try {
            action()
        } catch (_: NotImplementedError) {
            fail("TVLINK-RED:$assertion")
            error("unreachable")
        }

    private fun expectFailure(failure: FrameFailure, action: () -> Unit) {
        try {
            action()
        } catch (error: FrameException) {
            assertEquals(failure, error.failure)
            return
        }
        fail("expected frame failure: $failure")
    }

    @Test
    fun test_frame_round_trip_partial_reads() = verify("frame_round_trip_partial_reads") {
        for (length in listOf(1, 32, MAX_FRAME)) {
            val payload = ByteArray(length) { index -> (index % 251).toByte() }
            val sink = ChunkSink(if (length < 137) 1 else 251)
            FrameCodec.write(sink, payload)
            assertArrayEquals(header(length.toLong()) + payload, sink.bytes())
            val source = ChunkSource(sink.bytes(), if (length < 137) 1 else 137)
            assertArrayEquals(payload, FrameCodec.read(source))
            assertNull(FrameCodec.read(source))
        }
    }

    @Test
    fun test_frame_length_bound_before_body() = verify("frame_length_bound_before_body") {
        for (length in listOf(0L, MAX_FRAME.toLong() + 1, 0xffffffffL)) {
            val source = ChunkSource(header(length) + byteArrayOf(5), 1)
            expectFailure(FrameFailure.INVALID_LENGTH) { FrameCodec.read(source) }
            assertEquals(4, source.consumed)
        }
        for (payload in listOf(byteArrayOf(), ByteArray(MAX_FRAME + 1))) {
            val sink = ChunkSink(4)
            expectFailure(FrameFailure.INVALID_LENGTH) { FrameCodec.write(sink, payload) }
            assertArrayEquals(byteArrayOf(), sink.bytes())
        }
    }

    @Test
    fun test_frame_eof_and_truncation() = verify("frame_eof_and_truncation") {
        assertNull(FrameCodec.read(ChunkSource(byteArrayOf(), 1)))
        for (bytes in listOf(byteArrayOf(0, 0, 0), header(2) + byteArrayOf(5))) {
            expectFailure(FrameFailure.TRUNCATED_FRAME) { FrameCodec.read(ChunkSource(bytes, 1)) }
        }
        for (count in listOf(0, 5)) {
            expectFailure(FrameFailure.INVALID_PROGRESS) {
                FrameCodec.read(FrameSource { _, _, _ -> count })
            }
        }
        for (count in listOf(-1, 0, 5)) {
            expectFailure(FrameFailure.INVALID_PROGRESS) {
                FrameCodec.write(FrameSink { _, _, _ -> count }, byteArrayOf(1))
            }
        }
    }
}
