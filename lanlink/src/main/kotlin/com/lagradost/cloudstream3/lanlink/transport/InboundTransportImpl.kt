package com.lagradost.cloudstream3.lanlink.transport

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val MAX_QUEUED_FRAMES = 64

internal fun createInboundTransport(source: InboundFrameSource): InboundTransport =
    InboundTransportImpl(source)

private class InboundTransportImpl(source: InboundFrameSource) : InboundTransportCore(source)

internal open class InboundTransportCore(
    protected val source: InboundFrameSource,
) : InboundTransport {
    protected val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val capacity = lock.newCondition()
    private val queue = ArrayDeque<ByteArray>()
    private val sourceCloseLock = Any()
    private var sourceClosed = false

    @Volatile
    private var terminal: InboundEnd? = null

    override val end: InboundEnd?
        get() = terminal

    protected fun isTerminal(): Boolean = terminal != null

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

            val stopAfter = beforeEnqueue(frame)
            if (stopAfter != null) return finish(stopAfter)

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

    protected open fun beforeEnqueue(frame: ByteArray): InboundEnd? = null

    protected open fun discardsQueue(reason: InboundEnd): Boolean =
        reason == InboundEnd.LOCAL_CLOSE || reason == InboundEnd.CANCELLED

    protected open fun onTerminal(reason: InboundEnd) {}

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

    protected fun markTerminalLocked(reason: InboundEnd): Boolean {
        if (terminal != null) return false
        terminal = reason
        if (discardsQueue(reason)) queue.clear()
        available.signalAll()
        capacity.signalAll()
        return true
    }

    protected fun completeTerminal(reason: InboundEnd, first: Boolean): InboundEnd {
        val result = terminal ?: reason
        if (first) onTerminal(result)
        closeSource()
        return result
    }

    protected fun finish(reason: InboundEnd): InboundEnd {
        val first = lock.withLock { markTerminalLocked(reason) }
        return completeTerminal(reason, first)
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
