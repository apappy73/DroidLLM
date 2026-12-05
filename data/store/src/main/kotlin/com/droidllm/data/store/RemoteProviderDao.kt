package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** Reads and writes configured remote providers (`docs/09-remote-providers.md` §4). */
@Dao
interface RemoteProviderDao {

    /** Every provider, oldest first; re-emits on every write. */
    @Query("SELECT * FROM remote_providers ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<RemoteProviderEntity>>

    @Query("SELECT * FROM remote_providers WHERE id = :id")
    suspend fun find(id: Long): RemoteProviderEntity?

    @Insert
    suspend fun insert(entity: RemoteProviderEntity): Long

    @Update
    suspend fun update(entity: RemoteProviderEntity)

    /** Deletes the provider; its cached models go with it through the foreign key's cascade. */
    @Delete
    suspend fun delete(entity: RemoteProviderEntity)
}
