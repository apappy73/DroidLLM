package com.droidllm.engine.remote

import com.droidllm.core.model.MessageRole
import com.droidllm.engine.api.ChatTurn
import com.droidllm.engine.api.ImageInput
import com.droidllm.engine.api.Prompt
import com.droidllm.engine.api.SamplingParams
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The R0 image bullet (`docs/09-remote-providers.md` §10): one image round-trips as a `data:` URL. It
 * needs Android's `Bitmap` to JPEG-encode the RGBA `ImageInput`, so it runs under Robolectric; the
 * rest of the engine is covered without Android in [RemoteEngineTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteEngineImageTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `an image turn is sent as a multimodal data url`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: [DONE]\n\n"),
        )

        val engine = RemoteEngine(OkHttpClient())
        val session = engine.open(
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            modelId = "gpt-4o",
        )
        val rgba = ByteArray(4 * 2 * 2)
        val prompt = Prompt(
            turns = listOf(
                ChatTurn(
                    role = MessageRole.USER,
                    text = "what is in this image?",
                    images = listOf(ImageInput(rgba, width = 2, height = 2)),
                ),
            ),
        )

        engine.generate(session, prompt, SamplingParams()).toList()

        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"type\":\"text\""))
        assertTrue(body.contains("what is in this image?"))
        assertTrue(body.contains("\"type\":\"image_url\""))
        assertTrue(body.contains("data:image/jpeg;base64,"))
    }
}
