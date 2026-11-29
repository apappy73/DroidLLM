package com.droidllm.data.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.ProjectorCandidate
import com.droidllm.core.model.ProjectorPairing
import com.droidllm.core.model.SourceType
import java.time.Instant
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

/**
 * Exercises [LocalModelRepository] against a real in-memory Room database, so the SQL, the foreign
 * keys and the transactions are all covered — not just the Kotlin logic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalModelRepositoryTest {

    private lateinit var db: DroidLlmDatabase
    private lateinit var repository: LocalModelRepository
    private var now = Instant.ofEpochMilli(1_000)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = LocalModelRepository(db) { now }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `add persists the model with its files and derives the whole-model size`() = runTest {
        val id = repository.add(
            model(
                files = listOf(
                    file("a-00001-of-00002.gguf", order = 0, size = 100),
                    file("a-00002-of-00002.gguf", order = 1, size = 250),
                ),
            ),
        )

        val stored = repository.findById(id)!!
        assertEquals(350, stored.sizeBytes)
        assertEquals(listOf(0, 1), stored.files.map { it.orderIndex })
        assertEquals(listOf(id, id), stored.files.map { it.modelId })
    }

    @Test
    fun `a single-file model is given the whole-model hash`() = runTest {
        val id = repository.add(model(files = listOf(file("a.gguf", size = 10, sha = "deadbeef"))))

        assertEquals("deadbeef", repository.findById(id)!!.sha256)
    }

    @Test
    fun `updateState records the state and clears a stale error`() = runTest {
        val id = repository.add(model())

        repository.updateState(id, ModelState.DOWNLOADING)
        assertEquals(ModelState.DOWNLOADING, repository.findById(id)!!.state)

        repository.updateState(id, ModelState.ERROR, error = "disk full")
        val errored = repository.findById(id)!!
        assertEquals(ModelState.ERROR, errored.state)
        assertEquals("disk full", errored.error)

        repository.updateState(id, ModelState.DOWNLOADED)
        assertNull(repository.findById(id)!!.error)
    }

    @Test
    fun `attachProjector links the language model to the projector`() = runTest {
        val lm = repository.add(model(name = "lm"))
        val projector = repository.add(model(name = "mmproj", role = FileRole.PROJECTOR))

        repository.attachProjector(lm, projector)

        val stored = repository.findById(lm)!!
        assertTrue(stored.hasVision)
        assertEquals(projector, stored.projectorModelId)
    }

    @Test
    fun `detachProjector clears the link without touching the projector row`() = runTest {
        val lm = repository.add(model(name = "lm"))
        val projector = repository.add(model(name = "mmproj", role = FileRole.PROJECTOR))
        repository.attachProjector(lm, projector)

        repository.detachProjector(lm)

        val stored = repository.findById(lm)!!
        assertFalse(stored.hasVision)
        assertNull(stored.projectorModelId)
        assertTrue(repository.findById(projector)!!.files.isNotEmpty())
    }

    @Test
    fun `deleting a projector unlinks it from the language model`() = runTest {
        val lm = repository.add(model(name = "lm"))
        val projector = repository.add(model(name = "mmproj", role = FileRole.PROJECTOR))
        repository.attachProjector(lm, projector)

        repository.deleteById(projector)

        val stored = repository.findById(lm)!!
        assertFalse(stored.hasVision)
        assertNull(stored.projectorModelId)
        assertNull(repository.findById(projector))
    }

    @Test
    fun `deleting a model cascades to its files`() = runTest {
        val id = repository.add(model(files = listOf(file("a.gguf", size = 10))))

        repository.deleteById(id)

        assertTrue(db.fileDao().findByModel(id).isEmpty())
    }

    @Test
    fun `markReadyIfComplete waits for every split part`() = runTest {
        val id = repository.add(
            model(files = listOf(file("a-00001-of-00002.gguf", role = FileRole.SPLIT_PART, order = 0))),
        )
        assertFalse(repository.markReadyIfComplete(id, expectedParts = 2))

        repository.replaceFiles(
            id,
            listOf(
                file("a-00001-of-00002.gguf", role = FileRole.SPLIT_PART, order = 0),
                file("a-00002-of-00002.gguf", role = FileRole.SPLIT_PART, order = 1),
            ),
        )
        assertTrue(repository.markReadyIfComplete(id, expectedParts = 2))

        assertEquals(ModelState.READY, repository.findById(id)!!.state)
    }

    @Test
    fun `observeAll emits the whole library`() = runTest {
        repository.add(model(name = "bravo"))
        repository.add(model(name = "alpha"))

        val names = repository.observeAll().first().map { it.displayName }.toSet()

        assertEquals(setOf("alpha", "bravo"), names)
    }

    // --- mmproj auto-pairing -------------------------------------------------------------------

    @Test
    fun `selectProjectorFor preselects the single compatible projector`() = runTest {
        val lm = repository.add(model(name = "Qwen3-VL-4B-Q4_K_M", architecture = "qwen35"))
        val projector = repository.add(
            model(name = "mmproj", role = FileRole.PROJECTOR, projectorType = "qwen3vl_merger"),
        )

        val pairing = repository.selectProjectorFor(lm)

        assertEquals(
            ProjectorPairing.Preselected(
                ProjectorCandidate(projector, "mmproj.gguf", projectorType = "qwen3vl_merger"),
            ),
            pairing,
        )
    }

    @Test
    fun `selectProjectorFor reports missing when no projector matches the family`() = runTest {
        val lm = repository.add(model(name = "lm", architecture = "gemma3"))
        repository.add(model(name = "mmproj", role = FileRole.PROJECTOR, projectorType = "qwen3vl_merger"))

        assertEquals(ProjectorPairing.Missing, repository.selectProjectorFor(lm))
    }

    @Test
    fun `selectProjectorFor offers a picker for several compatible projectors`() = runTest {
        val lm = repository.add(model(name = "lm", architecture = "qwen35"))
        val a = repository.add(model(name = "a", role = FileRole.PROJECTOR, projectorType = "qwen3vl_merger"))
        val b = repository.add(model(name = "b", role = FileRole.PROJECTOR, projectorType = "qwen3vl_merger"))

        val pairing = repository.selectProjectorFor(lm) as ProjectorPairing.Multiple

        assertEquals(
            setOf(
                ProjectorCandidate(a, "a.gguf", projectorType = "qwen3vl_merger"),
                ProjectorCandidate(b, "b.gguf", projectorType = "qwen3vl_merger"),
            ),
            pairing.candidates.toSet(),
        )
    }

    @Test
    fun `selectProjectorFor ignores language models when building candidates`() = runTest {
        val lm = repository.add(model(name = "lm", architecture = "qwen35"))
        // A language model carries no projectorType, so it is never offered as a projector.
        repository.add(model(name = "other-lm", architecture = "qwen35"))

        assertEquals(ProjectorPairing.Missing, repository.selectProjectorFor(lm))
    }

    // --- fixtures ------------------------------------------------------------------------------

    private fun model(
        name: String = "model",
        role: FileRole = FileRole.MAIN,
        architecture: String? = null,
        projectorType: String? = null,
        files: List<ModelFile> = listOf(file("$name.gguf", role = role)),
    ): LocalModel = LocalModel(
        displayName = name,
        sourceType = SourceType.LOCAL,
        architecture = architecture,
        projectorType = projectorType,
        state = ModelState.DISCOVERED,
        files = files,
    )

    private fun file(
        name: String,
        role: FileRole = FileRole.MAIN,
        order: Int = 0,
        size: Long = 10,
        sha: String? = null,
    ): ModelFile = ModelFile(
        role = role,
        orderIndex = order,
        fileName = name,
        localPath = "/models/$name",
        sizeBytes = size,
        sha256 = sha,
    )
}
