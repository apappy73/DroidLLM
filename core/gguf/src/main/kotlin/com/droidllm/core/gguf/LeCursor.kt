package com.droidllm.core.gguf

import com.droidllm.core.gguf.GgufParseException.Reason

/**
 * Forward-only little-endian reader over a [SeekableSource].
 *
 * GGUF is parsed strictly sequentially, so one refillable window is enough and no seeking is needed.
 * Every read is bounded against the source size before a byte is taken, which is what keeps the
 * parser safe on a truncated or hostile file (docs/01-gguf-parser.md §7).
 */
internal class LeCursor(
    private val source: SeekableSource,
    chunkSize: Int = DEFAULT_CHUNK_SIZE,
) {
    private val window = ByteArray(chunkSize)
    private var windowIndex = 0
    private var windowLength = 0
    private var fetched = 0L

    /** Absolute offset of the next byte to be returned. */
    val position: Long get() = fetched - (windowLength - windowIndex)

    /** Bytes left in the source. */
    val remaining: Long get() = source.size - position

    fun skip(count: Long) {
        var left = count
        while (left > 0) {
            if (windowIndex == windowLength) refill()
            val step = minOf((windowLength - windowIndex).toLong(), left)
            windowIndex += step.toInt()
            left -= step
        }
    }

    fun readUInt8(): Int = readByte()

    fun readInt8(): Int = readByte().toByte().toInt()

    fun readUInt16(): Int {
        val low = readByte()
        val high = readByte()
        return low or (high shl 8)
    }

    fun readInt16(): Int = readUInt16().toShort().toInt()

    fun readUInt32(): Long {
        val b0 = readByte().toLong()
        val b1 = readByte().toLong()
        val b2 = readByte().toLong()
        val b3 = readByte().toLong()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    fun readInt32(): Int = readUInt32().toInt()

    fun readUInt64(): Long {
        var value = 0L
        for (shift in 0 until Long.SIZE_BYTES) {
            value = value or (readByte().toLong() shl (shift * 8))
        }
        return value
    }

    fun readInt64(): Long = readUInt64()

    fun readFloat(): Float = Float.fromBits(readInt32())

    fun readDouble(): Double = Double.fromBits(readInt64())

    fun readBoolean(): Boolean = readByte() != 0

    fun readString(maxBytes: Int): String {
        val bytes = ByteArray(readStringLength(maxBytes))
        readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    /** Consumes a string without decoding it — used for names the parser does not keep. */
    fun skipString(maxBytes: Int) {
        skip(readStringLength(maxBytes).toLong())
    }

    private fun readStringLength(maxBytes: Int): Int {
        val length = readUInt64()
        if (length < 0 || length > maxBytes) {
            throw GgufParseException(
                Reason.LIMIT_EXCEEDED,
                "string of $length bytes exceeds the $maxBytes byte limit",
                position,
            )
        }
        if (length > remaining) {
            throw GgufParseException(
                Reason.TRUNCATED,
                "string of $length bytes does not fit in $remaining remaining bytes",
                position,
            )
        }
        return length.toInt()
    }

    private fun readFully(target: ByteArray) {
        var copied = 0
        while (copied < target.size) {
            if (windowIndex == windowLength) refill()
            val step = minOf(windowLength - windowIndex, target.size - copied)
            System.arraycopy(window, windowIndex, target, copied, step)
            windowIndex += step
            copied += step
        }
    }

    private fun readByte(): Int {
        if (windowIndex == windowLength) refill()
        return window[windowIndex++].toInt() and 0xFF
    }

    private fun refill() {
        // The window is exhausted whenever this runs, so `position` is the absolute offset of the
        // next byte to read. Capture it before the bookkeeping below moves the window forward.
        val start = position
        val available = source.size - start
        if (available <= 0) {
            throw GgufParseException(Reason.TRUNCATED, "unexpected end of file", start)
        }
        val want = minOf(window.size.toLong(), available).toInt()
        val bytes = source.read(start, want)
        System.arraycopy(bytes, 0, window, 0, bytes.size)
        windowIndex = 0
        windowLength = bytes.size
        fetched = start + bytes.size
    }

    private companion object {
        const val DEFAULT_CHUNK_SIZE = 64 * 1024
    }
}
