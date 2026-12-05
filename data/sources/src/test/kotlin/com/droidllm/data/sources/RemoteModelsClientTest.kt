package com.droidllm.data.sources

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exercises [RemoteModelsClient] against a real local HTTP server (`MockWebServer`), so the URL
 * construction, the bearer header and the JSON decoding are all covered — not a mocked client. The
 * body mirrors an OpenAI `GET /v1/models` response.
 */
class RemoteModelsClientTest {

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

    private fun client() = RemoteModelsClient(OkHttpClient())

    @Test
    fun `lists the model ids`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {"object":"list","data":[
                  {"id":"gpt-4o-mini","object":"model","created":1715367049,"owned_by":"system"},
                  {"id":"gpt-4o","object":"model","created":1715367049,"owned_by":"system"}
                ]}
                """.trimIndent(),
            ),
        )

        val ids = client().listModels("${server.url("/v1")}")

        assertEquals(listOf("gpt-4o-mini", "gpt-4o"), ids)
        assertEquals("/v1/models", server.takeRequest().path)
    }

    @Test
    fun `sends the bearer key when one is given`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))

        client().listModels("${server.url("/v1")}", apiKey = "sk_secret")

        assertEquals("Bearer sk_secret", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `sends no authorization header without a key`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))

        client().listModels("${server.url("/v1")}", apiKey = null)

        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `tolerates a trailing slash and drops blanks and duplicates`() = runTest {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"a"},{"id":"a"},{"id":""},{"id":null}]}"""))

        val ids = client().listModels("${server.url("/v1")}/")

        assertEquals(listOf("a"), ids)
        assertEquals("/v1/models", server.takeRequest().path)
    }

    @Test
    fun `a non-2xx response surfaces the status code`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        val error = runCatching { client().listModels("${server.url("/v1")}") }.exceptionOrNull()

        val http = error as SourceHttpException
        assertEquals(401, http.statusCode)
        assertTrue(http.url.endsWith("/v1/models"))
    }
}
