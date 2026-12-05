package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises [AppSettingsRepository] against a real in-memory Room database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppSettingsRepositoryTest {

    private lateinit var db: DroidLlmDatabase
    private lateinit var secrets: SecretStore
    private lateinit var repository: AppSettingsRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        secrets = FakeSecretStore()
        repository = AppSettingsRepository(db, secrets)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `reads fall back to the defaults before anything is saved`() = runTest {
        val settings = repository.observe().first()
        assertEquals(AppSettings(), settings)
        assertNull(settings.hfToken)
    }

    @Test
    fun `save round-trips the token and stays a single row`() = runTest {
        repository.save(AppSettings(hfToken = "hf_read_token"))
        assertEquals("hf_read_token", repository.observe().first().hfToken)

        // A second save overwrites the same row rather than adding one.
        repository.save(AppSettings(hfToken = "hf_other_token"))
        assertEquals("hf_other_token", repository.observe().first().hfToken)
        db.query("SELECT COUNT(*) FROM app_settings", null).use { cursor ->
            cursor.moveToFirst()
            assertEquals(1, cursor.getInt(0))
        }
    }

    @Test
    fun `clearing the token is stored as null`() = runTest {
        repository.save(AppSettings(hfToken = "hf_read_token"))
        repository.save(AppSettings(hfToken = null))
        assertNull(repository.observe().first().hfToken)
    }

    @Test
    fun `wifi-only defaults to off and round-trips`() = runTest {
        assertFalse(repository.observe().first().wifiOnly)

        repository.save(AppSettings(wifiOnly = true))
        assertTrue(repository.observe().first().wifiOnly)

        repository.save(AppSettings(wifiOnly = false))
        assertFalse(repository.observe().first().wifiOnly)
    }

    @Test
    fun `read-aloud defaults to off and round-trips`() = runTest {
        assertFalse(repository.observe().first().readAloud)

        repository.save(AppSettings(readAloud = true))
        assertTrue(repository.observe().first().readAloud)

        repository.save(AppSettings(readAloud = false))
        assertFalse(repository.observe().first().readAloud)
    }

    @Test
    fun `saving the token leaves the wifi-only preference alone`() = runTest {
        repository.save(AppSettings(wifiOnly = true))

        repository.save(repository.current().copy(hfToken = "hf_read_token"))

        val settings = repository.observe().first()
        assertEquals("hf_read_token", settings.hfToken)
        assertTrue(settings.wifiOnly)
    }

    @Test
    fun `current reads the saved row without waiting for the flow`() = runTest {
        repository.save(AppSettings(hfToken = "hf_x", wifiOnly = true))

        val settings = repository.current()

        assertEquals("hf_x", settings.hfToken)
        assertTrue(settings.wifiOnly)
    }

    @Test
    fun `the token never lands in the settings row`() = runTest {
        repository.save(AppSettings(hfToken = "hf_read_token"))

        // The secret is in the encrypted store; Room's legacy column is left blank (R7).
        assertEquals("hf_read_token", secrets.get(SecretStore.HF_TOKEN))
        db.query("SELECT hfToken FROM app_settings", null).use { cursor ->
            cursor.moveToFirst()
            assertTrue(cursor.isNull(0))
        }
    }

    @Test
    fun `migrateLegacyToken moves a pre-Keystore token into the encrypted store`() = runTest {
        // Simulate a row written before R7: the plaintext token sits in the app_settings column.
        db.appSettingsDao().upsert(
            AppSettingsEntity(
                hfToken = "hf_legacy",
                wifiOnly = null,
                readAloud = null,
                licenseAccepted = null,
            ),
        )

        repository.migrateLegacyToken()

        assertEquals("hf_legacy", secrets.get(SecretStore.HF_TOKEN))
        assertEquals("hf_legacy", repository.observe().first().hfToken)
        db.query("SELECT hfToken FROM app_settings", null).use { cursor ->
            cursor.moveToFirst()
            assertTrue(cursor.isNull(0))
        }
    }
}
