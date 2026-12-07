package com.droidllm.data.store

import androidx.room.withTransaction
import com.droidllm.core.model.RemoteProvider
import com.droidllm.core.model.RemoteProviderKind
import com.droidllm.core.model.RemoteProviderModel
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The persisted side of remote providers (`docs/09-remote-providers.md` §4): the provider rows, their
 * cached model lists, and the API keys — the last held in a [SecretStore], never in Room.
 *
 * This type deliberately knows nothing about HTTP. `:data:sources` depends on `:data:store`, so the
 * network call that fills the model cache is orchestrated by the caller that sees both (the Providers
 * screen's view model).
 */
class RemoteProviderRepository(
    private val db: DroidLlmDatabase,
    private val secrets: SecretStore,
) {

    private val providers = db.remoteProviderDao()
    private val models = db.remoteProviderModelDao()

    /** Every provider, oldest first, with [RemoteProvider.hasKey] filled from the secret store. */
    fun observeProviders(): Flow<List<RemoteProvider>> =
        providers.observeAll()
            .map { rows -> rows.map { it.toDomain() } }
            // `hasKey` decrypts on a cold cache, so the mapping must not run on the main thread.
            .flowOn(Dispatchers.IO)

    /** Every cached model, across all providers. */
    fun observeModels(): Flow<List<RemoteProviderModel>> =
        models.observeAll().map { rows -> rows.map { it.toDomain() } }

    suspend fun find(id: Long): RemoteProvider? =
        withContext(Dispatchers.IO) { providers.find(id)?.toDomain() }

    /**
     * Stores the provider and, when [apiKey] is given, its key. Returns the new provider's id.
     */
    suspend fun add(
        displayName: String,
        baseUrl: String,
        kind: RemoteProviderKind = RemoteProviderKind.OPENAI_COMPATIBLE,
        apiKey: String? = null,
    ): Long = withContext(Dispatchers.IO) {
        val now = Instant.now().toEpochMilli()
        val id = providers.insert(
            RemoteProviderEntity(
                displayName = displayName.trim(),
                baseUrl = baseUrl.trim(),
                kind = kind.name,
                createdAt = now,
                updatedAt = now,
            ),
        )
        if (!apiKey.isNullOrBlank()) secrets.put(SecretStore.providerKey(id), apiKey)
        id
    }

    /**
     * Updates the provider's editable fields. [apiKey] `null` leaves the stored key alone; a blank
     * string clears it.
     */
    suspend fun update(
        id: Long,
        displayName: String,
        baseUrl: String,
        kind: RemoteProviderKind = RemoteProviderKind.OPENAI_COMPATIBLE,
        apiKey: String? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val existing = providers.find(id) ?: return@withContext
        providers.update(
            existing.copy(
                displayName = displayName.trim(),
                baseUrl = baseUrl.trim(),
                kind = kind.name,
                updatedAt = Instant.now().toEpochMilli(),
            ),
        )
        if (apiKey != null) secrets.put(SecretStore.providerKey(id), apiKey)
    }

    /** Removes the provider, its cached models (by cascade) and its stored key. */
    suspend fun remove(id: Long): Unit = withContext(Dispatchers.IO) {
        providers.find(id)?.let { providers.delete(it) }
        secrets.put(SecretStore.providerKey(id), null)
    }

    /** The provider's stored key, or `null`. */
    suspend fun apiKey(id: Long): String? = withContext(Dispatchers.IO) {
        secrets.get(SecretStore.providerKey(id))
    }

    /** Replaces a provider's cached model list with [modelIds], stamping each with the current time. */
    suspend fun replaceModels(providerId: Long, modelIds: List<String>): Unit =
        withContext(Dispatchers.IO) {
            // Delete-then-insert must be one transaction, or a crash between the two would leave the
            // provider with no cached models at all until the next refresh.
            db.withTransaction {
                val now = Instant.now().toEpochMilli()
                models.deleteFor(providerId)
                models.upsertAll(
                    modelIds.distinct().map { id ->
                        RemoteProviderModelEntity(
                            providerId = providerId,
                            modelId = id,
                            displayName = id,
                            supportsThinking = false,
                            contextLength = null,
                            lastSeenAt = now,
                        )
                    },
                )
            }
        }

    private fun RemoteProviderEntity.toDomain() = RemoteProvider(
        id = id,
        displayName = displayName,
        baseUrl = baseUrl,
        kind = RemoteProviderKind.entries.firstOrNull { it.name == kind }
            ?: RemoteProviderKind.OPENAI_COMPATIBLE,
        hasKey = secrets.has(SecretStore.providerKey(id)),
        createdAt = Instant.ofEpochMilli(createdAt),
        updatedAt = Instant.ofEpochMilli(updatedAt),
    )
}

private fun RemoteProviderModelEntity.toDomain() = RemoteProviderModel(
    providerId = providerId,
    modelId = modelId,
    displayName = displayName,
    supportsThinking = supportsThinking,
    contextLength = contextLength,
    lastSeenAt = Instant.ofEpochMilli(lastSeenAt),
)
