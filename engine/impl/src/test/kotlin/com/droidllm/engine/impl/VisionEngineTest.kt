package com.droidllm.engine.impl

import com.droidllm.core.model.EnginePlan
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelFiles
import com.droidllm.core.model.RouterError
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.EngineException
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.ImageInput
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.StopReason
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// Mirrors of the private result codes in droidllm_jni.cpp.
private const val PROJECTOR_NOT_FOUND = -1
private const val PROJECTOR_FAILED = -2

class VisionEngineTest {

    @Test
    fun `load brings up the model and its projector`() = runBlocking {
        val native = FakeNative()
        val engine = VisionEngine(native)

        val loaded = engine.load(visionPlan(), LoadParams(contextLength = 1024))

        assertEquals(listOf("/data/models/mmproj.gguf"), native.loadedProjectorPaths.single())
        assertTrue(loaded.session.isProjectorLoaded)
        assertEquals(8192, (loaded.plan as EnginePlan.Vision).contextLength)
    }

    @Test
    fun `a multimodal prompt passes its images to the native side`() = runBlocking {
        val native = FakeNative().apply { pieces += "a cat".toByteArray() }
        val engine = VisionEngine(native)
        val session = engine.load(visionPlan(), LoadParams(contextLength = 1024)).session

        val events = engine.generate(
            session,
            Prompt(
                turns = listOf(
                    ChatTurn(MessageRole.USER, "what is this?", images = listOf(image(2, 2), image(3, 1))),
                ),
            ),
            SamplingParams(),
        ).toList()

        assertEquals(2, native.imageCountLastSeen)
        assertEquals(
            "a cat",
            events.filterIsInstance<GenerateEvent.Token>().joinToString("") { it.text },
        )
        assertEquals(StopReason.END_OF_TEXT, (events.last() as GenerateEvent.Finished).reason)
    }

    @Test
    fun `a prompt without images takes the plain text path`() = runBlocking {
        val native = FakeNative().apply { pieces += "hi".toByteArray() }
        val engine = VisionEngine(native)
        val session = engine.load(visionPlan(), LoadParams(contextLength = 1024)).session

        val events = engine.generate(
            session,
            Prompt(turns = listOf(ChatTurn(MessageRole.USER, "just text"))),
            SamplingParams(),
        ).toList()

        // generateMultimodal was never entered, so no image count was recorded.
        assertEquals(0, native.imageCountLastSeen)
        assertEquals(1, events.filterIsInstance<GenerateEvent.Token>().size)
    }

    @Test
    fun `the whole conversation is handed to the native side, oldest turn first`() = runBlocking {
        val native = FakeNative().apply { pieces += "ok".toByteArray() }
        val engine = VisionEngine(native)
        val session = engine.load(visionPlan(), LoadParams(contextLength = 1024)).session

        engine.generate(
            session,
            Prompt(
                turns = listOf(
                    ChatTurn(MessageRole.USER, "first"),
                    ChatTurn(MessageRole.ASSISTANT, "answer"),
                    ChatTurn(MessageRole.USER, "second"),
                ),
            ),
            SamplingParams(),
        ).toList()

        assertEquals(listOf("user", "assistant", "user"), native.rolesLastSeen)
        assertEquals(listOf("first", "answer", "second"), native.contentsLastSeen)
    }

    @Test
    fun `a projector that fails to load unloads the model too`() {
        val native = FakeNative().apply { loadProjectorResult = PROJECTOR_FAILED }
        val engine = VisionEngine(native)

        val thrown = assertThrows(EngineException::class.java) {
            runBlocking { engine.load(visionPlan(), LoadParams(contextLength = 1024)) }
        }

        assertEquals(EngineError.LoadFailedProjector, thrown.error)
        assertEquals(listOf(1L), native.freedHandles)
    }

    @Test
    fun `a missing projector file still reports LoadFailedProjector`() {
        val native = FakeNative().apply { loadProjectorResult = PROJECTOR_NOT_FOUND }
        val engine = VisionEngine(native)

        val thrown = assertThrows(EngineException::class.java) {
            runBlocking { engine.load(visionPlan(), LoadParams(contextLength = 1024)) }
        }

        assertEquals(EngineError.LoadFailedProjector, thrown.error)
    }

    @Test
    fun `unloadProjector frees the projector and keeps the model loaded`() = runBlocking {
        val native = FakeNative()
        val engine = VisionEngine(native)
        val session = engine.load(visionPlan(), LoadParams(contextLength = 1024)).session

        engine.unloadProjector(session)

        assertEquals(listOf(1L), native.unloadedProjectors)
        assertFalse(session.isProjectorLoaded)
        assertTrue(native.freedHandles.isEmpty())

        engine.unload(session)
        assertEquals(listOf(1L), native.freedHandles)
    }

    @Test
    fun `unload frees the native handle exactly once`() = runBlocking {
        val native = FakeNative()
        val engine = VisionEngine(native)
        val session = engine.load(visionPlan(), LoadParams(contextLength = 1024)).session

        engine.unload(session)
        engine.unload(session)

        assertEquals(listOf(1L), native.freedHandles)
        assertFalse(session.isProjectorLoaded)
    }

    @Test
    fun `a text plan cannot be loaded by the vision engine`() {
        val engine = VisionEngine(FakeNative())
        val plan = EnginePlan.Text(
            lm = ModelFiles(listOf(modelFile("model.gguf", 1_000L))),
            contextLength = 512,
            chatTemplate = null,
        )

        assertThrows(IllegalStateException::class.java) {
            runBlocking { engine.load(plan, LoadParams(contextLength = 512)) }
        }
    }

    @Test
    fun `an unsupported plan cannot be loaded`() {
        val engine = VisionEngine(FakeNative())
        val plan = EnginePlan.Unsupported(RouterError.MissingProjector)

        assertThrows(IllegalStateException::class.java) {
            runBlocking { engine.load(plan, LoadParams(contextLength = 512)) }
        }
    }
}

private fun visionPlan(): EnginePlan.Vision = EnginePlan.Vision(
    lm = ModelFiles(listOf(modelFile("model.gguf", 1_000L))),
    projector = ModelFiles(listOf(modelFile("mmproj.gguf", 300L, FileRole.PROJECTOR))),
    projectorType = "qwen3vl_merger",
    contextLength = 8192,
    chatTemplate = null,
)

private fun modelFile(name: String, bytes: Long, role: FileRole = FileRole.MAIN) = ModelFile(
    role = role,
    fileName = name,
    localPath = "/data/models/$name",
    sizeBytes = bytes,
)

private fun image(width: Int, height: Int) =
    ImageInput(rgba = ByteArray(width * height * 4), width = width, height = height)
