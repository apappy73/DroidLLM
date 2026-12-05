package com.droidllm.data.store

import com.droidllm.core.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The entry point to the persisted connection settings (`docs/03-sources-and-store.md` §7). Until the
 * user saves anything, reads return the defaults rather than `null`.
 *
 * The Hugging Face token is **not** in Room: it lives in a Keystore-backed [SecretStore]
 * (`docs/09-remote-providers.md` §4, decision R7). The domain type keeps the `hfToken` field so the
 * Settings screen is unchanged, but the value is read from — and written to — [secrets].
 */
class AppSettingsRepository(
    private val db: DroidLlmDatabase,
    private val secrets: SecretStore,
) {

    private val dao = db.appSettingsDao()

    /** The saved settings, or their defaults when nothing has been stored yet. */
    fun observe(): Flow<AppSettings> =
        dao.observe()
            .map { entity -> (entity?.toDomain() ?: AppSettings()).withStoredToken() }
            // `withStoredToken` may decrypt on a cold cache, so it must not run on the main thread.
            .flowOn(Dispatchers.IO)

    /**
     * The settings as they stand right now, for a caller that has to make a decision before the
     * flow has emitted (a download gate, for instance). Same fallback as [observe].
     */
    suspend fun current(): AppSettings = withContext(Dispatchers.IO) {
        (dao.find()?.toDomain() ?: AppSettings()).withStoredToken()
    }

    suspend fun save(settings: AppSettings): Unit = withContext(Dispatchers.IO) {
        secrets.put(SecretStore.HF_TOKEN, settings.hfToken?.takeIf(String::isNotBlank))
        dao.upsert(settings.toEntity())
    }

    /**
     * Moves a token written before the Keystore migration — the now-legacy `app_settings.hfToken`
     * column — into [secrets] and blanks the column (`docs/09-remote-providers.md` §4, R7). Reads
     * the legacy value once, so it is idempotent and a no-op when there is nothing to move. Called
     * once at startup.
     */
    suspend fun migrateLegacyToken(): Unit = withContext(Dispatchers.IO) {
        val entity = dao.find() ?: return@withContext
        val legacy = entity.hfToken ?: return@withContext
        if (!secrets.has(SecretStore.HF_TOKEN)) secrets.put(SecretStore.HF_TOKEN, legacy)
        dao.upsert(entity.copy(hfToken = null))
    }

    private fun AppSettings.withStoredToken() = copy(hfToken = secrets.get(SecretStore.HF_TOKEN))
}

private fun AppSettingsEntity.toDomain() =
    AppSettings(
        // The entity's `hfToken` is legacy plaintext; the live value comes from the secret store.
        hfToken = null,
        wifiOnly = wifiOnly ?: false,
        readAloud = readAloud ?: false,
        licenseAccepted = licenseAccepted ?: false,
    )

private fun AppSettings.toEntity() =
    AppSettingsEntity(
        // Never write the secret to Room; [save] stores it in the Keystore-backed SecretStore.
        hfToken = null,
        wifiOnly = wifiOnly,
        readAloud = readAloud,
        licenseAccepted = licenseAccepted,
    )
