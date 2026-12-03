package com.droidllm.core.gguf

import com.droidllm.core.gguf.GgufParseException.Reason
import com.droidllm.core.model.GgmlType
import com.droidllm.core.model.GgufHeader
import com.droidllm.core.model.GgufInfo
import com.droidllm.core.model.ProjectorInfo
import com.droidllm.core.model.QuantizationInfo
import com.droidllm.core.model.SplitInfo

/**
 * Reads a GGUF file's header, metadata and tensor table. Tensor data is never touched.
 *
 * The keys it reports are fixed by the GGUF wire format plus the facts confirmed by the Phase 0
 * spike (`docs/01-gguf-parser.md` §10.7, `docs/07-phase0-spike.md`): context length, split
 * membership, projector family and the vision/audio flags. Unknown metadata keys are skipped
 * wholesale, so future or fork-private keys (e.g. Prism's `prism.hadamard.*`) never break parsing.
 */
class GgufParser : GgufReader {

    override fun read(source: SeekableSource, limits: ParseLimits): GgufInfo {
        val cursor = LeCursor(source)

        val magic = cursor.readUInt32()
        if (magic != MAGIC) {
            throw GgufParseException(
                Reason.NOT_GGUF,
                "magic 0x${magic.toString(16)} is not GGUF",
                offset = 0,
            )
        }

        val version = cursor.readUInt32()
        if (version < MIN_VERSION || version > MAX_VERSION) {
            throw GgufParseException(
                Reason.UNSUPPORTED_VERSION,
                "version $version is outside the supported range $MIN_VERSION..$MAX_VERSION",
                offset = U32_SIZE,
            )
        }

        val tensorCount = cursor.readUInt64()
        val metadataKvCount = cursor.readUInt64()
        requireWithinLimits("tensor_count", tensorCount, limits, cursor)
        requireWithinLimits("metadata_kv_count", metadataKvCount, limits, cursor)

        val metadata = Metadata()
        var kvIndex = 0L
        while (kvIndex < metadataKvCount) {
            checkHeaderBudget(cursor, limits)
            readMetadataEntry(cursor, limits, metadata)
            kvIndex++
        }

        val histogram = LinkedHashMap<Int, Long>()
        var tensorIndex = 0L
        while (tensorIndex < tensorCount) {
            checkHeaderBudget(cursor, limits)
            readTensorInfo(cursor, limits, histogram)
            tensorIndex++
        }

        val types = histogram.keys.mapNotNull { GgmlType.fromId(it) }.toSet()

        return GgufInfo(
            header = GgufHeader(
                version = version.toInt(),
                tensorCount = tensorCount,
                metadataKvCount = metadataKvCount,
                alignment = metadata.alignment,
            ),
            architecture = metadata.architecture,
            name = metadata.name,
            contextLength = metadata.contextLength,
            chatTemplate = metadata.chatTemplate,
            quantization = QuantizationInfo(
                typeHistogram = histogram,
                types = types,
                unknownTypeIds = histogram.keys.filter { GgmlType.fromId(it) == null }.toSet(),
                prismFormats = types.any(PRISM_TYPE_IDS::contains),
            ),
            split = metadata.split,
            projector = metadata.projector,
        )
    }

    /**
     * Reads one `key -> value` pair, keeping only the keys this parser reports. Every value is
     * consumed regardless of the key, because the next entry starts where the current value ends.
     */
    private fun readMetadataEntry(cursor: LeCursor, limits: ParseLimits, metadata: Metadata) {
        val key = cursor.readString(limits.maxStringBytes)
        val typeId = cursor.readUInt32()
        val type = ValueType.fromId(typeId) ?: throw GgufParseException(
            Reason.MALFORMED,
            "unknown metadata value type $typeId for key '$key'",
            cursor.position,
        )

        if (key.startsWith(CLIP_KEY_PREFIX)) metadata.hasClipKey = true

        when (key) {
            KEY_ALIGNMENT -> metadata.alignment = readUInt32OrSkip(cursor, limits, type) ?: metadata.alignment
            KEY_ARCHITECTURE -> metadata.architecture = readStringOrSkip(cursor, limits, type)
            KEY_NAME -> metadata.name = readStringOrSkip(cursor, limits, type)
            KEY_CHAT_TEMPLATE -> metadata.chatTemplate = readStringOrSkip(cursor, limits, type)
            KEY_GENERAL_TYPE -> metadata.generalType = readStringOrSkip(cursor, limits, type)
            KEY_PROJECTOR_TYPE -> metadata.projectorType = readStringOrSkip(cursor, limits, type)
            KEY_VISION_PROJECTOR_TYPE ->
                metadata.visionProjectorType = readStringOrSkip(cursor, limits, type)
            KEY_AUDIO_PROJECTOR_TYPE ->
                metadata.audioProjectorType = readStringOrSkip(cursor, limits, type)
            KEY_HAS_VISION_ENCODER -> metadata.hasVisionEncoder =
                readBoolOrSkip(cursor, limits, type) ?: metadata.hasVisionEncoder
            KEY_HAS_AUDIO_ENCODER -> metadata.hasAudioEncoder =
                readBoolOrSkip(cursor, limits, type) ?: metadata.hasAudioEncoder
            KEY_SPLIT_NO -> metadata.splitNo = readUInt16OrSkip(cursor, limits, type) ?: metadata.splitNo
            KEY_SPLIT_COUNT -> metadata.splitCount = readUInt16OrSkip(cursor, limits, type) ?: metadata.splitCount
            KEY_SPLIT_TENSORS_COUNT -> metadata.splitTensorsCount =
                readInt32OrSkip(cursor, limits, type) ?: metadata.splitTensorsCount

            else -> if (key.endsWith(CONTEXT_LENGTH_SUFFIX)) {
                readIntOrSkip(cursor, limits, type)?.let { metadata.contextLengths[key] = it }
            } else {
                consume(cursor, limits, type, decode = false, depth = 0)
            }
        }
    }

    private fun readTensorInfo(cursor: LeCursor, limits: ParseLimits, histogram: MutableMap<Int, Long>) {
        cursor.skipString(limits.maxStringBytes)

        val rank = cursor.readUInt32()
        if (rank < 1 || rank > GGML_MAX_DIMS) {
            throw GgufParseException(
                Reason.MALFORMED,
                "tensor rank $rank is outside 1..$GGML_MAX_DIMS",
                cursor.position,
            )
        }
        var dimension = 0L
        while (dimension < rank) {
            if (cursor.readUInt64() <= 0L) {
                throw GgufParseException(Reason.MALFORMED, "tensor dimension must be positive", cursor.position)
            }
            dimension++
        }

        val typeId = cursor.readUInt32()
        if (typeId > Int.MAX_VALUE) {
            throw GgufParseException(Reason.MALFORMED, "tensor type id $typeId is out of range", cursor.position)
        }
        cursor.skip(U64_SIZE) // Byte offset into the tensor data section; never followed.

        val key = typeId.toInt()
        histogram[key] = (histogram[key] ?: 0L) + 1
    }

    /**
     * Consumes one value. Arrays are walked, never materialised: nothing the parser reports is an
     * array today, and most metadata arrays are large token vocabularies.
     */
    private fun consume(cursor: LeCursor, limits: ParseLimits, type: ValueType, decode: Boolean, depth: Int): Any? =
        when (type) {
            ValueType.U8 -> cursor.readUInt8().takeIf { decode }
            ValueType.I8 -> cursor.readInt8().takeIf { decode }
            ValueType.U16 -> cursor.readUInt16().takeIf { decode }
            ValueType.I16 -> cursor.readInt16().takeIf { decode }
            ValueType.U32 -> cursor.readUInt32().takeIf { decode }
            ValueType.I32 -> cursor.readInt32().takeIf { decode }
            ValueType.F32 -> cursor.readFloat().takeIf { decode }
            ValueType.BOOL -> cursor.readBoolean().takeIf { decode }
            ValueType.U64 -> cursor.readUInt64().takeIf { decode }
            ValueType.I64 -> cursor.readInt64().takeIf { decode }
            ValueType.F64 -> cursor.readDouble().takeIf { decode }
            ValueType.STRING -> if (decode) {
                cursor.readString(limits.maxStringBytes)
            } else {
                cursor.skipString(limits.maxStringBytes)
                null
            }
            ValueType.ARRAY -> {
                consumeArray(cursor, limits, depth)
                null
            }
        }

    private fun consumeArray(cursor: LeCursor, limits: ParseLimits, depth: Int) {
        if (depth >= MAX_ARRAY_DEPTH) {
            throw GgufParseException(
                Reason.MALFORMED,
                "array nesting deeper than $MAX_ARRAY_DEPTH levels",
                cursor.position,
            )
        }

        val elementTypeId = cursor.readUInt32()
        val elementType = ValueType.fromId(elementTypeId) ?: throw GgufParseException(
            Reason.MALFORMED,
            "unknown array element type $elementTypeId",
            cursor.position,
        )

        val count = cursor.readUInt64()
        requireWithinLimits("array length", count, limits, cursor)
        // Every element occupies at least one byte, so a count larger than the remaining file is
        // always a lie. Rejecting here avoids iterating millions of times before hitting the end.
        if (count > cursor.remaining) {
            throw GgufParseException(
                Reason.TRUNCATED,
                "array of $count elements does not fit in ${cursor.remaining} remaining bytes",
                cursor.position,
            )
        }

        var index = 0L
        while (index < count) {
            consume(cursor, limits, elementType, decode = false, depth = depth + 1)
            index++
        }
    }

    private fun readStringOrSkip(cursor: LeCursor, limits: ParseLimits, type: ValueType): String? {
        if (type != ValueType.STRING) {
            consume(cursor, limits, type, decode = false, depth = 0)
            return null
        }
        return cursor.readString(limits.maxStringBytes)
    }

    private fun readUInt32OrSkip(cursor: LeCursor, limits: ParseLimits, type: ValueType): Int? {
        if (type != ValueType.U32) {
            consume(cursor, limits, type, decode = false, depth = 0)
            return null
        }
        return cursor.readUInt32().toInt()
    }

    private fun readUInt16OrSkip(cursor: LeCursor, limits: ParseLimits, type: ValueType): Int? {
        if (type != ValueType.U16) {
            consume(cursor, limits, type, decode = false, depth = 0)
            return null
        }
        return cursor.readUInt16()
    }

    private fun readInt32OrSkip(cursor: LeCursor, limits: ParseLimits, type: ValueType): Int? {
        if (type != ValueType.I32) {
            consume(cursor, limits, type, decode = false, depth = 0)
            return null
        }
        return cursor.readInt32()
    }

    private fun readBoolOrSkip(cursor: LeCursor, limits: ParseLimits, type: ValueType): Boolean? {
        if (type != ValueType.BOOL) {
            consume(cursor, limits, type, decode = false, depth = 0)
            return null
        }
        return cursor.readBoolean()
    }

    /**
     * Reads a non-negative int from any of the integer encodings real files use for context length
     * (UINT32 in every captured fixture; UINT64/INT32/INT64 tolerated), or `null` for anything else.
     */
    private fun readIntOrSkip(cursor: LeCursor, limits: ParseLimits, type: ValueType): Int? = when (type) {
        ValueType.U32 -> cursor.readUInt32().toInt()
        ValueType.I32 -> cursor.readInt32()
        ValueType.U64 -> cursor.readUInt64().takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        ValueType.I64 -> cursor.readInt64().takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        else -> {
            consume(cursor, limits, type, decode = false, depth = 0)
            null
        }
    }

    private fun requireWithinLimits(what: String, value: Long, limits: ParseLimits, cursor: LeCursor) {
        // Counts are unsigned 64-bit; a negative Long means the value exceeded 2^63 and is nonsense.
        if (value < 0 || value > limits.maxCounts) {
            throw GgufParseException(
                Reason.LIMIT_EXCEEDED,
                "$what=$value exceeds the ${limits.maxCounts} limit",
                cursor.position,
            )
        }
    }

    private fun checkHeaderBudget(cursor: LeCursor, limits: ParseLimits) {
        if (cursor.position > limits.maxHeaderBytes) {
            throw GgufParseException(
                Reason.LIMIT_EXCEEDED,
                "header exceeds the ${limits.maxHeaderBytes} byte limit",
                cursor.position,
            )
        }
    }

    /** Collector for the handful of metadata keys this parser reports. */
    private class Metadata {
        var alignment: Int = DEFAULT_ALIGNMENT
        var architecture: String? = null
        var name: String? = null
        var chatTemplate: String? = null
        var generalType: String? = null
        var hasClipKey: Boolean = false

        /** `<arch>.context_length` entries keyed by their full key, resolved against the architecture. */
        val contextLengths = LinkedHashMap<String, Int>()

        var projectorType: String? = null
        var visionProjectorType: String? = null
        var audioProjectorType: String? = null
        var hasVisionEncoder: Boolean = false
        var hasAudioEncoder: Boolean = false

        var splitNo: Int? = null
        var splitCount: Int? = null
        var splitTensorsCount: Int? = null

        val contextLength: Int?
            get() = architecture?.let { contextLengths["$it$CONTEXT_LENGTH_SUFFIX"] }

        val isProjector: Boolean
            get() = architecture == CLIP_ARCHITECTURE ||
                hasClipKey ||
                generalType?.contains(PROJECTOR_MARKER, ignoreCase = true) == true ||
                generalType?.contains(MMPROJ_MARKER, ignoreCase = true) == true

        val projector: ProjectorInfo?
            get() = if (isProjector) {
                ProjectorInfo(
                    isProjector = true,
                    projectorType = resolvedProjectorType,
                    hasVisionEncoder = hasVisionEncoder,
                    hasAudioEncoder = hasAudioEncoder,
                )
            } else {
                null
            }

        /**
         * `clip.projector_type`, or - for a mixed-modality projector that omits the legacy key -
         * the vision or audio variant, in the same priority the fork's `clip.cpp` uses. Vision wins
         * over audio because this build runs vision only (`docs/01-gguf-parser.md` §10.4).
         */
        private val resolvedProjectorType: String?
            get() = projectorType ?: visionProjectorType ?: audioProjectorType

        val split: SplitInfo?
            get() = if (splitNo != null && splitCount != null) {
                SplitInfo(no = splitNo!!, count = splitCount!!, tensorsCount = splitTensorsCount)
            } else {
                null
            }
    }

    private companion object {
        const val MAGIC = 0x46554747L
        const val MIN_VERSION = 2L
        const val MAX_VERSION = 3L
        const val DEFAULT_ALIGNMENT = 32
        const val GGML_MAX_DIMS = 4L
        const val MAX_ARRAY_DEPTH = 4
        const val U32_SIZE = 4L
        const val U64_SIZE = 8L

        const val CLIP_ARCHITECTURE = "clip"
        const val CLIP_KEY_PREFIX = "clip."
        const val PROJECTOR_MARKER = "projector"
        const val MMPROJ_MARKER = "mmproj"

        const val KEY_ALIGNMENT = "general.alignment"
        const val KEY_ARCHITECTURE = "general.architecture"
        const val KEY_NAME = "general.name"
        const val KEY_GENERAL_TYPE = "general.type"
        const val KEY_CHAT_TEMPLATE = "tokenizer.chat_template"
        const val KEY_PROJECTOR_TYPE = "clip.projector_type"
        // Mixed-modality projectors omit the legacy `clip.projector_type` and carry these instead.
        const val KEY_VISION_PROJECTOR_TYPE = "clip.vision.projector_type"
        const val KEY_AUDIO_PROJECTOR_TYPE = "clip.audio.projector_type"
        const val KEY_HAS_VISION_ENCODER = "clip.has_vision_encoder"
        const val KEY_HAS_AUDIO_ENCODER = "clip.has_audio_encoder"
        const val KEY_SPLIT_NO = "split.no"
        const val KEY_SPLIT_COUNT = "split.count"
        const val KEY_SPLIT_TENSORS_COUNT = "split.tensors.count"

        const val CONTEXT_LENGTH_SUFFIX = ".context_length"

        /** Fork-only formats: their presence is what `prismFormats` reports (`docs/01-gguf-parser.md` §8.2). */
        val PRISM_TYPE_IDS = setOf(GgmlType.PQ2_0, GgmlType.PTQ1_0)
    }
}
