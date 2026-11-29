package com.droidllm.core.model

/**
 * The local model lifecycle (`docs/03-sources-and-store.md` §9):
 *
 * ```
 * DISCOVERED → DOWNLOADING → DOWNLOADED → IMPORTED → READY
 *       └──────────────────────────────────────────────► ERROR
 * ```
 *
 * [IMPORTED] means parsed + validated (and paired, if it needs a projector); [READY] additionally
 * means every split part is present and all hashes verified, so the model can be loaded.
 */
enum class ModelState {
    /** Known to the store but no bytes fetched yet. */
    DISCOVERED,

    /** A download job is in flight. */
    DOWNLOADING,

    /** Bytes are on disk, not yet parsed. */
    DOWNLOADED,

    /** Parsed + validated, and paired with its projector when it needs one. */
    IMPORTED,

    /** All split parts present and hashes verified — loadable. */
    READY,

    /** Failed; see [LocalModel.error] for the reason. */
    ERROR,
}
