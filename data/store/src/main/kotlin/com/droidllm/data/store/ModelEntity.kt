package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room row for a model in the local library (`docs/03-sources-and-store.md` §7, `models` table).
 *
 * Enum-typed columns ([sourceType], [state]) are stored by name; timestamps are epoch milliseconds.
 * The domain shape is [com.droidllm.core.model.LocalModel]; see [toDomain].
 */
@Entity(
    tableName = "models",
    // Back the library's hot reads: `findByState` filters on `state`, `findProjectors` on
    // `projectorType`, and every library query orders by `updatedAt`.
    indices = [Index("state"), Index("projectorType"), Index("updatedAt")],
)
data class ModelEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val displayName: String,
    /** [com.droidllm.core.model.SourceType] name. */
    val sourceType: String,
    /** `owner/name`, or `null` for a local import. */
    val repoId: String? = null,
    val revision: String? = null,
    val architecture: String? = null,
    val contextLength: Int? = null,
    val chatTemplate: String? = null,
    val hasVision: Boolean = false,
    val prismFormats: Boolean = false,
    val projectorType: String? = null,
    val projectorModelId: Long? = null,
    val sizeBytes: Long = 0L,
    val sha256: String? = null,
    val licenseName: String? = null,
    val licenseUrl: String? = null,
    val licenseRequiresAcceptance: Boolean = false,
    /** [com.droidllm.core.model.ModelState] name. */
    val state: String,
    val error: String? = null,
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
)
