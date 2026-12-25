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
    private val onFatalWriteError: () -> Unit = {},
) {
    private val sequence = AtomicLong(0L)

    fun send(build: (Long) -> WireEnvelope): Boolean {
        if (isClosed()) return false
        return try {
            synchronized(lock) {
                if (isClosed()) return false
                val encoded = try {
                    val envelope = build(sequence.incrementAndGet())
                    WireCodec.encode(envelope).encodeToByteArray()
                } catch (_: Throwable) {
                    // Encode/format errors happen before encryption and are non-fatal.
                    return false
                }
                try {
                    write(encoded)
                } catch (_: Throwable) {
                    // Any Throwable after the Noise write/nonce advance corrupts this session:
                    // close it at once instead of returning false and carrying on.
                    try {
                        onFatalWriteError()
                    } catch (_: Throwable) {
                    }
                    false
                }
            }
        } catch (_: Throwable) {
            false
        }
    }
}
