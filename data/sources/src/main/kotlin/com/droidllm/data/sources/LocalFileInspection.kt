package com.droidllm.data.sources

import com.droidllm.core.model.GgufInfo

/** What a picked `.gguf` turned out to be (`docs/06-ux-flows.md` §3). */
enum class LocalFileKind {
    /** A single-file language model. */
    LANGUAGE_MODEL,

    /** One shard of a split model (`split.count` > 1); needs its siblings. */
    SPLIT_PART,

    /** An `mmproj` vision projector; pair it with a language model to enable vision. */
    PROJECTOR,
}

/**
 * A parsed, classified, not-yet-persisted local file.
 *
 * Carries everything the import UI and the router need; persistence goes through
 * [LocalFileSource.import]. [documentUri] is the persisted `content://` string, which is what the
 * store keeps as `ModelFile.localPath` (`docs/03-sources-and-store.md` §7).
 */
data class LocalFileInspection(
    val documentUri: String,
    /** `general.name`, else the document's display name, else its last path segment. */
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val kind: LocalFileKind,
    /** The full parsed header — architecture, quant histogram, context length, projector facts. */
    val info: GgufInfo,
) {
    /** This shard's `split.no`, or `0` when the file is not split. */
    val partIndex: Int get() = info.split?.no ?: 0

    /** `split.count` — how many shards the model has, or `1` when it is not split. */
    val partCount: Int get() = info.split?.count ?: 1

    /** True when this projector declares a vision encoder (audio-only projectors do not). */
    val hasVisionEncoder: Boolean get() = info.projector?.hasVisionEncoder == true
}
