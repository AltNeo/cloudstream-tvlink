package com.lagradost.cloudstream3.tvlink

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Closing a live session must never wait for a writer.
 *
 * A writer holds [lock] while it encrypts and writes a frame; if the peer stalls, that write can block for a
 * long time. So closing is split in two: [abortIo] closes the raw socket (that aborts a blocked write) and
 * returns at once, and [release] frees the Noise transport under [lock] on a worker thread, after the writer
 * has left. The transport is therefore never freed while a writer still uses it, and a caller on the main
 * thread never blocks on the lock.
 */
internal class TvLinkSessionCloser(
    private val lock: Any,
    private val closeSocket: () -> Unit,
    private val closeTransport: () -> Unit,
    private val runOnWorker: (() -> Unit) -> Unit = { task ->
        Thread(task, "tvlink-session-release").apply { isDaemon = true }.start()
    },
) {
    private val socketClosed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    /** Closes the raw socket (idempotent); never takes [lock]. */
    fun abortIo() {
        if (!socketClosed.compareAndSet(false, true)) return
        try {
            closeSocket()
        } catch (_: Throwable) {
        }
    }

    /** Socket first, then the transport under the writer lock on a worker; exactly once; never blocks the caller. */
    fun release() {
        abortIo()
        if (!released.compareAndSet(false, true)) return
        runOnWorker {
            try {
                synchronized(lock) { closeTransport() }
            } catch (_: Throwable) {
            }
        }
    }
}
