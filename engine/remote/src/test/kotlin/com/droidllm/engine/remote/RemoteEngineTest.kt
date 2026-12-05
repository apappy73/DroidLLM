package com.droidllm.engine.remote

import com.droidllm.core.model.MessageRole
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.EngineError
import com.droidllm.engine.api.GenerateEvent
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import com.droidllm.engine.api.StopReason
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exercises [RemoteEngine] against a real local HTTP server, covering the R0 verification bullets
 * (`docs/09-remote-providers.md` §10): tokens stream, cancel stops the call, usage becomes `Stats`,
 * reasoning renders as `<think>`, and every §3.2 error maps to its vocabulary. The image path runs in
 * [RemoteEngineImageTest], which needs Android graphics.
 */
class RemoteEngineTest {

    private lateinit var server: MockWebServer
    private val engine = RemoteEngine(OkHttpClient())

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun openSession() = engine.open(
        baseUrl = server.url("/v1").toString().trimEnd('/'),
        modelId = "gpt-4o-mini",
        apiKey = "sk-test",
    )

    private fun collect(
        session: RemoteSession,
        prompt: Prompt = Prompt(listOf(ChatTurn(MessageRole.USER, "hi"))),
        params: SamplingParams = SamplingParams(),
    ): List<GenerateEvent> = runBlocking { engine.generate(session, prompt, params).toList() }

    @Test
    fun `streams tokens, usage and a finish reason`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"role":"assistant","content":"Hello"}}]}""",
                        """{"choices":[{"delta":{"content":" world"}}]}""",
                        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                        """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":2}}""",
                    ),
                ),
        )

        val events = collect(openSession())

        assertTrue(events.first() is GenerateEvent.Started)
        val tokens = events.filterIsInstance<GenerateEvent.Token>()
        assertEquals(listOf("Hello", " world"), tokens.map { it.text })
        assertTrue(tokens.all { it.tokenId == -1 })

        val stats = events.filterIsInstance<GenerateEvent.Stats>().single()
        assertEquals(12, stats.promptTokens)
        assertEquals(2, stats.generatedTokens)
        assertEquals(GenerateEvent.Finished(StopReason.END_OF_TEXT), events.last())

        // The request carries the stream flags the server needs to send usage back.
        val request = server.takeRequest()
        assertEquals("Bearer sk-test", request.getHeader("Authorization"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"stream\":true"))
        assertTrue(body.contains("\"include_usage\":true"))
        assertTrue(body.contains("\"model\":\"gpt-4o-mini\""))
    }

    @Test
    fun `normalizes reasoning into think tags`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    sse(
                        """{"choices":[{"delta":{"reasoning_content":"Let me "}}]}""",
                        """{"choices":[{"delta":{"reasoning_content":"think"}}]}""",
                        """{"choices":[{"delta":{"content":"Answer"}}]}""",
                        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                    ),
                ),
        )

        val text = collect(openSession())
            .filterIsInstance<GenerateEvent.Token>()
            .joinToString("") { it.text }

        assertEquals("<think>Let me think</think>Answer", text)
    }

    @Test
    fun `closes an unterminated reasoning block at the end of the stream`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("""{"choices":[{"delta":{"reasoning_content":"only thoughts"}}]}""")),
        )

        val text = collect(openSession())
            .filterIsInstance<GenerateEvent.Token>()
            .joinToString("") { it.text }

        assertEquals("<think>only thoughts</think>", text)
    }

    @Test
    fun `maps a length finish reason to MAX_TOKENS and a configured stop to STOP_SEQUENCE`() {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("""{"choices":[{"delta":{"content":"partial"},"finish_reason":"length"}]}""")),
        )
        assertEquals(
            GenerateEvent.Finished(StopReason.MAX_TOKENS),
            collect(openSession()).last(),
        )

        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("""{"choices":[{"delta":{"content":"partial"},"finish_reason":"stop"}]}""")),
        )
        assertEquals(
            GenerateEvent.Finished(StopReason.STOP_SEQUENCE),
            collect(openSession(), params = SamplingParams(stop = listOf("END"))).last(),
        )
    }

    @Test
    fun `maps HTTP failures onto the error taxonomy`() {
        val cases = listOf(
            Triple(401, "unauthorized", EngineError.RemoteAuthFailed),
            Triple(403, "forbidden", EngineError.RemoteAuthFailed),
            Triple(429, "slow down", EngineError.RemoteRateLimited),
            Triple(404, "no such model", EngineError.RemoteBadResponse),
            Triple(400, "this model does not support image_url content", EngineError.RemoteUnsupportedInput),
            Triple(400, "maximum context length is 8192 tokens", EngineError.RemoteContextOverflow),
            Triple(400, "bad request", EngineError.RemoteBadResponse),
        )

        for ((code, body, expected) in cases) {
            server.enqueue(MockResponse().setResponseCode(code).setBody(body))
            val failure = collect(openSession()).single()
            assertEquals(
                "status $code should map to $expected",
                GenerateEvent.Failed(expected),
                failure,
            )
        }
    }

    @Test
    fun `retries a transient server error once before streaming`() {
        // A gateway 5xx blip: the first request fails, the retry is what the user never sees.
        server.enqueue(MockResponse().setResponseCode(503).setBody("temporarily unavailable"))
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sse("""{"choices":[{"delta":{"content":"recovered"}}]}""")),
        )

        val tokens = collect(openSession()).filterIsInstance<GenerateEvent.Token>()

        assertEquals(listOf("recovered"), tokens.map { it.text })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `reports a transient server error that persists without a second retry`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("server exploded"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("server exploded"))

        assertEquals(GenerateEvent.Failed(EngineError.RemoteBadResponse), collect(openSession()).single())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `reports an unreachable provider when the host refuses`() {
        val dead = MockWebServer()
        dead.start()
        val baseUrl = dead.url("/v1").toString().trimEnd('/')
        dead.shutdown()

        val session = engine.open(baseUrl = baseUrl, modelId = "gpt-4o-mini")

        assertEquals(
            GenerateEvent.Failed(EngineError.RemoteUnreachable),
            collect(session).single(),
        )
    }

    @Test
    fun `cancel aborts the call and finishes CANCELLED`() = runBlocking {
        val gate = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Hold the response open so the client is blocked on a live call.
                gate.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody(sse("""{"choices":[{"delta":{"content":"late"}}]}"""))
            }
        }

        val session = openSession()
        val events = mutableListOf<GenerateEvent>()
        // Collect on its own dispatcher: the runBlocking event loop is blocked below on
        // takeRequest, so a child launched on it would never start and the request never sent.
        val job = launch(Dispatchers.IO) {
            engine.generate(session, Prompt(listOf(ChatTurn(MessageRole.USER, "hi"))), SamplingParams())
                .collect { events.add(it) }
        }

        // Wait until the request has actually reached the server, then stop it.
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        session.cancel()
        gate.countDown()
        job.join()

        assertEquals(GenerateEvent.Finished(StopReason.CANCELLED), events.last())
    }
}

/** One SSE body: each [chunk] framed as a `data:` line, terminated by the `[DONE]` marker. */
private fun sse(vararg chunk: String): String =
    chunk.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
