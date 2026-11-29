package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Reads and writes the single runtime-settings row (`docs/03-sources-and-store.md` §7). */
@Dao
interface RuntimeSettingsDao {

    /** The saved row, or `null` before anything has been saved; re-emits on every write. */
    @Query("SELECT * FROM runtime_settings WHERE id = 1")
    fun observe(): Flow<RuntimeSettingsEntity?>

    @Upsert
    suspend fun upsert(entity: RuntimeSettingsEntity)
}
