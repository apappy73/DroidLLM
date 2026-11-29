package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The single runtime-settings row (`docs/03-sources-and-store.md` §7). There is exactly one record,
 * pinned to [ID], so the runtime screen always reads and writes the same row.
 */
@Entity(tableName = "runtime_settings")
data class RuntimeSettingsEntity(
    @PrimaryKey val id: Int = ID,
    val nThreads: Int?,
    val contextLength: Int?,
) {
    companion object {
        /** The only valid key; `@Upsert` on this id keeps the table at one row. */
        const val ID = 1
    }
}
