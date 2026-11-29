package com.droidllm.data.store

/**
 * Encodes/decodes the raw tensor-type histogram (`{type-id → tensor count}`) as a compact JSON
 * object, e.g. `{"2":120,"12":34}`.
 *
 * Hand-rolled on purpose: the shape is a flat `Map<Int, Long>`, and a serialization library for a
 * single column would cost more than it saves.
 */
internal object TypeHistogram {

    fun encode(histogram: Map<Int, Long>): String =
        histogram.entries
            .sortedBy { it.key }
            .joinToString(separator = ",", prefix = "{", postfix = "}") { "\"${it.key}\":${it.value}" }

    /**
     * Returns an empty map for `null`, blank or malformed input: a bad column must never crash a
     * read (`docs/01-gguf-parser.md` §3.2 — unknown data is recorded, not fatal).
     */
    fun decode(json: String?): Map<Int, Long> {
        if (json.isNullOrBlank()) return emptyMap()
        val body = json.trim().removePrefix("{").removeSuffix("}")
        if (body.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, Long>()
        for (pair in body.split(',')) {
            val parts = pair.split(':', limit = 2)
            if (parts.size != 2) return emptyMap()
            val key = parts[0].trim().removeSurrounding("\"").toIntOrNull() ?: return emptyMap()
            val value = parts[1].trim().toLongOrNull() ?: return emptyMap()
            out[key] = value
        }
        return out
    }
}
