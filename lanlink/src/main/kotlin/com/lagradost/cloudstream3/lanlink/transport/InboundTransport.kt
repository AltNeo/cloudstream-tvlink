package com.lagradost.cloudstream3.lanlink.transport

interface InboundFrameSource : FrameSource, AutoCloseable {
    /** Close the source and unblock a pending [read]. */
    override fun close()
}

enum class InboundEnd {
    LOCAL_CLOSE,
    CANCELLED,
    PEER_EOF,
    FRAME_ERROR,
    HANDSHAKE_TIMEOUT,
    IDLE_TIMEOUT,
    SOCKET_ERROR,
}

interface InboundTransport : AutoCloseable {
    val end: InboundEnd?

    /** Run the single owning receiver until the transport reaches a terminal result. */
    fun runReceiver(): InboundEnd

    /** Take the next frame, waiting if necessary. Return null after termination. */
    fun take(): ByteArray?

    fun cancel()

    override fun close()
}

fun inboundTransport(source: InboundFrameSource): InboundTransport = createInboundTransport(source)
