package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.RuntimeSettings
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

/** Exercises [RuntimeSettingsRepository] against a real in-memory Room database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RuntimeSettingsRepositoryTest {

    private lateinit var db: DroidLlmDatabase
    private lateinit var repository: RuntimeSettingsRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = RuntimeSettingsRepository(db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `reads fall back to the engine defaults before anything is saved`() = runTest {
        assertEquals(RuntimeSettings(), repository.observe().first())
    }

    @Test
    fun `save round-trips and stays a single row`() = runTest {
        repository.save(RuntimeSettings(nThreads = 6, contextLength = 8192))
        val stored = repository.observe().first()
        assertEquals(6, stored.nThreads)
        assertEquals(8192, stored.contextLength)

        // A second save overwrites the same row rather than adding one.
        repository.save(RuntimeSettings(nThreads = null, contextLength = null))
        val reset = repository.observe().first()
        assertNull(reset.nThreads)
        assertNull(reset.contextLength)
    }
}
