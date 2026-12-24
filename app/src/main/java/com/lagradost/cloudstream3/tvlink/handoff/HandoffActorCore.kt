package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.tvlink.TvLinkFailureLog
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/** One mailbox, with bounded off-mailbox effects. Only the mailbox changes the current lease. */
internal class HandoffActorCore(private val label: String) : AutoCloseable {
    private val mailbox: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tvlink-$label-actor").apply { isDaemon = true }
    }
    private val io = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
        { r -> Thread(r, "tvlink-$label-effect").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
    private val dispatcher = io.asCoroutineDispatcher()
    val effectDispatcher: kotlinx.coroutines.CoroutineDispatcher get() = dispatcher
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closed = AtomicBoolean(false)
    @Volatile private var current: Lease? = null
    private val sessions = ConcurrentHashMap<ActorOrigin, AtomicBoolean>()
    private val notifications = ConcurrentHashMap<ActorOrigin, Lease>()

    internal class Lease(val origin: ActorOrigin, val operation: Long, val valid: AtomicBoolean,
                         private val session: AtomicBoolean) {
        fun requireValid() { check(valid.get() && session.get()) { "EndedEffect" } }
    }

    fun post(block: () -> Unit): Boolean {
        if (closed.get()) return false
        return try {
            mailbox.execute {
                try { block() } catch (e: Throwable) { TvLinkFailureLog.log("$label-mailbox", e) }
            }
            true
        } catch (e: Throwable) { TvLinkFailureLog.log("$label-enqueue", e); false }
    }

    /** Mailbox only. Closing an operation invalidates every outstanding effect permit at once. */
    fun update(origin: ActorOrigin?, operation: Long, live: Boolean) {
        if (origin != null && operation > 0L) allowNotification(origin, operation)
        val old = current
        if (old != null && (old.origin != origin || old.operation != operation || !live)) {
            old.valid.set(false)
            current = null
        }
        if (origin != null && live && operation > 0 && current == null) {
            val session = sessions.computeIfAbsent(origin) { AtomicBoolean(true) }
            current = Lease(origin, operation, AtomicBoolean(true), session)
        }
    }

    /** Mailbox only: final notifications retain their exact operation until a newer one starts. */
    fun allowNotification(origin: ActorOrigin, operation: Long) {
        val old = notifications[origin]
        if (old?.operation == operation) return
        old?.valid?.set(false)
        notifications[origin] = Lease(origin, operation, AtomicBoolean(true),
            sessions.computeIfAbsent(origin) { AtomicBoolean(true) })
    }

    fun closeSession(origin: ActorOrigin) {
        sessions.computeIfAbsent(origin) { AtomicBoolean(false) }.set(false)
        current?.takeIf { it.origin == origin }?.valid?.set(false)
        notifications.remove(origin)?.valid?.set(false)
    }

    /** Synchronous revocation fence; it never waits for the mailbox or I/O lane. */
    fun fencePeer(peerId: String) {
        sessions.keys.filter { it.peerId == peerId }.forEach(::closeSession)
        current?.takeIf { it.origin.peerId == peerId }?.let { closeSession(it.origin) }
    }

    fun isCurrent(origin: ActorOrigin, operation: Long): Boolean {
        val lease = current
        return lease?.origin == origin && lease.operation == operation && lease.valid.get() &&
            sessions[origin]?.get() == true
    }

    /** Mailbox only. Cleanup is session-bound but may finish after an operation becomes terminal. */
    private fun permit(origin: ActorOrigin, operation: Long, cleanup: Boolean): Lease? {
        val session = sessions.computeIfAbsent(origin) { AtomicBoolean(true) }
        if (!session.get()) return null
        val active = current
        return if (active?.origin == origin && active.operation == operation && active.valid.get()) active
        else if (cleanup) notifications[origin]?.takeIf { it.operation == operation && it.valid.get() } else null
    }

    /** Called immediately before an irreversible effect, and again on the mailbox at completion. */
    suspend fun authorize(origin: ActorOrigin, operation: Long, cleanup: Boolean = false, guard: () -> Boolean = { true }): Lease? {
        val reply = CompletableDeferred<Lease?>()
        if (!post { reply.complete(if (guard()) permit(origin, operation, cleanup) else null) }) return null
        return withTimeout(1_000L) { reply.await() }
    }

    fun <T> effect(origin: ActorOrigin, operation: Long, cleanup: Boolean = false,
                   boundMs: Long = 10_000L, guard: () -> Boolean = { true }, block: suspend (Lease) -> T,
                   completed: (T) -> Unit, failed: (Throwable) -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withTimeout(boundMs.coerceIn(1L, 10_000L)) {
                    kotlinx.coroutines.withContext(dispatcher) {
                        val lease = authorize(origin, operation, cleanup, guard) ?: error("StaleEffect")
                        lease.requireValid()
                        block(lease)
                    }
                }
                post {
                    if (guard() && permit(origin, operation, cleanup) != null) completed(result)
                    else TvLinkFailureLog.log("$label-stale-completion", IllegalStateException())
                }
            } catch (e: Throwable) {
                post {
                    if (guard() && permit(origin, operation, cleanup) != null) failed(e)
                    else TvLinkFailureLog.log("$label-stale-effect", IllegalStateException())
                }
            }
        }
    }

    fun <T> prepare(block: suspend () -> T, completed: (T) -> Unit, failed: (Throwable) -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withTimeout(10_000L) { kotlinx.coroutines.withContext(dispatcher) { block() } }
                post { completed(result) }
            } catch (e: Throwable) { post { failed(e) } }
        }
    }

    /** Interruptible disk/socket work never occupies the mailbox or main dispatcher. */
    suspend fun <T> irreversible(lease: Lease, block: () -> T): T = runInterruptible(dispatcher) {
        lease.requireValid()
        block()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        current?.valid?.set(false)
        sessions.values.forEach { it.set(false) }
        notifications.values.forEach { it.valid.set(false) }
        scope.cancel()
        mailbox.shutdownNow()
        dispatcher.close()
    }
}
