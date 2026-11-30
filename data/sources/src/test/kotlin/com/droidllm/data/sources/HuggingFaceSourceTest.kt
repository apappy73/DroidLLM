package com.droidllm.data.sources

import com.droidllm.core.model.RepoId
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exercises [HuggingFaceSource] against a real local HTTP server (`MockWebServer`), so the URL
 * construction, the `Link` pagination walk and the JSON decoding are all covered — not a mocked
 * client. The payloads mirror live Hub responses captured while writing this
 * (`docs/03-sources-and-store.md` §2).
 */
class HuggingFaceSourceTest {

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

    private fun source(token: String? = null) = HuggingFaceSource(
        http = OkHttpClient(),
        baseUrl = server.url("/"),
        token = { token },
    )

    @Test
    fun `search maps results and exposes the next page`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {
                    "id": "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                    "modelId": "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                    "author": "Qwen",
                    "pipeline_tag": "text-generation",
                    "downloads": 1234,
                    "likes": 7,
                    "lastModified": "2025-01-27T08:01:56.000Z",
                    "tags": ["gguf", "license:apache-2.0"],
                    "gated": false
                  },
                  {
                    "id": "meta-llama/Llama-3.2-1B",
                    "gated": "manual",
                    "tags": []
                  }
                ]
                """.trimIndent(),
            ).addHeader("Link", "<${server.url("/api/models?cursor=abc")}>; rel=\"next\""),
        )

        val page = source().search("qwen")

        assertTrue(page.hasMore)
        assertEquals(2, page.items.size)
        val qwen = page.items.first()
        assertEquals(RepoId("Qwen", "Qwen2.5-0.5B-Instruct-GGUF"), qwen.repoId)
        assertEquals("text-generation", qwen.pipelineTag)
        assertEquals(1234L, qwen.downloads)
        assertEquals(7L, qwen.likes)
        assertEquals("apache-2.0", qwen.license?.name)
        assertFalse(qwen.gated)
        assertFalse(qwen.license!!.requiresAcceptance)
        // `gated` arrives as a string here, not a boolean — it must still read as gated.
        assertTrue(page.items[1].gated)
    }

    @Test
    fun `search follows the continuation token and stops at the last page`() = runTest {
        server.enqueue(
            MockResponse()
                .setBody("""[{"id":"a/b"}]""")
                .addHeader("Link", "<${server.url("/api/models?cursor=next")}>; rel=\"next\""),
        )
        server.enqueue(MockResponse().setBody("""[{"id":"c/d"}]"""))

        val first = source().search("qwen")
        val second = source().search("qwen", first.nextPage)

        assertEquals(RepoId("a", "b"), first.items.single().repoId)
        assertNull(second.nextPage)
        assertFalse(second.hasMore)
        assertEquals(RepoId("c", "d"), second.items.single().repoId)

        server.takeRequest()
        assertEquals("/api/models?cursor=next", server.takeRequest().path)
    }

    @Test
    fun `search sends the bearer token when configured`() = runTest {
        server.enqueue(MockResponse().setBody("[]"))

        source(token = "hf_secret").search("qwen")

        val request = server.takeRequest()
        assertEquals("Bearer hf_secret", request.getHeader("Authorization"))
        assertEquals("qwen", request.requestUrl?.queryParameter("search"))
    }

    @Test
    fun `search without a token sends no Authorization header`() = runTest {
        server.enqueue(MockResponse().setBody("[]"))

        source().search("qwen")

        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `listFiles keeps only gguf files and maps the lfs hash`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                [
                  {"type": "file", "path": "README.md", "size": 4460},
                  {"type": "directory", "path": "subdir"},
                  {"type": "file", "path": "subdir/model-Q4_K_M.gguf", "size": 500,
                   "lfs": {"oid": "$SHA_A", "size": 500, "pointerSize": 134}},
                  {"type": "file", "path": "mmproj-model-f16.gguf", "size": 100}
                ]
                """.trimIndent(),
            ),
        )

        val files = source().listFiles(RepoId("owner", "name"))

        assertEquals(listOf("subdir/model-Q4_K_M.gguf", "mmproj-model-f16.gguf"), files.map { it.path })
        val model = files[0]
        assertEquals(500L, model.sizeBytes)
        assertEquals(SHA_A, model.sha256)
        assertTrue(model.isGguf)
        assertFalse(model.isProjectorCandidate)
        val projector = files[1]
        assertNull(projector.sha256)
        assertTrue(projector.isProjectorCandidate)
        assertEquals(
            "/api/models/owner/name/tree/main?recursive=true",
            server.takeRequest().path,
        )
    }

    @Test
    fun `listFiles follows the Link header across pages`() = runTest {
        server.enqueue(
            MockResponse()
                .setBody("""[{"type":"file","path":"a.gguf","size":1}]""")
                .addHeader("Link", "<${server.url("/api/models/o/n/tree/main?cursor=1")}>; rel=\"next\""),
        )
        server.enqueue(MockResponse().setBody("""[{"type":"file","path":"b.gguf","size":2}]"""))

        val files = source().listFiles(RepoId("o", "n"))

        assertEquals(listOf("a.gguf", "b.gguf"), files.map { it.path })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `downloadUrl mirrors the resolve convention`() = runTest {
        val file = RemoteFile("sub/model-Q4_K_M.gguf", 500, null, isGguf = true, isProjectorCandidate = false)

        val url = source().downloadUrl(RepoId("owner", "name"), file)

        assertEquals(
            "${server.url("/")}owner/name/resolve/main/sub/model-Q4_K_M.gguf",
            url,
        )
    }

    @Test
    fun `downloadHeaders carries the bearer token for a gated repo`() = runTest {
        assertEquals(
            mapOf("Authorization" to "Bearer hf_secret"),
            source(token = "hf_secret").downloadHeaders(),
        )
    }

    @Test
    fun `downloadHeaders are empty without a token`() = runTest {
        assertTrue(source().downloadHeaders().isEmpty())
        assertTrue(source(token = "  ").downloadHeaders().isEmpty())
    }

    @Test
    fun `resolveSha256 returns the listed hash without a request`() = runTest {
        val file = RemoteFile("a.gguf", 1, SHA_A, isGguf = true, isProjectorCandidate = false)

        assertEquals(SHA_A, source().resolveSha256(RepoId("o", "n"), file))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `resolveSha256 falls back to the linked etag`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).addHeader("X-Linked-Etag", "\"$SHA_A\""))
        val file = RemoteFile("a.gguf", 1, sha256 = null, isGguf = true, isProjectorCandidate = false)

        assertEquals(SHA_A, source().resolveSha256(RepoId("o", "n"), file))

        val request = server.takeRequest()
        assertEquals("HEAD", request.method)
        assertEquals("/o/n/resolve/main/a.gguf", request.path)
    }

    @Test
    fun `resolveSha256 ignores an etag that is not a sha256`() = runTest {
        // Git blob hashes are SHA-1; using one as the expected SHA-256 would fail every download.
        server.enqueue(
            MockResponse().setResponseCode(200).addHeader("ETag", "\"6634c8cc3133b3848ec74b9f275acaaa1ea618ab\""),
        )
        val file = RemoteFile("a.gguf", 1, sha256 = null, isGguf = true, isProjectorCandidate = false)

        assertNull(source().resolveSha256(RepoId("o", "n"), file))
    }

    @Test
    fun `license reads the card data of an open repo`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"gated":false,"cardData":{"license":"apache-2.0","license_link":"https://example.com/LICENSE"}}""",
            ),
        )

        val license = source().license(RepoId("o", "n"))!!

        assertEquals("apache-2.0", license.name)
        assertEquals("https://example.com/LICENSE", license.url)
        assertFalse(license.requiresAcceptance)
        assertEquals("/api/models/o/n", server.takeRequest().path)
    }

    @Test
    fun `license reads a list-valued licence and marks gated repos`() = runTest {
        server.enqueue(MockResponse().setBody("""{"gated":"manual","cardData":{"license":["apache-2.0","mit"]}}"""))

        val license = source().license(RepoId("o", "n"))!!

        assertEquals("apache-2.0", license.name)
        assertTrue(license.requiresAcceptance)
    }

    @Test
    fun `a gated repo with no declared licence still reports acceptance required`() = runTest {
        server.enqueue(MockResponse().setBody("""{"gated":"auto"}"""))

        val license = source().license(RepoId("o", "n"))!!

        assertTrue(license.requiresAcceptance)
    }

    @Test
    fun `an open repo with no declared licence reports none`() = runTest {
        server.enqueue(MockResponse().setBody("""{"gated":false,"cardData":{}}"""))

        assertNull(source().license(RepoId("o", "n")))
    }

    @Test
    fun `a gated response surfaces the status code`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        val error = runCatching { source().listFiles(RepoId("o", "n")) }.exceptionOrNull()

        val http = error as SourceHttpException
        assertEquals(401, http.statusCode)
        assertTrue(http.url.endsWith("/api/models/o/n/tree/main?recursive=true"))
    }

    @Test
    fun `sizeHint reads the repository total from usedStorage`() = runTest {
        // The search listing omits `usedStorage`, so this is the extra request the fill makes.
        server.enqueue(MockResponse().setBody("""{"usedStorage":55586106920}"""))

        val size = source().sizeHint(RepoId("Qwen", "Qwen2.5-7B-GGUF"))

        assertEquals(55586106920L, size)
        assertEquals("/api/models/Qwen/Qwen2.5-7B-GGUF", server.takeRequest().path)
    }

    @Test
    fun `sizeHint reports nothing for a missing or empty total`() = runTest {
        server.enqueue(MockResponse().setBody("""{"id":"o/n"}"""))
        assertNull(source().sizeHint(RepoId("o", "n")))

        server.enqueue(MockResponse().setBody("""{"usedStorage":0}"""))
        assertNull(source().sizeHint(RepoId("o", "n")))
    }

    private companion object {
        /** A real 64-hex LFS SHA-256, so the format checks in the source are exercised. */
        const val SHA_A = "8e0ae26000627ed62de0e78e41860af70094558b9d2913385c842a6aa06cf3fc"
    }
}
