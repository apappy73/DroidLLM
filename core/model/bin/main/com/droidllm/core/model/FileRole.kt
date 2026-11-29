package com.droidllm.core.model

/**
 * What a file on disk contributes to a [LocalModel] (`docs/03-sources-and-store.md` §7, `files.role`).
 *
 * A single-file model has one [MAIN] file; a split model has one [SPLIT_PART] per shard, ordered by
 * `split.no`. [LocalModel.state] reaches [ModelState.READY] only once the whole set is present.
 */
enum class FileRole {
    /** The single file of a non-split model. */
    MAIN,

    /** One shard of a split model; ordered by `orderIndex` (`split.no`). */
    SPLIT_PART,

    /** The `mmproj` file of a projector row. */
    PROJECTOR,
}
