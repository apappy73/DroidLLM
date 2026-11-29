package com.droidllm.core.model

/**
 * Where a model in the library came from (`docs/03-sources-and-store.md`).
 *
 * All three sources feed one validated store, so once a model is in the store the rest of the app
 * no longer knows or cares where it came from. This type is therefore informational — used for
 * display and attribution, never for behaviour.
 */
enum class SourceType {
    /** Hugging Face (`docs/03-sources-and-store.md` §2). */
    HUGGING_FACE,

    /** ModelScope (`docs/03-sources-and-store.md` §3). */
    MODEL_SCOPE,

    /** Imported from device storage via SAF (`docs/03-sources-and-store.md` §4). */
    LOCAL,
}
