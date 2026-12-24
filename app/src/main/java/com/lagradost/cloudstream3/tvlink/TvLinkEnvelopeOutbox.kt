package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.lanlink.wire.WireCodec
import com.lagradost.cloudstream3.lanlink.wire.WireEnvelope
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes phone envelope sequence allocation, encoding and transport writes under the same
 * lock, so keepalive frames and real frames share one strictly monotonic sequence stream.
 */
internal class TvLinkEnvelopeOutbox(
    private val lock: Any,
    private val isClosed: () -> Boolean,
    private val write: (ByteArray) -> Boolean,
) {
    private val sequence = AtomicLong(0L)

    fun send(build: (Long) -> WireEnvelope): Boolean {
        if (isClosed()) return false
        return try {
            synchronized(lock) {
                if (isClosed()) return false
                val envelope = build(sequence.incrementAndGet())
                val encoded = WireCodec.encode(envelope)
                write(encoded.encodeToByteArray())
            }
        } catch (_: Throwable) {
            false
        }
    }
}
