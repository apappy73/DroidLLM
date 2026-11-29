package com.droidllm.core.model

/**
 * Coarse, **uncalibrated** memory estimate (`docs/04-engine-api.md` §5).
 *
 * ```
 * estimate = lmBytes + kvCacheBytes
 *          + (vision ? projectorBytes + visionActivationBytes : 0)
 *          + runtimeOverhead
 * ```
 *
 * The parser does not yet extract `nLayers` / `nKvHeads` / `headDim` (`docs/01-gguf-parser.md`
 * §10.4), so the KV term uses one conservative per-token constant instead of the exact
 * `2 × nLayers × nKvHeads × headDim × bytesPerElem`. Every constant lives here so calibrating on a
 * real device is a one-file change; until then [E_INSUFFICIENT_MEMORY][RouterError.InsufficientMemory]
 * is a safety net, not an exact prediction.
 */
object MemoryEstimator {

    /**
     * KV cache bytes per context token. Conservative floor for a mid-size GQA model
     * (`2 × 28 layers × 8 heads × 128 dim × 2 B` ≈ 112 KiB) rounded up; uncalibrated.
     */
    const val KV_BYTES_PER_TOKEN: Long = 128L * 1024

    /** One-off buffer for the vision encoder's activations (in addition to the projector weights). */
    const val VISION_ACTIVATION_BYTES: Long = 256L * 1024 * 1024

    /** Allocator / backend scratch, as a fraction of the weights + KV + vision working set. */
    const val RUNTIME_OVERHEAD_FRACTION: Double = 0.15

    /** Smallest context a load may be reduced to; below this the model is not worth running. */
    const val MIN_CONTEXT_LENGTH: Int = 4096

    /** Context lengths a load steps down through when the declared one does not fit. */
    private val FALLBACK_CONTEXT_LENGTHS = intArrayOf(32768, 16384, 8192)

    /** Estimated resident bytes to run a model with the given file sizes and context. */
    fun estimate(
        lmBytes: Long,
        contextLength: Int,
        vision: Boolean,
        projectorBytes: Long = 0L,
    ): Long {
        val kvCacheBytes = KV_BYTES_PER_TOKEN * contextLength.toLong()
        val visionBytes = if (vision) projectorBytes + VISION_ACTIVATION_BYTES else 0L
        val working = lmBytes + kvCacheBytes + visionBytes
        return working + (working * RUNTIME_OVERHEAD_FRACTION).toLong()
    }

    /**
     * The largest context ≤ [requested] that fits [availableRamBytes], stepping down through
     * [FALLBACK_CONTEXT_LENGTHS] to [MIN_CONTEXT_LENGTH]; `null` when even that does not fit.
     *
     * A model may declare a context far beyond what a phone holds (a 256K `n_ctx` costs dozens of
     * gigabytes of KV cache), so the declared value is a ceiling, not a target.
     */
    fun fittingContextLength(
        lmBytes: Long,
        vision: Boolean,
        projectorBytes: Long,
        requested: Int,
        availableRamBytes: Long,
    ): Int? = (listOf(requested) + FALLBACK_CONTEXT_LENGTHS.toList() + MIN_CONTEXT_LENGTH)
        .distinct()
        .filter { it <= requested }
        .firstOrNull { estimate(lmBytes, it, vision, projectorBytes) <= availableRamBytes }
}
