package com.droidllm.data.sources

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.gguf.ByteArraySource
import com.droidllm.core.gguf.GgufParseException
import com.droidllm.core.gguf.GgufReader
import com.droidllm.core.gguf.ParseLimits
import com.droidllm.core.gguf.SeekableSource
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.GgmlType
import com.droidllm.core.model.GgufHeader
import com.droidllm.core.model.GgufInfo
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.ProjectorInfo
import com.droidllm.core.model.QuantizationInfo
import com.droidllm.core.model.SplitInfo
import com.droidllm.core.model.SourceType
import com.droidllm.data.store.DroidLlmDatabase
import com.droidllm.data.store.LocalModelRepository
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Covers inspect → classify → import. The parser is faked ([GgufReader]), so these tests exercise the
 * classification, grouping and persistence rather than GGUF byte parsing — which `:core:gguf`
 * already owns.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalFileSourceTest {

    private lateinit var db: DroidLlmDatabase
    private lateinit var repository: LocalModelRepository
    private lateinit var projectorDir: File
    private val parsed = ArrayDeque<GgufInfo>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = LocalModelRepository(db)
        projectorDir = File(
            ApplicationProvider.getApplicationContext<Context>().filesDir,
            "projectors",
        )
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `classifies a single-file language model`() = runTest {
        parsed += info(name = "Qwen3 4B")

        val inspection = source().inspect(uri("qwen3-4b-Q4_K_M.gguf"))

        assertEquals(LocalFileKind.LANGUAGE_MODEL, inspection.kind)
        assertEquals("Qwen3 4B", inspection.displayName)
        assertEquals("qwen3-4b-Q4_K_M.gguf", inspection.fileName)
        assertEquals(1, inspection.partCount)
    }

    @Test
    fun `classifies an mmproj projector and exposes its vision flag`() = runTest {
        parsed += info(
            name = "mmproj-Qwen3-VL",
            projector = ProjectorInfo(
                isProjector = true,
                projectorType = "qwen3vl_merger",
                hasVisionEncoder = true,
                hasAudioEncoder = false,
            ),
        )

        val inspection = source().inspect(uri("mmproj-Qwen3-VL.gguf"))

        assertEquals(LocalFileKind.PROJECTOR, inspection.kind)
        assertTrue(inspection.hasVisionEncoder)
    }

    @Test
    fun `classifies a shard of a split model`() = runTest {
        parsed += info(name = "Split Model", split = SplitInfo(no = 1, count = 3, tensorsCount = 90))

        val inspection = source().inspect(uri("split-00002-of-00003.gguf"))

        assertEquals(LocalFileKind.SPLIT_PART, inspection.kind)
        assertEquals(1, inspection.partIndex)
        assertEquals(3, inspection.partCount)
    }

    @Test
    fun `importing a single file lands it READY`() = runTest {
        parsed += info(name = "Qwen3 4B")

        val id = source().import(uri("qwen3-4b-Q4_K_M.gguf"))

        val model = repository.findById(id)!!
        assertEquals(ModelState.READY, model.state)
        assertEquals(SourceType.LOCAL, model.sourceType)
        assertEquals("Qwen3 4B", model.displayName)
        assertEquals("llama", model.architecture)
        val file = model.files.single()
        assertEquals(FileRole.MAIN, file.role)
        assertEquals("content://test/qwen3-4b-Q4_K_M.gguf", file.localPath)
    }

    @Test
    fun `importing a projector copies it into app storage and keeps it unlinked`() = runTest {
        parsed += info(
            name = "mmproj",
            projector = ProjectorInfo(true, "qwen3vl_merger", hasVisionEncoder = true, hasAudioEncoder = false),
        )

        val id = source().import(uri("mmproj.gguf"))

        val model = repository.findById(id)!!
        assertEquals(ModelState.IMPORTED, model.state)
        assertEquals("qwen3vl_merger", model.projectorType)
        assertEquals(FileRole.PROJECTOR, model.files.single().role)
        // mtmd opens the mmproj by path, so the row must hold the app-private copy — never the
        // content URI the user picked.
        val copy = File(model.files.single().localPath)
        assertEquals(projectorDir, copy.parentFile)
        assertTrue(copy.exists())
    }

    @Test
    fun `importing a projector pairs it with the single model it matches`() = runTest {
        parsed += info(
            name = "mmproj-Bonsai",
            projector = ProjectorInfo(true, "qwen3vl_merger", hasVisionEncoder = true, hasAudioEncoder = false),
        )
        parsed += info(name = "Ternary Bonsai 2B", architecture = "qwen35")

        // Picked projector first: the pair must still be made once both picks have landed.
        val projectorId = source().import(uri("Ternary-Bonsai-2-4B-mmproj-Q8_0.gguf"))
        val languageModelId = source().import(uri("Ternary-Bonsai-2-4B-PQ2_0.gguf"))

        val languageModel = repository.findById(languageModelId)!!
        assertEquals(projectorId, languageModel.projectorModelId)
        assertTrue(languageModel.hasVision)
    }

    @Test
    fun `importing every shard at once yields one READY model`() = runTest {
        val split = SplitInfo(no = 0, count = 2, tensorsCount = 60)
        parsed += info(name = "Split Model", split = split)
        parsed += info(name = "Split Model", split = split.copy(no = 1))

        val ids = source().importAll(listOf(uri("split-00001-of-00002.gguf"), uri("split-00002-of-00002.gguf")))

        assertEquals(1, ids.size)
        val model = repository.findById(ids.single())!!
        assertEquals(ModelState.READY, model.state)
        assertEquals(listOf(0, 1), model.files.map { it.orderIndex })
        assertTrue(model.files.all { it.role == FileRole.SPLIT_PART })
    }

    @Test
    fun `an incomplete split set stays IMPORTED`() = runTest {
        parsed += info(name = "Split Model", split = SplitInfo(no = 0, count = 3, tensorsCount = 90))

        val id = source().import(uri("split-00001-of-00003.gguf"))

        assertEquals(ModelState.IMPORTED, repository.findById(id)!!.state)
    }

    @Test
    fun `a corrupt file fails the import and persists nothing`() = runTest {
        parsed += info()
        val failing = object : GgufReader {
            override fun read(source: SeekableSource, limits: ParseLimits): GgufInfo =
                throw GgufParseException(GgufParseException.Reason.NOT_GGUF, "not a GGUF file")
        }

        assertThrows(GgufParseException::class.java) {
            kotlinx.coroutines.runBlocking { source(failing).import(uri("corrupt.gguf")) }
        }
        assertTrue(repository.observeAll().first().isEmpty())
    }

    // --- fixtures ------------------------------------------------------------------------------

    private fun source(reader: GgufReader = QueuedReader(parsed)): LocalFileSource = LocalFileSource(
        repository = repository,
        resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver,
        projectorDirectory = projectorDir,
        reader = reader,
        openSource = { ByteArraySource(ByteArray(0)) },
    )

    private fun uri(name: String): Uri = Uri.parse("content://test/$name")

    private fun info(
        name: String = "Model",
        architecture: String? = "llama",
        split: SplitInfo? = null,
        projector: ProjectorInfo? = null,
        histogram: Map<Int, Long> = mapOf(GgmlType.Q4_K.id to 10L),
    ): GgufInfo = GgufInfo(
        header = GgufHeader(version = 3, tensorCount = 10, metadataKvCount = 5, alignment = 32),
        architecture = architecture,
        name = name,
        contextLength = 4096,
        chatTemplate = "{{ .Prompt }}",
        quantization = QuantizationInfo.fromHistogram(histogram),
        split = split,
        projector = projector,
    )

    private class QueuedReader(private val infos: ArrayDeque<GgufInfo>) : GgufReader {
        override fun read(source: SeekableSource, limits: ParseLimits): GgufInfo = infos.removeFirst()
    }
}
