package com.droidllm.core.model

/**
 * One GGUF file belonging to a [LocalModel] (`docs/03-sources-and-store.md` §7, `files` table).
 *
 * [LocalModel.files] holds one entry for a single-file model and N for a split one, distinguished by
 * [role] + [orderIndex].
 */
data class ModelFile(
    /** Primary key; `0` means "not yet persisted". */
    val id: Long = 0L,
    /** Owning model's [LocalModel.id]; `0` when transient. */
    val modelId: Long = 0L,
    val role: FileRole,
    /** Split part index (`split.no`); `0` for non-split files. */
    val orderIndex: Int = 0,
    val fileName: String,
    /** Absolute path in app-private storage, or a persisted content-URI string. */
    val localPath: String,
    val sizeBytes: Long,
    /** Per-file SHA-256; `null` until known (or when the source does not expose one). */
    val sha256: String? = null,
    /** Tensor-type histogram from the parsed header; `null` until the file is parsed. */
    val quantization: QuantizationInfo? = null,
)
