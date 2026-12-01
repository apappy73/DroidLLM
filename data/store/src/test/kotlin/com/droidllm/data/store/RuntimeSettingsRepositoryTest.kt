package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.AccelerationMode
import com.droidllm.core.model.KvCacheMode
import com.droidllm.core.model.RuntimeSettings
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
        repository.save(
            RuntimeSettings(
                nThreads = 6,
                contextLength = 8192,
                acceleration = AccelerationMode.GPU,
                experimentalVulkan = true,
                gpuLayers = 24,
                kvCache = KvCacheMode.PQ2_0M,
            ),
        )
        val stored = repository.observe().first()
        assertEquals(6, stored.nThreads)
        assertEquals(8192, stored.contextLength)
        assertEquals(AccelerationMode.GPU, stored.acceleration)
        assertTrue(stored.experimentalVulkan)
        assertEquals(24, stored.gpuLayers)
        assertEquals(KvCacheMode.PQ2_0M, stored.kvCache)

        // A second save overwrites the same row rather than adding one.
        repository.save(RuntimeSettings(nThreads = null, contextLength = null))
        val reset = repository.observe().first()
        assertNull(reset.nThreads)
        assertNull(reset.contextLength)
        // Acceleration is non-null and defaults back to AUTO when the row omits it, and the
        // experimental toggle defaults back to off.
        assertEquals(AccelerationMode.AUTO, reset.acceleration)
        assertFalse(reset.experimentalVulkan)
        assertNull(reset.gpuLayers)
        // The KV-cache preset defaults back to full precision when the row omits it.
        assertEquals(KvCacheMode.F16, reset.kvCache)
    }
}
