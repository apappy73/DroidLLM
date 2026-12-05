package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * One model a provider advertises, cached from `GET {baseUrl}/models` (`docs/09-remote-providers.md`
 * §4). A row is deleted with its provider; a refresh replaces a provider's rows wholesale, so the
 * cache never accumulates stale ids.
 */
@Entity(
    tableName = "remote_models",
    primaryKeys = ["providerId", "modelId"],
    foreignKeys = [
        ForeignKey(
            entity = RemoteProviderEntity::class,
            parentColumns = ["id"],
            childColumns = ["providerId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("providerId")],
)
data class RemoteProviderModelEntity(
    val providerId: Long,
    val modelId: String,
    val displayName: String,
    val supportsThinking: Boolean,
    val contextLength: Int?,
    val lastSeenAt: Long,
)
