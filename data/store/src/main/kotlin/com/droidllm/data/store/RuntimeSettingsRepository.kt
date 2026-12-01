package com.droidllm.data.store

import com.droidllm.core.model.AccelerationMode
import com.droidllm.core.model.KvCacheMode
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
    // A null or unrecognised name (a row written by a newer build, then downgraded) reads as AUTO.
    acceleration = runCatching { AccelerationMode.valueOf(acceleration.orEmpty()) }
        .getOrDefault(AccelerationMode.AUTO),
    // A row written before the flag existed has null here; absence means "off".
    experimentalVulkan = experimentalVulkan ?: false,
    gpuLayers = gpuLayers,
    // A null or unrecognised name reads back as the full-precision default, so an upgrade never
    // silently quantizes the cache.
    kvCache = runCatching { KvCacheMode.valueOf(kvCache.orEmpty()) }
        .getOrDefault(KvCacheMode.F16),
)

private fun RuntimeSettings.toEntity() = RuntimeSettingsEntity(
    nThreads = nThreads,
    contextLength = contextLength,
    acceleration = acceleration.name,
    gpuLayers = gpuLayers,
    experimentalVulkan = experimentalVulkan,
    kvCache = kvCache.name,
)
