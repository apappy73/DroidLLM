package com.droidllm.core.model

/**
 * Which ggml backend the engine should run a model on (`docs/08-improvement-plan.md` §2 A3). It maps
 * to how many layers are offloaded (`n_gpu_layers`), but only once [RuntimeSettings.experimentalVulkan]
 * has been enabled: with the toggle off every mode keeps the whole model on the CPU. [AUTO] then
 * offloads every layer when the device has an accelerator and none otherwise, [GPU] and [NPU] ask for
 * an offload, and [CPU] keeps everything on the CPU. The native side falls back to the CPU when the
 * chosen backend is absent, so no choice can fail a session.
 */
enum class AccelerationMode { AUTO, GPU, NPU, CPU }

/**
 * The KV-cache precision preset the runtime asks for at load time
 * (`docs/08-improvement-plan.md` §5.3 D5). The cache is what makes a long context possible, and
 * storing its keys/values at a narrower type shrinks it — trading a little quality for a lot more
 * context. [F16] is the engine's full-precision default and saves nothing, [Q8_0] is the
 * conservative half-precision step, and [PQ2_0M] is Prism's 2-bit codec, the smallest, aimed at
 * 8 GB devices. The native side falls back to the CPU default if a type is not accepted, so no
 * choice can fail a session.
 */
enum class KvCacheMode { F16, Q8_0, PQ2_0M }

/**
 * The user-tunable runtime knobs (`docs/06-ux-flows.md` §4). These are global defaults applied when a
 * model is loaded, not per-chat state.
 *
 * A `null` field means "let the engine decide": the value the router/engine would have picked on its
 * own. Every field is a load-time setting — changing one reloads the model
 * (`docs/04-engine-api.md` §3).
 */
data class RuntimeSettings(
    /** Decode threads; `null` = the engine's performance-core default. */
    val nThreads: Int? = null,
    /**
     * Requested context window in tokens; `null` = the plan's value. It is always clamped down to
     * what the device's memory can hold, so asking for more than fits is harmless
     * (`docs/04-engine-api.md` §5).
     */
    val contextLength: Int? = null,
    /** Backend preference, honored only when [experimentalVulkan] is on; see [gpuLayerCount]. */
    val acceleration: AccelerationMode = AccelerationMode.AUTO,
    /**
     * Opt in to the GPU (Vulkan) backend (`docs/08-improvement-plan.md` §2 A3). It is off by default
     * and the accelerator is never selected automatically, because the driver on some devices makes
     * the process abort instead of degrading — so a session stays on the CPU until the user asks for
     * the GPU here.
     */
    val experimentalVulkan: Boolean = false,
    /**
     * Layers to offload to the accelerator; `null` = all layers when acceleration is on. Ignored
     * unless [experimentalVulkan] is set. The model's layer count is unknown before a load, so this
     * is a cap the load clamps to the model itself.
     */
    val gpuLayers: Int? = null,
    /**
     * KV-cache precision (`docs/08-improvement-plan.md` §5.3 D5). [KvCacheMode.F16] leaves the
     * engine's full-precision default untouched, so a device is only ever squeezed onto a quantized
     * cache when the user asks for it. A narrower cache fits a much longer context in the same
     * memory, at some quality cost.
     */
    val kvCache: KvCacheMode = KvCacheMode.F16,
) {
    /**
     * The `n_gpu_layers` value to request for this preference on [profile]
     * (`docs/08-improvement-plan.md` §2 A3). `0` keeps everything on the CPU, `-1` means "every
     * layer". Offloading is opt-in: without [experimentalVulkan] the count is always `0`, so a
     * device whose GPU driver misbehaves is only ever exposed to it on request. Once opted in,
     * [AccelerationMode.CPU] still keeps everything on the CPU, [AUTO] offloads only when [profile]
     * offers an accelerator, and [GPU] / [NPU] ask for one outright. The native side drops the
     * request to `0` when the matching module is not registered, so asking for an accelerator on a
     * device that cannot use it never fails a load.
     */
    fun gpuLayerCount(profile: DeviceProfile): Int? {
        if (!experimentalVulkan) {
            return 0
        }
        return when (acceleration) {
            AccelerationMode.CPU -> 0
            AccelerationMode.AUTO -> gpuLayers ?: if (profile.hasGpuAccelerator) ALL_LAYERS else 0
            AccelerationMode.GPU, AccelerationMode.NPU -> gpuLayers ?: ALL_LAYERS
        }
    }

    private companion object {
        /** `n_gpu_layers` meaning "offload the whole model" (`llama-model.cpp`). */
        const val ALL_LAYERS = -1
    }
}
