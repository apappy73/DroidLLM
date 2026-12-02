package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The single app-settings row (`docs/03-sources-and-store.md` §7). There is exactly one record,
 * pinned to [ID], so every screen reads and writes the same row.
 */
@Entity(tableName = "app_settings")
data class AppSettingsEntity(
    @PrimaryKey val id: Int = ID,
    val hfToken: String?,
    /** `null` on rows written before `MIGRATION_6_7`, read back as `false` ("off"). */
    val wifiOnly: Boolean?,
    /** `null` on rows written before `MIGRATION_7_8`, read back as `false` ("off"). */
    val readAloud: Boolean?,
    /** `null` on rows written before `MIGRATION_9_10`, read back as `false` ("not accepted"). */
    val licenseAccepted: Boolean?,
) {
    companion object {
        /** The only valid key; `@Upsert` on this id keeps the table at one row. */
        const val ID = 1
    }
}
