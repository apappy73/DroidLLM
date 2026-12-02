package com.droidllm.engine.api

import com.droidllm.core.model.EnginePlan
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.MessageRole
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelFiles
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Locks the executable parts of the `InferenceEngine` contract (`docs/04-engine-api.md` §1, §4, §7)
 * with a minimal in-JVM reference implementation, so `:engine:impl` has a behavioural target well
 * before the native bindings exist.
 */
class InferenceEngineContractTest {

    @Test
    fun `load returns the session and the plan it was given`() = runTest {
        val engine = FakeEngine()
        val plan = textPlan()

        val loaded = engine.load(plan, LoadParams(contextLength = 2048))

        assertEquals(plan, loaded.plan)
        assertEquals(plan, engine.loadedPlan)
    }

    @Test
    fun `generate is cold until the flow is collected`() = runTest {
        val engine = FakeEngine(tokens = listOf("Hel", "lo"))
        val loaded = engine.load(textPlan(), LoadParams(contextLength = 2048))

        val stream = engine.generate(loaded.session, userPrompt("hi"), SamplingParams())

        assertEquals(0, engine.decodes) // §4: collection, not the call, drives the decode loop
        assertEquals(
            listOf(
                GenerateEvent.Token("Hel", 0),
                GenerateEvent.Token("lo", 1),
                GenerateEvent.Finished(StopReason.END_OF_TEXT),
            ),
            stream.toList(),
        )
    }

    @Test
    fun `a cancelled session finishes with CANCELLED and no tokens`() = runTest {
        val engine = FakeEngine(tokens = listOf("Hel", "lo"))
        val loaded = engine.load(textPlan(), LoadParams(contextLength = 2048))
        loaded.session.cancel()

        val events = engine.generate(loaded.session, userPrompt("hi"), SamplingParams()).toList()

        assertEquals(listOf(GenerateEvent.Finished(StopReason.CANCELLED)), events)
    }

    @Test
    fun `unloadProjector frees only the projector`() = runTest {
        val engine = FakeEngine()
        val loaded = engine.load(visionPlan(), LoadParams(contextLength = 2048))
        assertTrue(loaded.session.isProjectorLoaded)

        engine.unloadProjector(loaded.session)

        assertFalse(loaded.session.isProjectorLoaded)
        assertNull(engine.unloaded) // §4: the LM stays loaded
    }

    @Test
    fun `image input reports its expected RGBA size`() {
        val image = ImageInput(rgba = ByteArray(2 * 3 * 4), width = 2, height = 3)

        assertEquals(24, image.byteCount)
    }
}

/** A one-turn user prompt, the shape this contract test sends. */
private fun userPrompt(text: String) = Prompt(turns = listOf(ChatTurn(MessageRole.USER, text)))

/** A minimal in-JVM engine honouring the documented cold-flow and cancellation semantics. */
private class FakeEngine(private val tokens: List<String> = emptyList()) : InferenceEngine {

    var loadedPlan: EnginePlan? = null
        private set

    /** Number of decode loops actually started; stays 0 while a `generate` flow is uncollected. */
    var decodes: Int = 0
        private set

    var unloaded: Session? = null
        private set

    override suspend fun load(plan: EnginePlan, params: LoadParams): LoadedModel {
        loadedPlan = plan
        return LoadedModel(FakeSession(projectorLoaded = plan is EnginePlan.Vision), plan)
    }

    override fun generate(session: Session, input: Prompt, params: SamplingParams): Flow<GenerateEvent> =
        flow {
            val fake = session as FakeSession
            decodes++
            if (fake.cancelled) {
                emit(GenerateEvent.Finished(StopReason.CANCELLED))
                return@flow
            }
            tokens.forEachIndexed { index, text -> emit(GenerateEvent.Token(text, index)) }
            emit(GenerateEvent.Finished(StopReason.END_OF_TEXT))
        }

    override suspend fun unloadProjector(session: Session) {
        (session as FakeSession).dropProjector()
    }

    override suspend fun unload(session: Session) {
        unloaded = session
    }
}

private class FakeSession(private var projectorLoaded: Boolean) : Session {
    override val isProjectorLoaded: Boolean get() = projectorLoaded

    override val supportsThinking: Boolean = false

    var cancelled: Boolean = false
        private set

    override fun cancel() {
        cancelled = true
    }

    fun dropProjector() {
        projectorLoaded = false
    }
}

private fun textPlan(): EnginePlan.Text =
    EnginePlan.Text(ModelFiles(listOf(modelFile())), contextLength = 4096, chatTemplate = null)

private fun visionPlan(): EnginePlan.Vision =
    EnginePlan.Vision(
        lm = ModelFiles(listOf(modelFile())),
        projector = ModelFiles(listOf(modelFile(role = FileRole.PROJECTOR, name = "mmproj.gguf"))),
        projectorType = "qwen3vl_merger",
        contextLength = 4096,
        chatTemplate = null,
    )

private fun modelFile(role: FileRole = FileRole.MAIN, name: String = "model.gguf"): ModelFile =
    ModelFile(role = role, orderIndex = 0, fileName = name, localPath = "/$name", sizeBytes = 10)
