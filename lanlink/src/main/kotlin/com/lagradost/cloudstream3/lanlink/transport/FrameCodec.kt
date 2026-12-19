package com.lagradost.cloudstream3.lanlink.transport

const val MAX_FRAME = 262_144

fun interface FrameSource {
    /** Return bytes read, or -1 at EOF. A nonempty request must make progress. */
    fun read(destination: ByteArray, offset: Int, length: Int): Int
}

fun interface FrameSink {
    /** Return bytes written. A nonempty request must make progress. */
    fun write(source: ByteArray, offset: Int, length: Int): Int
}

enum class FrameFailure {
    INVALID_LENGTH,
    TRUNCATED_FRAME,
    INVALID_PROGRESS,
}

class FrameException(val failure: FrameFailure) : IllegalArgumentException(failure.name)

object FrameCodec {
    fun read(source: FrameSource): ByteArray? = readFrame(source)

    fun write(sink: FrameSink, payload: ByteArray) = writeFrame(sink, payload)
}
