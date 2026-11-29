package com.droidllm.core.gguf

/** Metadata value tags, fixed by the GGUF wire format (docs/01-gguf-parser.md §2). */
enum class ValueType(val id: Int) {
    U8(0),
    I8(1),
    U16(2),
    I16(3),
    U32(4),
    I32(5),
    F32(6),
    BOOL(7),
    STRING(8),
    ARRAY(9),
    U64(10),
    I64(11),
    F64(12),
    ;

    companion object {
        private val byId: Map<Long, ValueType> = entries.associateBy { it.id.toLong() }

        /** Returns the type for a raw on-disk tag, or `null` when the tag is unknown. */
        fun fromId(id: Long): ValueType? = byId[id]
    }
}
