package com.droidllm.core.gguf

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Random-access, read-only view over a byte source.
 *
 * Deliberately free of Android APIs so `:core:gguf` stays a pure-JVM module that can be unit-tested
 * on the JVM (docs/00-architecture.md, decision D4). Android callers wrap a file descriptor or an
 * app-private path; tests wrap a byte array.
 */
interface SeekableSource : Closeable {
    /** Exact size in bytes. The parser bounds every read against it. */
    val size: Long

    /**
     * Reads exactly [length] bytes starting at [offset] into the first [length] bytes of [target].
     *
     * Filling a caller-owned buffer is what lets [LeCursor] refill its window without a throwaway
     * copy; a caller that wants its own array can use the [read] convenience instead.
     *
     * @throws IOException when fewer than [length] bytes are available, or the range is invalid.
     */
    fun readInto(target: ByteArray, offset: Long, length: Int)

    /** A freshly allocated copy of [length] bytes at [offset]; a convenience over [readInto]. */
    fun read(offset: Long, length: Int): ByteArray {
        val target = ByteArray(length)
        readInto(target, offset, length)
        return target
    }
}

/** In-memory source. Used by unit tests. */
class ByteArraySource(private val bytes: ByteArray) : SeekableSource {

    override val size: Long get() = bytes.size.toLong()

    override fun readInto(target: ByteArray, offset: Long, length: Int) {
        if (offset < 0 || length < 0 || offset + length > bytes.size) {
            throw IOException("requested [$offset, ${offset + length}) of ${bytes.size} bytes")
        }
        bytes.copyInto(target, 0, offset.toInt(), (offset + length).toInt())
    }

    override fun close() = Unit
}

/** App-private file source, for the JVM and for tests with real files. */
class FileSource(file: File) : SeekableSource {

    private val handle = RandomAccessFile(file, "r")

    override val size: Long get() = handle.length()

    override fun readInto(target: ByteArray, offset: Long, length: Int) {
        if (offset < 0 || length < 0 || offset + length > size) {
            throw IOException("requested [$offset, ${offset + length}) of $size bytes")
        }
        handle.seek(offset)
        handle.readFully(target, 0, length)
    }

    override fun close() = handle.close()
}
