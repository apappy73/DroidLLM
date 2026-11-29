package com.droidllm.core.model

/**
 * The user-tunable runtime knobs (`docs/06-ux-flows.md` §4). These are global defaults applied when a
 * model is loaded, not per-chat state.
 *
 * A `null` field means "let the engine decide": the value the router/engine would have picked on its
 * own. Both fields are load-time settings — changing either one reloads the model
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
)
