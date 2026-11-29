package com.droidllm.core.model

/**
 * A model licence: shown for display and attribution, and used to gate downloads
 * (`docs/03-sources-and-store.md` §8).
 */
data class License(
    val name: String,
    val url: String? = null,
    /** `true` for gated repos: the user must accept the licence before the download starts. */
    val requiresAcceptance: Boolean = false,
)
