package com.droidllm.core.model

/**
 * User-level connection settings (`docs/06-ux-flows.md` §1, Settings). They are global — shared by
 * every remote source — and independent of whichever model happens to be loaded.
 */
data class AppSettings(
    /**
     * A Hugging Face user access token, sent as `Authorization: Bearer …` so gated repositories can
     * be searched, listed and downloaded (`docs/06-ux-flows.md` §2). `null` means no token is set,
     * which leaves open repositories working and gated ones blocked.
     */
    val hfToken: String? = null,
)
