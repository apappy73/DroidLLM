package com.droidllm.data.sources

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.droidllm.core.gguf.SeekableSource
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Random-access [SeekableSource] over a picked document (`content://` URI).
 *
 * The picked file may be gigabytes, so the parser is given positioned reads over the document's file
 * descriptor — nothing is buffered or copied up front (`docs/00-architecture.md` §3, "file access by
 * descriptor").
 */
class ContentUriSource(private val descriptor: ParcelFileDescriptor) : SeekableSource {

    // AutoCloseInputStream owns the descriptor, so closing the stream releases the fd exactly once.
    private val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    private val channel = stream.channel

    override val size: Long =
        descriptor.statSize.takeIf { it >= 0 } ?: runCatching { channel.size() }.getOrDefault(0L)

    override fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0 || length < 0 || offset + length > size) {
            throw IOException("requested [$offset, ${offset + length}) of $size bytes")
        }
        val target = ByteArray(length)
        val buffer = ByteBuffer.wrap(target)
        var position = offset
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, position)
            if (read < 0) throw IOException("unexpected end of document at $position")
            position += read
        }
        return target
    }

    override fun close() = stream.close()

    companion object {
        /**
         * Opens [uri] for reading.
         *
         * @throws IOException when the document cannot be opened, or when its provider serves a
         * non-seekable stream (cloud placeholders); such files must be copied into app storage first.
         */
        fun open(resolver: ContentResolver, uri: Uri): ContentUriSource {
            val descriptor = try {
                resolver.openFileDescriptor(uri, "r")
            } catch (e: SecurityException) {
                throw IOException("no read permission for $uri", e)
            } catch (e: IllegalArgumentException) {
                throw IOException("unknown document $uri", e)
            }
            return ContentUriSource(
                descriptor ?: throw IOException("cannot open $uri for reading"),
            )
        }
    }
}
