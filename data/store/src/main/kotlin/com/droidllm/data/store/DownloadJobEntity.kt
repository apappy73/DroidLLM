package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room row for a resumable download (`docs/03-sources-and-store.md` §7, `download_jobs` table).
 *
 * Persisted so an interrupted transfer can resume after process death (resume point + validator).
 */
@Entity(
    tableName = "download_jobs",
    foreignKeys = [
        ForeignKey(
            entity = ModelEntity::class,
            parentColumns = ["id"],
            childColumns = ["modelId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("modelId"), Index("fileId")],
)
data class DownloadJobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val modelId: Long,
    val fileId: Long,
    val sourceUrl: String,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long? = null,
    val etag: String? = null,
    /** [com.droidllm.core.model.DownloadStatus] name. */
    val status: String,
    val error: String? = null,
    val updatedAt: Long? = null,
)
