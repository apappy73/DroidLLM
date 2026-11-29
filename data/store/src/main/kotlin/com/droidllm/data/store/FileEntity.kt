package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room row for one GGUF file (`docs/03-sources-and-store.md` §7, `files` table).
 *
 * [typeIdsJson] keeps the raw tensor-type histogram so quant labels can be shown without re-parsing
 * the header; see [TypeHistogram].
 */
@Entity(
    tableName = "files",
    foreignKeys = [
        ForeignKey(
            entity = ModelEntity::class,
            parentColumns = ["id"],
            childColumns = ["modelId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("modelId")],
)
data class FileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val modelId: Long,
    /** [com.droidllm.core.model.FileRole] name. */
    val role: String,
    /** Split part index (`split.no`); `0` for non-split files. */
    val orderIndex: Int = 0,
    val fileName: String,
    val localPath: String,
    val sizeBytes: Long,
    val sha256: String? = null,
    val typeIdsJson: String? = null,
)
