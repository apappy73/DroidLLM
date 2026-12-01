package com.droidllm.core.model

/**
 * Device facts the router needs (`docs/02-router.md` §1).
 *
 * [availableRamBytes] is the budget the memory estimator is checked against: llama.cpp allocates
 * natively, so the ART heap class ([memoryClassMb]) is informational only — it is not the budget.
 * [abi] is captured for the model-detail display.
 *
 * The acceleration flags are the **capability ladder** of `docs/08-improvement-plan.md` §2 A3: they
 * say which ggml backends this device could run, so the runtime screen can offer "GPU" / "NPU"
 * before anything is loaded. A flag being set means the *device* supports the backend, not that this
 * build compiled it in; the native side falls back to the CPU when the matching module is absent.
 */
data class DeviceProfile(
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val memoryClassMb: Int? = null,
    /** The device reports a Vulkan driver (Tier 2 of the ladder). */
    val hasVulkan: Boolean = false,
    /** Hexagon NPU (Tier 3); `null` when it cannot be determined or is absent. */
    val hexagonVersion: Int? = null,
    val abi: String? = null,
) {
    /** Whether a GPU backend (Vulkan) is a candidate on this device. */
    val hasGpuAccelerator: Boolean get() = hasVulkan

    /** Whether an NPU backend is a candidate on this device. */
    val hasNpuAccelerator: Boolean get() = hexagonVersion != null
}
