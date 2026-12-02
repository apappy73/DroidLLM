package com.droidllm.feature.chat

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns a picked text file into prompt text. The engine only ever sees text
 * (`docs/04-engine-api.md` §1), so a document is read and folded into the message the user writes —
 * no engine change and nothing persisted. Size is judged against the context budget before the file
 * is accepted, so a document can never overflow the window.
 */
internal object DocumentPreparer {

    /** Rough characters-per-token for plain prose; there is no tokenizer on the Kotlin side. */
    private const val CHARS_PER_TOKEN = 4

    /** Tokens a block of text is expected to occupy. */
    fun estimateTokens(text: CharSequence): Int =
        (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    /** Characters that fit in [tokens] tokens. */
    fun charsForTokens(tokens: Int): Int = tokens * CHARS_PER_TOKEN

    /** The file's display name, or `null` when the provider cannot supply one. */
    suspend fun displayName(resolver: ContentResolver, uri: Uri): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
        }

    /**
     * Reads at most [maxChars]. The flag says whether the file held more than that, so a caller can
     * tell "fits" apart from "larger than we would ever accept".
     */
    suspend fun readText(
        resolver: ContentResolver,
        uri: Uri,
        maxChars: Int,
    ): Pair<String, Boolean> = withContext(Dispatchers.IO) {
        val reader = resolver.openInputStream(uri)?.bufferedReader()
            ?: error("The file couldn't be opened.")
        reader.use {
            val buffer = CharArray(maxChars)
            var read = 0
            while (read < maxChars) {
                val n = it.read(buffer, read, maxChars - read)
                if (n < 0) break
                read += n
            }
            val more = it.read() >= 0
            String(buffer, 0, read) to more
        }
    }
}
