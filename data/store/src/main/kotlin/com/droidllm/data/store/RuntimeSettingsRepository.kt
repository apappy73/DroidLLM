package com.droidllm.data.store

import com.droidllm.core.model.RuntimeSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The entry point to the persisted runtime knobs (`docs/03-sources-and-store.md` §7). Until the user
 * saves anything, reads return the engine defaults rather than `null`.
 */
class RuntimeSettingsRepository(private val db: DroidLlmDatabase) {

    private val dao = db.runtimeSettingsDao()

    /** The saved knobs, or their defaults when nothing has been stored yet. */
    fun observe(): Flow<RuntimeSettings> = dao.observe().map { it?.toDomain() ?: RuntimeSettings() }

    suspend fun save(settings: RuntimeSettings) = dao.upsert(settings.toEntity())
}

private fun RuntimeSettingsEntity.toDomain() = RuntimeSettings(
    nThreads = nThreads,
    contextLength = contextLength,
)

private fun RuntimeSettings.toEntity() = RuntimeSettingsEntity(
    nThreads = nThreads,
    contextLength = contextLength,
)
