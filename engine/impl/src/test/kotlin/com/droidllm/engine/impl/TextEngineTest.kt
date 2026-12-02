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
import com.droidllm.engine.api.KvCacheType
import com.droidllm.engine.api.LoadParams
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.StopReason
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// Mirrors of the private result codes in TextEngine.kt.
private const val END_OF_TEXT = 0
private const val MAX_TOKENS = 1
private const val CANCELLED = 2
private const val ERROR = -1
private const val LOAD_NOT_FOUND = -1L
private const val LOAD_FAILED = -2L

class TextEngineTest {

    @Test
    fun `streams tokens and finishes on end of text`() = runBlocking {
        val native = FakeNative().apply {
            pieces += "Hel".toByteArray()
            pieces += "lo".toByteArray()
            promptTokens = 7
        }
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        val events = engine.generate(session, userPrompt("hi"), SamplingParams()).toList()

        assertEquals(
            listOf("Hel", "lo"),
            events.filterIsInstance<GenerateEvent.Token>().map { it.text },
        )
        val stats = events.filterIsInstance<GenerateEvent.Stats>().single()
        assertEquals(7, stats.promptTokens)
        assertEquals(2, stats.generatedTokens)
        assertEquals(StopReason.END_OF_TEXT, (events.last() as GenerateEvent.Finished).reason)
    }

    @Test
    fun `a stop string ends the stream and is not shown`() = runBlocking {
        val native = FakeNative().apply {
            pieces += "a".toByteArray()
            pieces += "b".toByteArray()
            pieces += "STOP".toByteArray()
            pieces += "never".toByteArray()
        }
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        val events = engine
            .generate(session, userPrompt("hi"), SamplingParams(stop = listOf("STOP")))
            .toList()

        assertEquals(
            "ab",
            events.filterIsInstance<GenerateEvent.Token>().joinToString("") { it.text },
        )
        assertEquals(StopReason.STOP_SEQUENCE, (events.last() as GenerateEvent.Finished).reason)
    }

    @Test
    fun `multi-byte characters split across tokens are stitched`() = runBlocking {
        val native = FakeNative().apply {
            // "é" in UTF-8 is 0xC3 0xA9, delivered one byte per token.
            pieces += byteArrayOf(0xC3.toByte())
            pieces += byteArrayOf(0xA9.toByte())
        }
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        val events = engine.generate(session, userPrompt("hi"), SamplingParams()).toList()

        assertEquals(
            "é",
            events.filterIsInstance<GenerateEvent.Token>().joinToString("") { it.text },
        )
    }

    @Test
    fun `hitting the token limit reports MAX_TOKENS`() = runBlocking {
        val native = FakeNative().apply {
            pieces += "x".toByteArray()
            generateResult = MAX_TOKENS
        }
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        val events = engine.generate(session, userPrompt("hi"), SamplingParams()).toList()

        assertEquals(StopReason.MAX_TOKENS, (events.last() as GenerateEvent.Finished).reason)
    }

    @Test
    fun `a decode failure surfaces as Failed with the native message`() = runBlocking {
        val native = FakeNative().apply {
            generateResult = ERROR
            lastErrorMessage = "llama_decode failed"
        }
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        val events = engine.generate(session, userPrompt("hi"), SamplingParams()).toList()

        assertEquals(GenerateEvent.Failed(EngineError.Unknown("llama_decode failed")), events.last())
    }

    @Test
    fun `cancelling a session ends generation as CANCELLED`() = runBlocking {
        val native = FakeNative().apply { blockUntilCancelled = true }
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        val events = mutableListOf<GenerateEvent>()
        val job = launch { engine.generate(session, userPrompt("hi"), SamplingParams()).toList(events) }

        native.started.await()
        session.cancel()
        job.join()

        assertEquals(StopReason.CANCELLED, (events.last() as GenerateEvent.Finished).reason)
    }

    @Test
    fun `load failure raises a typed engine exception`() {
        val native = FakeNative().apply { loadResult = LOAD_FAILED }
        val engine = TextEngine(native)

        val thrown = assertThrows(EngineException::class.java) {
            runBlocking { engine.load(textPlan(), LoadParams(contextLength = 512)) }
        }

        assertEquals(EngineError.LoadFailedModel, thrown.error)
    }

    @Test
    fun `a missing model file maps to ModelNotFound`() {
        val native = FakeNative().apply { loadResult = LOAD_NOT_FOUND }
        val engine = TextEngine(native)

        val thrown = assertThrows(EngineException::class.java) {
            runBlocking { engine.load(textPlan(), LoadParams(contextLength = 512)) }
        }

        assertEquals(EngineError.ModelNotFound, thrown.error)
    }

    @Test
    fun `a heap-tagged session handle loads successfully`() = runBlocking {
        // A device that tags heap pointers hands back 0xB4..., which is negative as a Long: the
        // engine must match the LOAD_* codes, not the sign of the handle.
        val tagged = 0xB400006DD7514FD0uL.toLong()
        val native = FakeNative().apply { loadResult = tagged }
        val engine = TextEngine(native)

        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        assertEquals(tagged, (session as TextSession).handleOrNull())
    }

    @Test
    fun `a quantized KV cache request reaches the native load`() = runBlocking {
        val native = FakeNative()
        val engine = TextEngine(native)

        engine.load(
            textPlan(),
            LoadParams(
                contextLength = 512,
                kvTypeK = KvCacheType.PQ2_0M,
                kvTypeV = KvCacheType.PQ2_0M,
            ),
        )

        // The ids mirror the fork's ggml_type enum: PQ2_0M is GGML_TYPE_PQ2_0M (145) (D5).
        assertEquals(145, native.kvTypeKLastSeen)
        assertEquals(145, native.kvTypeVLastSeen)
    }

    @Test
    fun `unused KV cache types leave the native default in place`() {
        // 0 is the "unset" code the JNI reads as "keep F16"; Q8_0 is the fork's GGML_TYPE_Q8_0.
        assertEquals(0, (null as KvCacheType?).nativeCode())
        assertEquals(0, KvCacheType.F16.nativeCode())
        assertEquals(8, KvCacheType.Q8_0.nativeCode())
        assertEquals(145, KvCacheType.PQ2_0M.nativeCode())
    }

    @Test
    fun `an unsupported plan cannot be loaded`() {
        val engine = TextEngine(FakeNative())
        val plan = EnginePlan.Unsupported(RouterError.MissingProjector)

        assertThrows(IllegalStateException::class.java) {
            runBlocking { engine.load(plan, LoadParams(contextLength = 512)) }
        }
    }

    @Test
    fun `unload frees the native handle exactly once`() = runBlocking {
        val native = FakeNative()
        val engine = TextEngine(native)
        val session = engine.load(textPlan(), LoadParams(contextLength = 512)).session

        engine.unload(session)
        engine.unload(session)

        assertEquals(listOf(1L), native.freedHandles)
        assertTrue(session.isProjectorLoaded.not())
    }
}

/** A one-turn user prompt, the shape every test in this class sends. */
private fun userPrompt(text: String) = Prompt(turns = listOf(ChatTurn(MessageRole.USER, text)))

private fun textPlan(): EnginePlan.Text = EnginePlan.Text(
    lm = ModelFiles(
        listOf(
            ModelFile(
                role = FileRole.MAIN,
                fileName = "model.gguf",
                localPath = "/data/models/model.gguf",
                sizeBytes = 1_000L,
            ),
        ),
    ),
    contextLength = 512,
    chatTemplate = null,
)

/**
 * A stand-in for the native fork: [generate] / [generateMultimodal] replay canned token pieces
 * through the sink and return a scripted result code, so the engines' own logic is exercised
 * without a device. Shared by the test classes in this package.
 */
internal class FakeNative : NativeEngine {

    var loadResult = 1L
    var generateResult = END_OF_TEXT
    var promptTokens = 0
    var lastErrorMessage = ""
    var blockUntilCancelled = false
    var loadProjectorResult = PROJECTOR_OK

    /** What supportsThinking() reports; false matches a model without a thinking-aware template. */
    var thinkingSupported = false

    /** The tri-state `enable_thinking` the last generate() handed over (docs/08-improvement-plan.md §5 D2). */
    var enableThinkingLastSeen = Int.MIN_VALUE
        private set

    /** KV-cache types the last loadModel() handed over, as native ggml_type ids. */
    var kvTypeKLastSeen = 0
        private set
    var kvTypeVLastSeen = 0
        private set

    val pieces = mutableListOf<ByteArray>()
    val started = CompletableDeferred<Unit>()
    val freedHandles = mutableListOf<Long>()
    val loadedProjectorPaths = mutableListOf<List<String>>()
    val unloadedProjectors = mutableListOf<Long>()
    var imageCountLastSeen = 0
        private set

    /** The conversation the last generate() handed over, so multi-turn wiring can be asserted. */
    var rolesLastSeen: List<String> = emptyList()
        private set
    var contentsLastSeen: List<String> = emptyList()
        private set
    private val cancelled = AtomicBoolean(false)

    override fun loadModel(
        paths: Array<String>,
        descriptors: IntArray,
        contextLength: Int,
        nThreads: Int,
        nThreadsBatch: Int,
        nGpuLayers: Int,
        kvTypeK: Int,
        kvTypeV: Int,
    ): Long {
        kvTypeKLastSeen = kvTypeK
        kvTypeVLastSeen = kvTypeV
        return loadResult
    }

    override fun loadProjector(
        handle: Long,
        paths: Array<String>,
        offloadToGpu: Boolean,
        imageMaxTokens: Int,
    ): Int {
        if (loadProjectorResult == PROJECTOR_OK) {
            loadedProjectorPaths += paths.toList()
        }
        return loadProjectorResult
    }

    override fun unloadProjector(handle: Long) {
        unloadedProjectors += handle
    }

    override fun freeModel(handle: Long) {
        freedHandles += handle
    }

    override fun cancel(handle: Long) {
        cancelled.set(true)
    }

    override fun generate(
        handle: Long,
        system: String?,
        roles: Array<String>,
        contents: Array<String>,
        chatTemplate: String?,
        enableThinking: Int,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        seed: Long,
        sink: TokenSink,
    ): Int {
        rolesLastSeen = roles.toList()
        contentsLastSeen = contents.toList()
        enableThinkingLastSeen = enableThinking
        return replay(sink)
    }

    override fun generateMultimodal(
        handle: Long,
        system: String?,
        roles: Array<String>,
        contents: Array<String>,
        chatTemplate: String?,
        enableThinking: Int,
        images: Array<ByteArray>,
        widths: IntArray,
        heights: IntArray,
        maxTokens: Int,
        temperature: Float,
        topK: Int,
        topP: Float,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        seed: Long,
        sink: TokenSink,
    ): Int {
        rolesLastSeen = roles.toList()
        contentsLastSeen = contents.toList()
        enableThinkingLastSeen = enableThinking
        imageCountLastSeen = images.size
        return replay(sink)
    }

    override fun promptTokens(handle: Long): Int = promptTokens

    override fun supportsThinking(handle: Long, chatTemplate: String?): Boolean = thinkingSupported

    override fun lastError(): String = lastErrorMessage

    private fun replay(sink: TokenSink): Int {
        started.complete(Unit)
        if (blockUntilCancelled) {
            while (!cancelled.get()) {
                Thread.sleep(1)
            }
            return CANCELLED
        }
        var tokenId = 0
        for (piece in pieces) {
            if (!sink.onToken(piece, tokenId++)) {
                return CANCELLED
            }
        }
        return generateResult
    }
}
