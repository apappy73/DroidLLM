package com.droidllm.core.gguf

import java.io.ByteArrayOutputStream

/** Little-endian byte sink for building GGUF fixtures in memory. */
internal class LeWriter {

    private val out = ByteArrayOutputStream()

    fun u8(value: Int): LeWriter {
        out.write(value and 0xFF)
        return this
    }

    fun u16(value: Int): LeWriter {
        u8(value and 0xFF)
        u8((value ushr 8) and 0xFF)
        return this
    }

    fun u32(value: Int): LeWriter {
        u16(value and 0xFFFF)
        u16((value ushr 16) and 0xFFFF)
        return this
    }

    fun u64(value: Long): LeWriter {
        for (shift in 0 until Long.SIZE_BYTES) {
            u8(((value ushr (shift * 8)) and 0xFF).toInt())
        }
        return this
    }

    fun i32(value: Int): LeWriter = u32(value)

    fun f32(value: Float): LeWriter = u32(value.toRawBits())

    fun f64(value: Double): LeWriter = u64(value.toRawBits())

    fun str(value: String): LeWriter {
        val bytes = value.toByteArray(Charsets.UTF_8)
        u64(bytes.size.toLong())
        out.write(bytes)
        return this
    }

    fun raw(bytes: ByteArray): LeWriter {
        out.write(bytes)
        return this
    }

    fun bytes(): ByteArray = out.toByteArray()
}

/** Independent copy of the magic number, so a wrong constant in the parser is caught by the tests. */
internal const val GGUF_MAGIC = 0x46554747

/** A ggml type id in the upstream-unassigned range (43..141) — must land in `unknownTypeIds`. */
internal const val UNASSIGNED_TYPE_ID_A = 43
internal const val UNASSIGNED_TYPE_ID_B = 141

/**
 * Assembles GGUF files byte by byte so that malformed inputs can be constructed precisely, without
 * committing binary fixtures to the repository.
 */
internal class GgufBuilder {

    var magic: Int = GGUF_MAGIC
    var version: Int = 3

    /** Overrides the declared `tensor_count`, for testing implausible or lying headers. */
    var tensorCountOverride: Long? = null

    /** Overrides the declared `metadata_kv_count`. */
    var metadataCountOverride: Long? = null

    private val metadataEntries = mutableListOf<ByteArray>()
    private val tensorEntries = mutableListOf<ByteArray>()

    fun kv(key: String, typeId: Int, payload: LeWriter.() -> Unit = {}): GgufBuilder {
        val writer = LeWriter()
        writer.str(key)
        writer.u32(typeId)
        writer.payload()
        metadataEntries += writer.bytes()
        return this
    }

    fun stringKv(key: String, value: String) = kv(key, ValueType.STRING.id) { str(value) }

    fun u8Kv(key: String, value: Int) = kv(key, ValueType.U8.id) { u8(value) }

    fun i8Kv(key: String, value: Int) = kv(key, ValueType.I8.id) { u8(value) }

    fun u16Kv(key: String, value: Int) = kv(key, ValueType.U16.id) { u16(value) }

    fun i16Kv(key: String, value: Int) = kv(key, ValueType.I16.id) { u16(value) }

    fun u32Kv(key: String, value: Int) = kv(key, ValueType.U32.id) { u32(value) }

    fun i32Kv(key: String, value: Int) = kv(key, ValueType.I32.id) { i32(value) }

    fun u64Kv(key: String, value: Long) = kv(key, ValueType.U64.id) { u64(value) }

    fun i64Kv(key: String, value: Long) = kv(key, ValueType.I64.id) { u64(value) }

    fun f32Kv(key: String, value: Float) = kv(key, ValueType.F32.id) { f32(value) }

    fun f64Kv(key: String, value: Double) = kv(key, ValueType.F64.id) { f64(value) }

    fun boolKv(key: String, value: Boolean) = kv(key, ValueType.BOOL.id) { u8(if (value) 1 else 0) }

    fun rawKv(key: String, typeId: Int, payload: ByteArray) = kv(key, typeId) { raw(payload) }

    fun stringArrayKv(key: String, values: List<String>) = kv(key, ValueType.ARRAY.id) {
        u32(ValueType.STRING.id)
        u64(values.size.toLong())
        values.forEach { str(it) }
    }

    fun rawArrayKv(
        key: String,
        elementTypeId: Int,
        declaredCount: Long,
        payload: LeWriter.() -> Unit = {},
    ) = kv(key, ValueType.ARRAY.id) {
        u32(elementTypeId)
        u64(declaredCount)
        payload()
    }

    fun tensor(name: String, dims: List<Long>, typeId: Int, offset: Long = 0L) =
        tensorEntry(name, dims.size, dims, typeId, offset)

    /** A tensor entry with an arbitrary declared rank, for malformed-rank tests. */
    fun rawTensor(name: String, declaredRank: Int, dims: List<Long>, typeId: Int, offset: Long = 0L) =
        tensorEntry(name, declaredRank, dims, typeId, offset)

    private fun tensorEntry(
        name: String,
        declaredRank: Int,
        dims: List<Long>,
        typeId: Int,
        offset: Long,
    ): GgufBuilder {
        val writer = LeWriter()
        writer.str(name)
        writer.u32(declaredRank)
        dims.forEach { writer.u64(it) }
        writer.u32(typeId)
        writer.u64(offset)
        tensorEntries += writer.bytes()
        return this
    }

    fun build(): ByteArray {
        val writer = LeWriter()
        writer.u32(magic)
        writer.u32(version)
        writer.u64(tensorCountOverride ?: tensorEntries.size.toLong())
        writer.u64(metadataCountOverride ?: metadataEntries.size.toLong())
        metadataEntries.forEach { writer.raw(it) }
        tensorEntries.forEach { writer.raw(it) }
        return writer.bytes()
    }
}
