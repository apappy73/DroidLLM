package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Reads and writes the cached model list of each provider (`docs/09-remote-providers.md` §4). */
@Dao
interface RemoteProviderModelDao {

    /** Every cached model, across providers; the caller groups them by `providerId`. */
    @Query("SELECT * FROM remote_models ORDER BY modelId ASC")
    fun observeAll(): Flow<List<RemoteProviderModelEntity>>

    @Upsert
    suspend fun upsertAll(entities: List<RemoteProviderModelEntity>)

    @Query("DELETE FROM remote_models WHERE providerId = :providerId")
    suspend fun deleteFor(providerId: Long)
}
