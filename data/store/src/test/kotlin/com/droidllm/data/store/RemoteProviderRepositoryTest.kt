package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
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

/** Exercises [RemoteProviderRepository] against a real in-memory Room database and a fake key store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteProviderRepositoryTest {

    private lateinit var db: DroidLlmDatabase
    private lateinit var secrets: FakeSecretStore
    private lateinit var repository: RemoteProviderRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        secrets = FakeSecretStore()
        repository = RemoteProviderRepository(db, secrets)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `add stores the provider and keeps the key out of Room`() = runTest {
        val id = repository.add("OpenAI", "https://api.openai.com/v1", apiKey = "sk_secret")

        val provider = repository.observeProviders().first().single()
        assertEquals(id, provider.id)
        assertEquals("OpenAI", provider.displayName)
        assertEquals("https://api.openai.com/v1", provider.baseUrl)
        assertTrue(provider.hasKey)

        // The secret lives in the key store, not the provider row.
        assertEquals("sk_secret", repository.apiKey(id))
        assertEquals("sk_secret", secrets.get(SecretStore.providerKey(id)))
    }

    @Test
    fun `add without a key leaves hasKey false`() = runTest {
        val id = repository.add("Local box", "http://box:4000/v1")

        assertFalse(repository.find(id)!!.hasKey)
        assertNull(repository.apiKey(id))
    }

    @Test
    fun `update with a null key keeps the stored key`() = runTest {
        val id = repository.add("OpenAI", "https://api.openai.com/v1", apiKey = "sk_secret")

        repository.update(id, "OpenAI (prod)", "https://api.openai.com/v1", apiKey = null)

        val provider = repository.find(id)!!
        assertEquals("OpenAI (prod)", provider.displayName)
        assertTrue(provider.hasKey)
        assertEquals("sk_secret", repository.apiKey(id))
    }

    @Test
    fun `update with a blank key clears the stored key`() = runTest {
        val id = repository.add("OpenAI", "https://api.openai.com/v1", apiKey = "sk_secret")

        repository.update(id, "OpenAI", "https://api.openai.com/v1", apiKey = "")

        assertFalse(repository.find(id)!!.hasKey)
        assertNull(repository.apiKey(id))
    }

    @Test
    fun `replaceModels swaps the cached list wholesale`() = runTest {
        val id = repository.add("OpenAI", "https://api.openai.com/v1")

        repository.replaceModels(id, listOf("gpt-4o", "gpt-4o-mini"))
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), repository.observeModels().first().map { it.modelId }.sorted())

        repository.replaceModels(id, listOf("gpt-4o"))
        assertEquals(listOf("gpt-4o"), repository.observeModels().first().map { it.modelId })
    }

    @Test
    fun `remove deletes the provider, its models and its key`() = runTest {
        val id = repository.add("OpenAI", "https://api.openai.com/v1", apiKey = "sk_secret")
        repository.replaceModels(id, listOf("gpt-4o"))

        repository.remove(id)

        assertTrue(repository.observeProviders().first().isEmpty())
        assertTrue(repository.observeModels().first().isEmpty())
        assertNull(secrets.get(SecretStore.providerKey(id)))
    }

    @Test
    fun `find returns null for a missing provider`() = runTest {
        assertNull(repository.find(999L))
    }
}
