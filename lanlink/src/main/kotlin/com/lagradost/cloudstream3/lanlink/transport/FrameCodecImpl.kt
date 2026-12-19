package com.lagradost.cloudstream3.lanlink.transport

internal fun readFrame(source: FrameSource): ByteArray? {
    val header = readHeader(source) ?: return null
    val length = ((header[0].toLong() and 0xff) shl 24) or
        ((header[1].toLong() and 0xff) shl 16) or
        ((header[2].toLong() and 0xff) shl 8) or
        (header[3].toLong() and 0xff)
    if (length < 1 || length > MAX_FRAME) {
        throw FrameException(FrameFailure.INVALID_LENGTH)
    }
    val payload = ByteArray(length.toInt())
    var offset = 0
    while (offset < payload.size) {
        val count = source.read(payload, offset, payload.size - offset)
        if (count == -1) {
            throw FrameException(FrameFailure.TRUNCATED_FRAME)
        }
        if (count <= 0 || count > payload.size - offset) {
            throw FrameException(FrameFailure.INVALID_PROGRESS)
        }
        offset += count
    }
    return payload
}

private fun readHeader(source: FrameSource): ByteArray? {
    val header = ByteArray(4)
    var offset = 0
    while (offset < header.size) {
        val count = source.read(header, offset, header.size - offset)
        if (count == -1) {
            if (offset == 0) return null
            throw FrameException(FrameFailure.TRUNCATED_FRAME)
        }
        if (count <= 0 || count > header.size - offset) {
            throw FrameException(FrameFailure.INVALID_PROGRESS)
        }
        offset += count
    }
    return header
}

internal fun writeFrame(sink: FrameSink, payload: ByteArray): Unit {
    if (payload.size < 1 || payload.size > MAX_FRAME) {
        throw FrameException(FrameFailure.INVALID_LENGTH)
    }
    val header = ByteArray(4)
    val length = payload.size.toLong()
    header[0] = (length ushr 24).toByte()
    header[1] = (length ushr 16).toByte()
    header[2] = (length ushr 8).toByte()
    header[3] = length.toByte()
    writeAll(sink, header, 0, header.size)
    writeAll(sink, payload, 0, payload.size)
}

private fun writeAll(sink: FrameSink, bytes: ByteArray, start: Int, length: Int) {
    var offset = 0
    while (offset < length) {
        val count = sink.write(bytes, start + offset, length - offset)
        if (count <= 0 || count > length - offset) {
            throw FrameException(FrameFailure.INVALID_PROGRESS)
        }
        offset += count
    }
}
