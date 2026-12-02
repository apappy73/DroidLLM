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
    /**
     * When `true`, a download only starts while the device is on Wi-Fi
     * (`docs/08-improvement-plan.md` §3.3 B9). Model files are gigabytes, so the default is
     * `false` — the user opts in.
     */
    val wifiOnly: Boolean = false,
    /**
     * When `true`, a finished reply is read aloud through the platform text-to-speech engine
     * (`docs/08-improvement-plan.md` §4.1 C1). Off by default: speaking unprompted would be
     * intrusive, and the user opts in.
     */
    val readAloud: Boolean = false,
    /**
     * When `true`, the user has accepted the Hugging Face and ModelScope licensing terms that the
     * splash gate presents. Persisted because the splash is shown on every launch, so the gate
     * must ask only once.
     */
    val licenseAccepted: Boolean = false,
)
