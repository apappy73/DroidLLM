package com.droidllm.data.store

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A user-configured remote provider (`docs/09-remote-providers.md` §4). The API key is **not** here:
 * it lives in Keystore-backed storage ([SecretStore]) under a key derived from [id], so Room never
 * holds a secret.
 */
@Entity(tableName = "remote_providers")
data class RemoteProviderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val displayName: String,
    val baseUrl: String,
    /** The [com.droidllm.core.model.RemoteProviderKind] name, stored as text. */
    val kind: String,
    val createdAt: Long,
    val updatedAt: Long,
)
