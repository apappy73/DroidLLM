package com.droidllm.core.model

/**
 * Format-level facts about a GGUF file, derived from its header, metadata and tensor table only.
 *
 * This type never contains tensor data or weights (see `docs/01-gguf-parser.md` §1). It mirrors the
 * schema in `docs/01-gguf-parser.md` §10.4; every field is now confirmed by the Phase 0 spike
 * (`docs/07-phase0-spike.md`) except the `contextLength` fallback chain (see [contextLength]).
 */
data class GgufInfo(
    val header: GgufHeader,
    /** `general.architecture`, e.g. `llama`, `qwen2vl`, `gemma3`, `clip`. */
    val architecture: String?,
    /** `general.name` — the human-readable model name. */
    val name: String?,
    /**
     * `<arch>.context_length`. The key is always present in the captured fixtures; the fallback for a
     * file that omits it is still untested, so a missing key simply yields `null`
     * (`docs/01-gguf-parser.md` §8.7).
     */
    val contextLength: Int?,
    /** `tokenizer.chat_template` — required for correct prompting. */
    val chatTemplate: String?,
    val quantization: QuantizationInfo,
    /** Split/sharded membership, or `null` for a single-file model. */
    val split: SplitInfo?,
    /** Projector details, or `null` when the file is not a projector. */
    val projector: ProjectorInfo?,
)

data class GgufHeader(
    val version: Int,
    val tensorCount: Long,
    val metadataKvCount: Long,
    /** `general.alignment`, default 32. */
    val alignment: Int,
)

/**
 * Which tensor types a file uses.
 *
 * Unknown ggml type ids are recorded rather than rejected: new quantizations must never make an
 * otherwise valid model fail to import (`docs/01-gguf-parser.md` §3.2).
 */
data class QuantizationInfo(
    /** Raw ggml type id to the number of tensors using it. Ids are opaque integers. */
    val typeHistogram: Map<Int, Long>,
    /** The subset of [typeHistogram] ids that map to a known [GgmlType]. */
    val types: Set<GgmlType>,
    /** Ids absent from [GgmlType]; surfaced so the router can warn instead of guessing. */
    val unknownTypeIds: Set<Int>,
    /** True when a PrismML fork-only format ([GgmlType.PQ2_0] / [GgmlType.PTQ1_0]) is present. */
    val prismFormats: Boolean,
) {
    /**
     * The known [GgmlType] used by the most tensors — the quantisation the file is "mostly" in, so a
     * Q4_K_M build reads `Q4_K` and a Prism build reads `PQ2_0`.
     *
     * Taken from [typeHistogram] rather than [types]: the latter is an unordered set, so picking from
     * it surfaced whichever tensor happened to be scanned first (often `F32`, id 0).
     */
    val dominantType: GgmlType?
        get() = typeHistogram.entries
            .mapNotNull { (id, count) -> GgmlType.fromId(id)?.let { it to count } }
            .maxByOrNull { it.second }
            ?.first

    companion object {
        /** The fork-only type ids that mark a file as PrismML (`docs/01-gguf-parser.md` §8.7). */
        private val PRISM_TYPE_IDS = setOf(GgmlType.PQ2_0, GgmlType.PTQ1_0)

        /**
         * Rebuilds [QuantizationInfo] from a stored [typeHistogram], re-deriving [types],
         * [unknownTypeIds] and [prismFormats]. Used by the local store, which persists only the raw
         * histogram (`docs/03-sources-and-store.md` §7).
         */
        fun fromHistogram(histogram: Map<Int, Long>): QuantizationInfo {
            val types = histogram.keys.mapNotNullTo(linkedSetOf(), GgmlType::fromId)
            val unknown = histogram.keys.filterTo(mutableSetOf()) { GgmlType.fromId(it) == null }
            return QuantizationInfo(
                typeHistogram = histogram,
                types = types,
                unknownTypeIds = unknown,
                prismFormats = types.any(PRISM_TYPE_IDS::contains),
            )
        }
    }
}

/**
 * Split/sharded membership (`split.no` / `split.count` / `split.tensors.count`).
 *
 * A shard's metadata follows the "all metadata in part 0 only" convention: `split.tensors.count` is
 * the total across every part, and only part 0 carries `general.*` / `<arch>.*`
 * (`docs/01-gguf-parser.md` §5).
 */
data class SplitInfo(
    /** `split.no` — this part's index (`0..count-1`). */
    val no: Int,
    /** `split.count` — the number of parts the model is split into. */
    val count: Int,
    /** `split.tensors.count` — total tensor count across all parts. */
    val tensorsCount: Int?,
)

/**
 * Projector details. Present only when the file looks like an `mmproj` file
 * (`docs/01-gguf-parser.md` §4).
 */
data class ProjectorInfo(
    /** `true` when the file is a projector by the §4 heuristic (clip architecture / `clip.*` key / `general.type`). */
    val isProjector: Boolean,
    /**
     * The projector family — `clip.projector_type`, or the mixed-modality variant
     * `clip.vision.projector_type` / `clip.audio.projector_type` when the legacy key is absent. It
     * drives the router allowlist gate (`docs/01-gguf-parser.md` §10.4).
     */
    val projectorType: String?,
    /** `clip.has_vision_encoder` — authoritative "this projector does images" flag. */
    val hasVisionEncoder: Boolean,
    /** `clip.has_audio_encoder` — audio-only projectors must be refused by the router. */
    val hasAudioEncoder: Boolean,
)
