package com.droidllm.core.model

/**
 * Device facts the router needs (`docs/02-router.md` §1).
 *
 * [availableRamBytes] is the budget the memory estimator is checked against: llama.cpp allocates
 * natively, so the ART heap class ([memoryClassMb]) is informational only — it is not the budget.
 * [hasVulkan] and [abi] are captured for the model-detail display and later offload decisions; the
 * v1 decision tree does not branch on them.
 */
data class DeviceProfile(
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val memoryClassMb: Int? = null,
    val hasVulkan: Boolean = false,
    val abi: String? = null,
)
