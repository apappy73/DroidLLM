package com.droidllm.core.gguf

import com.droidllm.core.model.GgufInfo

/**
 * Hard bounds applied while parsing untrusted input. Every field exists to bound a specific
 * attacker-controlled quantity (docs/01-gguf-parser.md §7).
 */
data class ParseLimits(
    /** Reject once parsing passes this many bytes into the file. */
    val maxHeaderBytes: Long = 64L shl 20,
    /** Reject any declared tensor count, metadata count, or array length above this. */
    val maxCounts: Long = 10_000_000,
    /** Reject any single string longer than this. */
    val maxStringBytes: Int = 1 shl 20,
)

interface GgufReader {
    /**
     * Reads only the header, the metadata key/value block and the tensor table.
     * Tensor data is never read, so this is cheap even for multi-gigabyte files.
     *
     * The returned [GgufInfo] carries the schema in `docs/01-gguf-parser.md` §10.4. For a split
     * model, pass part 0 to resolve `general.*` / `<arch>.*` (part 0 carries all shared metadata).
     *
     * @throws GgufParseException for any malformed or unsupported input.
     */
    fun read(source: SeekableSource, limits: ParseLimits): GgufInfo
}
