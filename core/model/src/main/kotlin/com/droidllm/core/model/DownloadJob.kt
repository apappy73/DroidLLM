package com.droidllm.core.model

import java.time.Instant

/** State of a download job (`docs/03-sources-and-store.md` §5/§7, `download_jobs.status`). */
enum class DownloadStatus {
    /** Queued, not started. */
    PENDING,

    /** Transferring. */
    RUNNING,

    /** Interrupted (paused by the user or by connectivity), resumable. */
    PAUSED,

    /** Fully transferred and hash-verified; the file has been committed. */
    COMPLETED,

    FAILED,

    CANCELED,
}

/**
 * A resumable download for one [ModelFile], persisted so it survives process death
 * (`docs/03-sources-and-store.md` §5/§7, `download_jobs` table).
 */
data class DownloadJob(
    /** Primary key; `0` means "not yet persisted". */
    val id: Long = 0L,
    val modelId: Long,
    val fileId: Long,
    val sourceUrl: String,
    /** Resume point: bytes already written to the temp file. */
    val bytesDownloaded: Long = 0L,
    /** `Content-Length`, or `null` when the server does not report one. */
    val totalBytes: Long? = null,
    /** `ETag` / `Last-Modified`, so a changed file restarts instead of resuming onto stale bytes. */
    val etag: String? = null,
    val status: DownloadStatus = DownloadStatus.PENDING,
    /** Human-readable reason when [status] is [DownloadStatus.FAILED]. */
    val error: String? = null,
    val updatedAt: Instant? = null,
)
