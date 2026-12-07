package com.droidllm.core.model

/**
 * ggml tensor types whose numeric ids are stable at the pinned fork commit.
 *
 * Every id here is confirmed by the Phase 0 spike — source inspection plus real fixtures
 * (`docs/01-gguf-parser.md` §10.5, `docs/07-phase0-spike.md` §11.2/§11.5). Ids absent from this enum
 * are reported through [QuantizationInfo.unknownTypeIds] rather than guessed.
 */
enum class GgmlType(val id: Int) {
    F32(0),
    F16(1),
    Q4_0(2),
    Q4_1(3),
    Q5_0(6),
    Q5_1(7),
    Q8_0(8),
    Q2_K(10),
    Q3_K(11),
    Q4_K(12),
    Q5_K(13),
    Q6_K(14),
    Q8_K(15),
    IQ2_XXS(16),
    IQ2_XS(17),
    IQ3_XXS(18),
    IQ1_S(19),
    IQ4_NL(20),
    IQ3_S(21),
    IQ2_S(22),
    IQ4_XS(23),
    I8(24),
    I16(25),
    I32(26),
    I64(27),
    F64(28),
    IQ1_M(29),
    BF16(30),
    TQ1_0(34),
    TQ2_0(35),
    MXFP4(39),
    NVFP4(40),
    Q1_0(41),
    Q2_0(42),
    /** PrismML fork-only 2-bit, group-128 (id 142). */
    PQ2_0(142),
    /** PrismML fork-only ternary, group-128 (id 143). */
    PTQ1_0(143),
    ;

    companion object {
        private val byId: Map<Int, GgmlType> = entries.associateBy(GgmlType::id)

        /**
         * The PrismML fork-only formats ([PQ2_0] / [PTQ1_0]); a file using either is a Prism build
         * (`docs/01-gguf-parser.md` §8.2). Single source for the check the parser and the store both
         * need, rather than a copy in each.
         */
        val prismFormats: Set<GgmlType> = setOf(PQ2_0, PTQ1_0)

        /** Returns the type for [id], or `null` when the id is not a verified stable type. */
        fun fromId(id: Int): GgmlType? = byId[id]
    }
}
