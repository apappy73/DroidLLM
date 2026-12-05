package com.droidllm.engine.remote

import android.graphics.Bitmap
import com.droidllm.engine.api.ImageInput
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64

/**
 * Turns the engine contract's raw [ImageInput] into the `data:` URL an OpenAI-compatible server
 * expects (`docs/09-remote-providers.md` §3, §7).
 *
 * The native engine takes tightly packed RGBA bytes; a server takes an encoded image, so the bytes
 * are wrapped into an `ARGB_8888` [Bitmap] (whose in-memory byte order is RGBA) and re-encoded to
 * JPEG. This is the only place in the remote path that touches pixels.
 */
internal object RemoteImages {

    private const val JPEG_QUALITY = 85

    /** A `data:image/jpeg;base64,…` URL for [image]. */
    fun dataUrl(image: ImageInput): String {
        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(image.rgba))
            val bytes = ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                out.toByteArray()
            }
            return "data:image/jpeg;base64," +
                Base64.getEncoder().encodeToString(bytes)
        } finally {
            bitmap.recycle()
        }
    }
}
