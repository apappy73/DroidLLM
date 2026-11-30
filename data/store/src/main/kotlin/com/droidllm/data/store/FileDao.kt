package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

/** Reads and writes for the `files` table (`docs/03-sources-and-store.md` §7). */
@Dao
interface FileDao {

    @Insert
    suspend fun insert(file: FileEntity): Long

    @Insert
    suspend fun insertAll(files: List<FileEntity>): List<Long>

    @Update
    suspend fun update(file: FileEntity)

    @Query("SELECT * FROM files WHERE modelId = :modelId ORDER BY orderIndex ASC")
    suspend fun findByModel(modelId: Long): List<FileEntity>

    @Query("DELETE FROM files WHERE modelId = :modelId")
    suspend fun deleteByModel(modelId: Long)
}
