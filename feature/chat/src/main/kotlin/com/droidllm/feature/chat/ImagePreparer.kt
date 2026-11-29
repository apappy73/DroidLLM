package com.droidllm.feature.chat

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.droidllm.engine.api.ImageInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Longest edge fed to the engine; mtmd rescales internally, so a cap keeps memory sane. */
private const val MAX_EDGE = 1024

/**
 * Turns a picked image into the engine's RGBA contract (`docs/04-engine-api.md` §1, decision D5):
 * decoding happens in Kotlin, so the native side never touches image formats.
 */
internal object ImagePreparer {

    suspend fun prepare(resolver: ContentResolver, uri: Uri): ChatAttachment =
        withContext(Dispatchers.IO) {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val (width, height) = scaleToFit(info.size.width, info.size.height)
                decoder.setTargetSize(width, height)
                // Software allocation is required: a hardware bitmap cannot be read back into pixels.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            ChatAttachment(preview = bitmap, input = bitmap.toImageInput())
        }

    /** Preserves aspect ratio while capping the longest edge at [MAX_EDGE]. */
    private fun scaleToFit(width: Int, height: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= MAX_EDGE) return width to height
        val ratio = MAX_EDGE.toFloat() / longest
        return (width * ratio).toInt().coerceAtLeast(1) to (height * ratio).toInt().coerceAtLeast(1)
    }

    /** Tightly packed RGBA_8888 bytes, `width * height * 4` — exactly what [ImageInput] expects. */
    private fun Bitmap.toImageInput(): ImageInput {
        val pixels = IntArray(width * height)
        getPixels(pixels, 0, width, 0, 0, width, height)
        val bytes = ByteArray(width * height * 4)
        var i = 0
        for (pixel in pixels) {
            // Bitmap packs a pixel as ARGB_8888; the engine wants the bytes in R,G,B,A order.
            bytes[i++] = (pixel ushr 16).toByte()
            bytes[i++] = (pixel ushr 8).toByte()
            bytes[i++] = pixel.toByte()
            bytes[i++] = (pixel ushr 24).toByte()
        }
        return ImageInput(rgba = bytes, width = width, height = height)
    }
}
