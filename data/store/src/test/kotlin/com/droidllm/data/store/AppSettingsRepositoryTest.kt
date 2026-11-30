package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    private lateinit var repository: AppSettingsRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = AppSettingsRepository(db)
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
}
