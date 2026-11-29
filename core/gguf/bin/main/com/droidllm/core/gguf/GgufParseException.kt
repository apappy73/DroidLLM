package com.droidllm.core.gguf

import java.io.IOException

/**
 * Raised for every rejected input.
 *
 * GGUF files arrive from content resolvers, mirrors and arbitrary repos, so they are untrusted: a
 * malformed file must produce one clean exception, never an OOM, a crash, or an infinite loop
 * (docs/01-gguf-parser.md §7).
 */
class GgufParseException(
    val reason: Reason,
    message: String,
    /** Byte offset the parser had reached, or `-1` when the failure is not position-bound. */
    val offset: Long = -1L,
) : IOException(message) {

    enum class Reason {
        /** The magic number is not `GGUF`. */
        NOT_GGUF,

        /** The version is outside the supported range. */
        UNSUPPORTED_VERSION,

        /** The file ended before the declared structure did. */
        TRUNCATED,

        /** A declared count or length exceeded the configured [ParseLimits]. */
        LIMIT_EXCEEDED,

        /** Structurally invalid: unknown value type, bad tensor rank, non-positive dimension. */
        MALFORMED,
    }

    override fun toString(): String = "GgufParseException($reason at offset $offset): ${message}"
}
