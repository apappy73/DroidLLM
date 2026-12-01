package com.droidllm.engine.api

/**
 * Load-time parameters (`docs/04-engine-api.md` §3).
 *
 * @param contextLength context window to allocate; the caller defaults it from the plan and caps it
 *   by what the device can afford.
 * @param nThreads worker threads, or `null` to let the engine pick a performance-ish core count.
 * @param nGpuLayers layers to offload to the GPU, `-1` for "all layers", or `null` for the default.
 * @param offloadProjector keep the vision projector on the GPU where available (`--no-mmproj-offload`
 *   equivalent when `false`, §8).
 * @param imageMaxTokens vision-only cap on image tokens; `null` uses the engine default so a
 *   small-context model is not truncated by image tokens (§3). mtmd fixes this budget when the
 *   projector is initialised, so it is a load-time parameter rather than a sampling one.
 * @param kvTypeK element type of the key cache, or `null` for the engine's default (F16)
 *   (`docs/08-improvement-plan.md` §4.3 D5). A quantized cache roughly halves KV memory and so
 *   doubles usable context, at some quality cost.
 * @param kvTypeV element type of the value cache; same meaning as [kvTypeK].
 */
data class LoadParams(
    val contextLength: Int,
    val nThreads: Int? = null,
    val nGpuLayers: Int? = null,
    val offloadProjector: Boolean = true,
    val imageMaxTokens: Int? = null,
    val kvTypeK: KvCacheType? = null,
    val kvTypeV: KvCacheType? = null,
)

/**
 * KV-cache element types the runtime can request (`docs/08-improvement-plan.md` §4.3 D5). The set is
 * the fork's allowed cache types; [F16] is the default and [PQ2_0M] is Prism's 2-bit codec, the
 * smallest, with [Q8_0] as the conservative fallback.
 */
enum class KvCacheType {
    F16,
    Q8_0,
    PQ2_0M,
}

/**
 * Sampling parameters (`docs/04-engine-api.md` §3). Defaults are conservative, instruct-model-safe
 * values; per-family presets (e.g. Bonsai's recommended settings) override them.
 *
 * @param stop stop strings that end generation with [StopReason.STOP_SEQUENCE].
 * @param enableThinking mapped to `chat_template_kwargs` where the model supports it; `null` leaves
 *   the template default.
 */
data class SamplingParams(
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val minP: Float = 0f,
    val repeatPenalty: Float = 1.0f,
    val repeatLastN: Int = 64,
    val presencePenalty: Float = 0f,
    val seed: Long? = null,
    val stop: List<String> = emptyList(),
    val enableThinking: Boolean? = null,
)
