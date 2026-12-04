package com.droidllm.feature.chat

/**
 * Turns the OCR model's block markup into plain text to fold into the message.
 *
 * The OCR model answers with a page of `<BLOCK>` records — `<BLOCK>type[x0, y0, x1, y1]<FORK>content`,
 * coordinates on a 0–1000 grid — preceded by a `<PAGE>` tag. Kept as-is that markup is noise and
 * wasted tokens, so this keeps only the `content` of each block, one line per block.
 *
 * Anything that does not look like the markup is passed through unchanged, so a model that answers in
 * plain prose still yields usable text.
 */
internal object OcrOutput {

    private const val PAGE_TAG = "<PAGE>"
    private const val BLOCK = "<BLOCK>"

    /** `type[x0, y0, x1, y1]<FORK>` — a block's label and box, up to the content that follows. */
    private val HEADER = Regex("""^[^\[]*\[[^\]]*\]<FORK>""")

    fun toPlainText(raw: String): String {
        val text = raw.replace(PAGE_TAG, "")
        if (!text.contains(BLOCK)) return text.trim()
        return text.split(BLOCK)
            // Text before the first block carries no coordinates and is dropped.
            .drop(1)
            .map { HEADER.replace(it, "").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }
}
