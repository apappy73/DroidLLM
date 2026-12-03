package com.droidllm.core.gguf

import com.droidllm.core.model.GgmlType
import com.droidllm.core.model.GgufInfo
import com.droidllm.core.model.ProjectorInfo
import com.droidllm.core.model.SplitInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Covers the wire-format-stable surface of [GgufParser] (docs/01-gguf-parser.md §10.7) and every
 * rejection path required by §7.
 */
class GgufParserTest {

    private val parser = GgufParser()
    private val limits = ParseLimits()

    private fun parse(bytes: ByteArray): GgufInfo = parser.read(ByteArraySource(bytes), limits)

    private fun assertRejected(reason: GgufParseException.Reason, bytes: ByteArray) {
        val error = assertThrows<GgufParseException> { parse(bytes) }
        assertEquals(reason, error.reason)
    }

    @Test
    fun `reads the header, general metadata and the tensor table`() {
        val bytes = GgufBuilder()
            .stringKv("general.architecture", "llama")
            .stringKv("general.name", "Llama Tiny")
            .u32Kv("general.alignment", 64)
            .stringKv("tokenizer.chat_template", "{{ prompt }}")
            .tensor("token_embd.weight", listOf(32000L, 4096L), GgmlType.Q4_K.id)
            .build()

        val info = parse(bytes)

        assertEquals(3, info.header.version)
        assertEquals(1L, info.header.tensorCount)
        assertEquals(4L, info.header.metadataKvCount)
        assertEquals(64, info.header.alignment)
        assertEquals("llama", info.architecture)
        assertEquals("Llama Tiny", info.name)
        assertEquals("{{ prompt }}", info.chatTemplate)
        assertNull(info.contextLength)
        assertNull(info.projector)
        assertNull(info.split)
        assertFalse(info.quantization.prismFormats)
        assertEquals(mapOf(GgmlType.Q4_K.id to 1L), info.quantization.typeHistogram)
        assertEquals(setOf(GgmlType.Q4_K), info.quantization.types)
        assertTrue(info.quantization.unknownTypeIds.isEmpty())
    }

    @Test
    fun `defaults alignment to 32 when the key is absent`() {
        val info = parse(GgufBuilder().stringKv("general.architecture", "llama").build())
        assertEquals(32, info.header.alignment)
    }

    @Test
    fun `builds a type histogram across every tensor`() {
        val info = parse(
            GgufBuilder()
                .tensor("a", listOf(1L), GgmlType.Q4_K.id)
                .tensor("b", listOf(1L), GgmlType.Q4_K.id)
                .tensor("c", listOf(1L), GgmlType.F16.id)
                .tensor("d", listOf(1L, 2L, 3L), GgmlType.Q6_K.id)
                .build()
        )

        assertEquals(
            mapOf(GgmlType.Q4_K.id to 2L, GgmlType.F16.id to 1L, GgmlType.Q6_K.id to 1L),
            info.quantization.typeHistogram,
        )
        assertEquals(setOf(GgmlType.Q4_K, GgmlType.F16, GgmlType.Q6_K), info.quantization.types)
        assertEquals(4L, info.header.tensorCount)
        assertEquals(GgmlType.Q4_K, info.quantization.dominantType)
    }

    @Test
    fun `dominant type ignores a leading F32 tensor`() {
        // `F32` (id 0) is often one of the first tensors in the table. The UI used to take the first
        // element of the unordered `types` set and so labelled every model `F32`; the label must come
        // from the tensor counts instead.
        val info = parse(
            GgufBuilder()
                .tensor("output_norm.weight", listOf(1L), GgmlType.F32.id)
                .tensor("a", listOf(1L), GgmlType.PQ2_0.id)
                .tensor("b", listOf(1L), GgmlType.PQ2_0.id)
                .tensor("c", listOf(1L), GgmlType.PQ2_0.id)
                .build()
        )

        assertEquals(GgmlType.PQ2_0, info.quantization.dominantType)
    }

    @Test
    fun `records unassigned ggml type ids instead of failing`() {
        val info = parse(
            GgufBuilder()
                .tensor("a", listOf(1L), GgmlType.Q4_K.id)
                .tensor("b", listOf(1L), UNASSIGNED_TYPE_ID_A)
                .tensor("c", listOf(1L), UNASSIGNED_TYPE_ID_B)
                .build()
        )

        assertEquals(setOf(UNASSIGNED_TYPE_ID_A, UNASSIGNED_TYPE_ID_B), info.quantization.unknownTypeIds)
        assertEquals(setOf(GgmlType.Q4_K), info.quantization.types)
        assertEquals(
            mapOf(GgmlType.Q4_K.id to 1L, UNASSIGNED_TYPE_ID_A to 1L, UNASSIGNED_TYPE_ID_B to 1L),
            info.quantization.typeHistogram,
        )
    }

    @Test
    fun `maps verified ggml ids to types`() {
        assertEquals(GgmlType.Q4_K, GgmlType.fromId(12))
        assertEquals(GgmlType.BF16, GgmlType.fromId(30))
        assertEquals(GgmlType.TQ1_0, GgmlType.fromId(34))
        assertEquals(GgmlType.Q1_0, GgmlType.fromId(41))
        assertEquals(GgmlType.Q2_0, GgmlType.fromId(42))
        assertEquals(GgmlType.PQ2_0, GgmlType.fromId(142))
        assertEquals(GgmlType.PTQ1_0, GgmlType.fromId(143))
        assertNull(GgmlType.fromId(UNASSIGNED_TYPE_ID_A))
        assertNull(GgmlType.fromId(9999))
    }

    @Test
    fun `flags the fork-only Prism formats`() {
        val pq2 = parse(GgufBuilder().tensor("a", listOf(1L), GgmlType.PQ2_0.id).build())
        assertTrue(pq2.quantization.prismFormats)
        assertEquals(setOf(GgmlType.PQ2_0), pq2.quantization.types)

        val ptq1 = parse(GgufBuilder().tensor("a", listOf(1L), GgmlType.PTQ1_0.id).build())
        assertTrue(ptq1.quantization.prismFormats)

        // Q2_0 is upstream, so it is not a Prism-only format.
        val q2 = parse(GgufBuilder().tensor("a", listOf(1L), GgmlType.Q2_0.id).build())
        assertFalse(q2.quantization.prismFormats)
    }

    @Test
    fun `resolves context length from the architecture-prefixed key`() {
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "qwen2")
                .u32Kv("qwen2.context_length", 32768)
                .u32Kv("llama.context_length", 1)
                .build()
        )
        assertEquals(32768, info.contextLength)
    }

    @Test
    fun `leaves context length null when the architecture key is absent`() {
        val info = parse(GgufBuilder().u32Kv("qwen2.context_length", 32768).build())
        assertNull(info.contextLength)
    }

    @Test
    fun `reads split membership from the split keys`() {
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "qwen2")
                .u16Kv("split.no", 0)
                .u16Kv("split.count", 2)
                .i32Kv("split.tensors.count", 291)
                .build()
        )
        assertEquals(SplitInfo(no = 0, count = 2, tensorsCount = 291), info.split)
    }

    @Test
    fun `leaves split null for a single-file model`() {
        val info = parse(GgufBuilder().u16Kv("split.count", 2).build())
        assertNull(info.split)
    }

    @Test
    fun `reads the projector family and vision flag`() {
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "clip")
                .stringKv("clip.projector_type", "qwen3vl_merger")
                .boolKv("clip.has_vision_encoder", true)
                .build()
        )
        assertEquals(
            ProjectorInfo(
                isProjector = true,
                projectorType = "qwen3vl_merger",
                hasVisionEncoder = true,
                hasAudioEncoder = false,
            ),
            info.projector,
        )
    }

    @Test
    fun `reads the projector family from the vision key when the legacy key is absent`() {
        // Mixed-modality projectors (LFM3-VL) omit `clip.projector_type` and carry the family under
        // `clip.vision.projector_type` instead (docs/01-gguf-parser.md §10.4).
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "clip")
                .stringKv("clip.vision.projector_type", "lfm3vl")
                .boolKv("clip.has_vision_encoder", true)
                .build()
        )
        assertEquals("lfm3vl", info.projector?.projectorType)
    }

    @Test
    fun `prefers the legacy projector key over the modality-specific one`() {
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "clip")
                .stringKv("clip.projector_type", "qwen3vl_merger")
                .stringKv("clip.vision.projector_type", "lfm3vl")
                .build()
        )
        assertEquals("qwen3vl_merger", info.projector?.projectorType)
    }

    @Test
    fun `flags an audio-only projector for the router to refuse`() {
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "clip")
                .stringKv("clip.projector_type", "ultravox")
                .boolKv("clip.has_vision_encoder", false)
                .boolKv("clip.has_audio_encoder", true)
                .build()
        )
        assertEquals(true, info.projector?.hasAudioEncoder)
        assertEquals(false, info.projector?.hasVisionEncoder)
    }

    @Test
    fun `flags a clip architecture file as a projector`() {
        assertTrue(parse(GgufBuilder().stringKv("general.architecture", "clip").build()).projector?.isProjector == true)
    }

    @Test
    fun `flags a file carrying clip keys as a projector`() {
        val info = parse(
            GgufBuilder()
                .stringKv("general.architecture", "qwen2vl")
                .boolKv("clip.has_vision_encoder", true)
                .build()
        )
        assertEquals(true, info.projector?.isProjector)
        assertEquals("qwen2vl", info.architecture)
    }

    @Test
    fun `flags a file whose general type marks it as a projector`() {
        assertEquals(true, parse(GgufBuilder().stringKv("general.type", "mmproj").build()).projector?.isProjector)
        assertEquals(true, parse(GgufBuilder().stringKv("general.type", "PROJECTOR").build()).projector?.isProjector)
        assertNull(parse(GgufBuilder().stringKv("general.type", "model").build()).projector)
    }

    @Test
    fun `walks array metadata and keeps parsing the entries after it`() {
        val info = parse(
            GgufBuilder()
                .stringArrayKv("tokenizer.ggml.tokens", List(1_000) { "tok$it" })
                .f32Kv("tokenizer.ggml.scores", 0.5f)
                .stringKv("general.name", "After Array")
                .build()
        )

        assertEquals("After Array", info.name)
        assertEquals(3L, info.header.metadataKvCount)
    }

    @Test
    fun `consumes every metadata wire type`() {
        val info = parse(
            GgufBuilder()
                .u8Kv("k.u8", 200)
                .i8Kv("k.i8", -3)
                .u16Kv("k.u16", 65_000)
                .i16Kv("k.i16", -3_000)
                .u32Kv("k.u32", -1)
                .i32Kv("k.i32", Int.MIN_VALUE)
                .f32Kv("k.f32", 1.5f)
                .boolKv("k.bool", true)
                .u64Kv("k.u64", -1L)
                .i64Kv("k.i64", Long.MIN_VALUE)
                .f64Kv("k.f64", -2.5)
                .stringKv("k.str", "value")
                .stringKv("general.name", "last")
                .build()
        )

        assertEquals("last", info.name)
        assertEquals(13L, info.header.metadataKvCount)
    }

    @Test
    fun `parses through FileSource`(@TempDir dir: File) {
        val bytes = GgufBuilder()
            .stringKv("general.architecture", "gemma3")
            .u32Kv("general.alignment", 32)
            .tensor("w", listOf(8L, 8L), GgmlType.Q8_0.id)
            .build()

        val file = File(dir, "model.gguf")
        file.writeBytes(bytes)

        val fromFile = FileSource(file).use { parser.read(it, limits) }

        assertEquals(parse(bytes), fromFile)
    }

    @Test
    fun `rejects a file whose magic is not GGUF`() {
        val builder = GgufBuilder()
        builder.magic = 0x12345678
        assertRejected(GgufParseException.Reason.NOT_GGUF, builder.build())
    }

    @Test
    fun `rejects unsupported GGUF versions`() {
        for (version in listOf(0, 1, 4, 99)) {
            val builder = GgufBuilder()
            builder.version = version
            assertRejected(GgufParseException.Reason.UNSUPPORTED_VERSION, builder.build())
        }
    }

    @Test
    fun `rejects implausible declared counts`() {
        val huge = GgufBuilder()
        huge.tensorCountOverride = Long.MAX_VALUE
        assertRejected(GgufParseException.Reason.LIMIT_EXCEEDED, huge.build())

        // A u64 above 2^63 reaches the parser as a negative Long; it must not be trusted either.
        val unsignedOverflow = GgufBuilder()
        unsignedOverflow.metadataCountOverride = -1L
        assertRejected(GgufParseException.Reason.LIMIT_EXCEEDED, unsignedOverflow.build())

        val overLimit = GgufBuilder()
        overLimit.metadataCountOverride = limits.maxCounts + 1
        assertRejected(GgufParseException.Reason.LIMIT_EXCEEDED, overLimit.build())
    }

    @Test
    fun `rejects a string longer than the configured limit`() {
        val bytes = GgufBuilder().stringKv("general.name", "x".repeat(64)).build()
        val error = assertThrows<GgufParseException> {
            parser.read(ByteArraySource(bytes), ParseLimits(maxStringBytes = 8))
        }
        assertEquals(GgufParseException.Reason.LIMIT_EXCEEDED, error.reason)
    }

    @Test
    fun `rejects truncated input`() {
        val full = GgufBuilder()
            .stringKv("general.architecture", "llama")
            .tensor("w", listOf(4L), GgmlType.F16.id)
            .build()

        assertRejected(GgufParseException.Reason.TRUNCATED, full.copyOf(full.size - 3))
        assertRejected(GgufParseException.Reason.TRUNCATED, full.copyOf(12))
        assertRejected(GgufParseException.Reason.TRUNCATED, ByteArray(0))
    }

    @Test
    fun `rejects invalid tensor ranks and dimensions`() {
        assertRejected(
            GgufParseException.Reason.MALFORMED,
            GgufBuilder()
                .rawTensor("w", declaredRank = 5, dims = listOf(1L, 1L, 1L, 1L, 1L), typeId = GgmlType.F16.id)
                .build(),
        )
        assertRejected(
            GgufParseException.Reason.MALFORMED,
            GgufBuilder().rawTensor("w", declaredRank = 0, dims = emptyList(), typeId = GgmlType.F16.id).build(),
        )
        assertRejected(
            GgufParseException.Reason.MALFORMED,
            GgufBuilder().tensor("w", listOf(2L, 0L), GgmlType.F16.id).build(),
        )
    }

    @Test
    fun `rejects unknown metadata value types`() {
        assertRejected(
            GgufParseException.Reason.MALFORMED,
            GgufBuilder().rawKv("k", 200, ByteArray(0)).build(),
        )
        assertRejected(
            GgufParseException.Reason.MALFORMED,
            GgufBuilder().rawKv("k", -1, ByteArray(0)).build(),
        )
    }

    @Test
    fun `rejects array counts that exceed the limits or the file`() {
        assertRejected(
            GgufParseException.Reason.LIMIT_EXCEEDED,
            GgufBuilder().rawArrayKv("k", ValueType.STRING.id, declaredCount = 50_000_000L).build(),
        )
        assertRejected(
            GgufParseException.Reason.TRUNCATED,
            GgufBuilder().rawArrayKv("k", ValueType.STRING.id, declaredCount = 100L).build(),
        )
        assertRejected(
            GgufParseException.Reason.MALFORMED,
            GgufBuilder().rawArrayKv("k", elementTypeId = 999, declaredCount = 1L).build(),
        )
    }

    @Test
    fun `rejects arrays nested beyond the depth cap`() {
        val builder = GgufBuilder()
        builder.kv("k", ValueType.ARRAY.id) {
            repeat(5) {
                u32(ValueType.ARRAY.id)
                u64(1L)
            }
            u32(ValueType.U8.id)
            u64(1L)
            u8(7)
        }
        assertRejected(GgufParseException.Reason.MALFORMED, builder.build())
    }
}
