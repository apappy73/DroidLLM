package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Reads and writes for the `download_jobs` table (`docs/03-sources-and-store.md` §7). */
@Dao
interface DownloadJobDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: DownloadJobEntity): Long

    @Query("SELECT * FROM download_jobs WHERE id = :id")
    suspend fun findById(id: Long): DownloadJobEntity?

    @Query("SELECT * FROM download_jobs WHERE status IN (:statuses) ORDER BY updatedAt DESC")
    suspend fun findWithStatus(statuses: List<String>): List<DownloadJobEntity>

    @Query("SELECT * FROM download_jobs WHERE modelId = :modelId ORDER BY updatedAt DESC")
    suspend fun findByModel(modelId: Long): List<DownloadJobEntity>

    @Query(
        "UPDATE download_jobs SET bytesDownloaded = :bytesDownloaded, totalBytes = :totalBytes, " +
            "etag = :etag, status = :status, error = :error, updatedAt = :updatedAt WHERE id = :id",
    )
    suspend fun updateProgress(
        id: Long,
        bytesDownloaded: Long,
        totalBytes: Long?,
        etag: String?,
        status: String,
        error: String?,
        updatedAt: Long,
    )

    @Query("DELETE FROM download_jobs WHERE id = :id")
    suspend fun delete(id: Long)
}
