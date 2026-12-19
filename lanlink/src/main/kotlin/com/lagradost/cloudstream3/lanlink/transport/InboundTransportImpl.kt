package com.lagradost.cloudstream3.lanlink.transport

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val MAX_QUEUED_FRAMES = 64

internal fun createInboundTransport(source: InboundFrameSource): InboundTransport =
    InboundTransportImpl(source)

private class InboundTransportImpl(
    private val source: InboundFrameSource,
) : InboundTransport {
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val capacity = lock.newCondition()
    private val queue = ArrayDeque<ByteArray>()
    private val sourceCloseLock = Any()
    private var sourceClosed = false

    @Volatile
    private var terminal: InboundEnd? = null

    override val end: InboundEnd?
        get() = terminal

    override fun runReceiver(): InboundEnd {
        while (true) {
            var interrupted = false
            val stop = lock.withLock {
                while (terminal == null && queue.size >= MAX_QUEUED_FRAMES) {
                    try {
                        capacity.await()
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        interrupted = true
                        break
                    }
                }
                terminal ?: if (interrupted) InboundEnd.CANCELLED else null
            }
            if (stop != null) return finish(stop)

            val frame = try {
                FrameCodec.read(source)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return finish(InboundEnd.CANCELLED)
            } catch (e: Exception) {
                return finish(InboundEnd.FRAME_ERROR)
            }
            if (frame == null) {
                return finish(InboundEnd.PEER_EOF)
            }

            val rejected = lock.withLock {
                if (terminal != null) {
                    terminal
                } else {
                    queue.addLast(frame)
                    available.signal()
                    null
                }
            }
            if (rejected != null) return finish(rejected)
        }
    }

    override fun take(): ByteArray? {
        lock.withLock {
            while (queue.isEmpty()) {
                if (terminal != null) return null
                try {
                    available.await()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            val frame = queue.removeFirst()
            capacity.signal()
            return frame
        }
    }

    override fun cancel() {
        finish(InboundEnd.CANCELLED)
    }

    override fun close() {
        finish(InboundEnd.LOCAL_CLOSE)
    }

    private fun finish(reason: InboundEnd): InboundEnd {
        val result = lock.withLock {
            if (terminal == null) {
                terminal = reason
                if (reason == InboundEnd.LOCAL_CLOSE || reason == InboundEnd.CANCELLED) {
                    queue.clear()
                }
                available.signalAll()
                capacity.signalAll()
            }
            terminal ?: reason
        }
        closeSource()
        return result
    }

    private fun closeSource() {
        synchronized(sourceCloseLock) {
            if (!sourceClosed) {
                sourceClosed = true
                try {
                    source.close()
                } catch (e: Exception) {
                    // The terminal result is already fixed; closing is best effort.
                }
            }
        }
    }
}
