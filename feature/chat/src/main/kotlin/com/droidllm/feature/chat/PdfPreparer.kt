package com.droidllm.feature.chat

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.droidllm.engine.api.ImageInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Most pages one pick is rendered for; scanning is slow, so this bounds the worst case. */
internal const val PDF_MAX_PAGES = 10

/** Longest edge a rendered page is scaled to, matching [ImagePreparer] so the engine sees the same size. */
private const val PAGE_MAX_EDGE = 1024

/**
 * Renders the pages of a picked PDF to the engine's image contract (`docs/04-engine-api.md` §1), one
 * [ImageInput] per page, ready to be handed to the OCR model. Rendering and decoding happen in Kotlin,
 * so the native side never touches image formats.
 *
 * At most [PDF_MAX_PAGES] pages are returned; a longer PDF is scanned up to that page and the caller
 * says so. Each page is fitted to [PAGE_MAX_EDGE] on its longest edge, matching [ImagePreparer].
 */
internal object PdfPreparer {

    suspend fun render(resolver: ContentResolver, uri: Uri): List<ImageInput> =
        withContext(Dispatchers.IO) {
            val descriptor = resolver.openFileDescriptor(uri, "r")
                ?: error("The PDF couldn't be opened.")
            descriptor.use {
                PdfRenderer(it).use { renderer ->
                    val count = minOf(renderer.pageCount, PDF_MAX_PAGES)
                    (0 until count).map { index ->
                        renderer.openPage(index).use { page -> page.toImageInput() }
                    }
                }
            }
        }

    private fun PdfRenderer.Page.toImageInput(): ImageInput {
        val (width, height) = renderSize()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        // PDF pages have transparent backgrounds; white keeps faint text legible to the encoder.
        bitmap.eraseColor(Color.WHITE)
        render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        val input = bitmap.toImageInput()
        bitmap.recycle()
        return input
    }

    /** Preserves aspect ratio while capping the longest edge at [PAGE_MAX_EDGE]. */
    private fun PdfRenderer.Page.renderSize(): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= PAGE_MAX_EDGE) return width to height
        val ratio = PAGE_MAX_EDGE.toFloat() / longest
        return (width * ratio).toInt().coerceAtLeast(1) to
            (height * ratio).toInt().coerceAtLeast(1)
    }
}
