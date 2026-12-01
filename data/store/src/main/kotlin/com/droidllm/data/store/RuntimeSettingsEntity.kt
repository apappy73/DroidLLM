package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * The single runtime-settings row (`docs/03-sources-and-store.md` §7). There is exactly one record,
 * pinned to [ID], so the runtime screen always reads and writes the same row.
 *
 * [acceleration] holds an `AccelerationMode` name; a `null` there (or an unknown name, after a
 * downgrade) reads back as `AUTO`. [experimentalVulkan] is `null` on a row written before the flag
 * existed, which reads back as "off" (`docs/08-improvement-plan.md` §2 A3). [kvCache] holds a
 * `KvCacheMode` name; a `null` (or unknown) reads back as the full-precision default
 * (`docs/08-improvement-plan.md` §5.3 D5).
 */
@Entity(tableName = "runtime_settings")
data class RuntimeSettingsEntity(
    @PrimaryKey val id: Int = ID,
    val nThreads: Int?,
    val contextLength: Int?,
    val acceleration: String?,
    val gpuLayers: Int?,
    val experimentalVulkan: Boolean?,
    val kvCache: String?,
) {
    companion object {
        /** The only valid key; `@Upsert` on this id keeps the table at one row. */
        const val ID = 1
    }
}
