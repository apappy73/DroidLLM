package com.droidllm.data.store

import androidx.room.Embedded
import androidx.room.Relation

/**
 * A [ModelEntity] with its ordered files — the persisted form of
 * [com.droidllm.core.model.LocalModel].
 */
data class ModelWithFiles(
    @Embedded val model: ModelEntity,
    @Relation(parentColumn = "id", entityColumn = "modelId")
    val files: List<FileEntity>,
)
