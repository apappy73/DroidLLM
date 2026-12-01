package com.droidllm.data.store

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Reads and writes the single app-settings row (`docs/03-sources-and-store.md` §7). */
@Dao
interface AppSettingsDao {

    /** The saved row, or `null` before anything has been saved; re-emits on every write. */
    @Query("SELECT * FROM app_settings WHERE id = 1")
    fun observe(): Flow<AppSettingsEntity?>

    /** The saved row read once, for a caller that needs the value before the flow emits. */
    @Query("SELECT * FROM app_settings WHERE id = 1")
    suspend fun find(): AppSettingsEntity?

    @Upsert
    suspend fun upsert(entity: AppSettingsEntity)
}
