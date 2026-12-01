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
 */
data class LoadParams(
    val contextLength: Int,
    val nThreads: Int? = null,
    val nGpuLayers: Int? = null,
    val offloadProjector: Boolean = true,
    val imageMaxTokens: Int? = null,
)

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
