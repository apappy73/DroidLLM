package com.droidllm.data.store

import com.droidllm.core.model.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The entry point to the persisted connection settings (`docs/03-sources-and-store.md` §7). Until the
 * user saves anything, reads return the defaults rather than `null`.
 */
class AppSettingsRepository(private val db: DroidLlmDatabase) {

    private val dao = db.appSettingsDao()

    /** The saved settings, or their defaults when nothing has been stored yet. */
    fun observe(): Flow<AppSettings> = dao.observe().map { it?.toDomain() ?: AppSettings() }

    suspend fun save(settings: AppSettings) = dao.upsert(settings.toEntity())
}

private fun AppSettingsEntity.toDomain() = AppSettings(hfToken = hfToken)

private fun AppSettings.toEntity() = AppSettingsEntity(hfToken = hfToken)
