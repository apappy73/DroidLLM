package com.droidllm.data.sources

import com.droidllm.core.model.RepoId
import java.time.Instant
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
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
 * Exercises [ModelScopeSource] against a real local HTTP server (`MockWebServer`), so URL
 * construction, the `PUT` search body and the envelope decoding are all covered. The payloads mirror
 * live ModelScope responses captured while writing this (`docs/03-sources-and-store.md` §3): the
 * `{Code, Data, Message, RequestId, Success}` envelope, `Data.Files[].Sha256`, the
 * `PUT /api/v1/dolphin/models` search, and the model-endpoint `gguf_file_list` fallback used when the
 * file browser is throttled.
 */
class ModelScopeSourceTest {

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

    private fun source() = ModelScopeSource(http = OkHttpClient(), baseUrl = server.url("/"))

    @Test
    fun `search posts a paged query and maps the envelope`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "Code": 200, "Success": true, "Message": "success",
                  "Data": { "Model": { "TotalCount": 29741, "Models": [
                    {
                      "Path": "Qwen", "Name": "Qwen3-VL-4B-GGUF",
                      "Downloads": 1112002, "Stars": 1880,
                      "LastUpdatedTime": 1794061068, "License": "apache-2.0",
                      "Tags": ["gguf"], "Tasks": [{"Name": "text-generation"}],
                      "StorageSize": 55586106920
                    }
                  ] } }
                }
                """.trimIndent(),
            ),
        )

        val page = source().search("qwen")

        assertEquals(1, page.items.size)
        val model = page.items.single()
        assertEquals(RepoId("Qwen", "Qwen3-VL-4B-GGUF"), model.repoId)
        assertEquals("Qwen", model.author)
        assertEquals("text-generation", model.pipelineTag)
        assertEquals(1112002L, model.downloads)
        assertEquals(1880L, model.likes)
        assertEquals("apache-2.0", model.license?.name)
        assertFalse(model.gated)
        assertFalse(model.license!!.requiresAcceptance)
        assertEquals(Instant.ofEpochSecond(1794061068), model.lastModified)
        // The search itself reports the repository total, so no extra request is needed.
        assertEquals(55586106920L, model.sizeBytes)
        assertFalse(page.hasMore)

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/dolphin/models", request.requestUrl?.encodedPath)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"Name\":\"qwen\""))
        assertTrue(body.contains("\"PageNumber\":1"))
        assertTrue(body.contains("\"Target\":\"gguf\""))
    }

    @Test
    fun `search advances the cursor while the catalogue has more`() = runTest {
        server.enqueue(MockResponse().setBody(searchBody(total = 100, count = 30)))
        server.enqueue(MockResponse().setBody(searchBody(total = 100, count = 5)))

        val first = source().search("qwen")
        assertEquals("2", first.nextPage)
        assertTrue(first.hasMore)

        val second = source().search("qwen", first.nextPage)

        assertNull(second.nextPage)
        assertFalse(second.hasMore)
        assertEquals(5, second.items.size)

        server.takeRequest()
        assertTrue(server.takeRequest().body.readUtf8().contains("\"PageNumber\":2"))
    }

    @Test
    fun `search stops once the last page is reached`() = runTest {
        // A full page whose `TotalCount` is exhausted must not offer a next page.
        server.enqueue(MockResponse().setBody(searchBody(total = 30, count = 30)))

        assertNull(source().search("qwen").nextPage)
    }

    @Test
    fun `search of a query without matches returns an empty page`() = runTest {
        server.enqueue(MockResponse().setBody(searchBody(total = 0, count = 0)))

        val page = source().search("nope")

        assertTrue(page.items.isEmpty())
        assertNull(page.nextPage)
    }

    @Test
    fun `search tolerates an explicit null for a list-valued field`() = runTest {
        // Live ModelScope writes `"Tasks":null` for a repo that declares no task, which used to fail
        // the whole response with `Unexpected JSON token … Expected start of the array`.
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "Code": 200, "Success": true,
                  "Data": { "Model": { "TotalCount": 1, "Models": [
                    { "Path": "Qwen", "Name": "Qwen3-VL-4B-GGUF", "Tags": null, "Tasks": null }
                  ] } }
                }
                """.trimIndent(),
            ),
        )

        val model = source().search("qwen").items.single()

        assertEquals(RepoId("Qwen", "Qwen3-VL-4B-GGUF"), model.repoId)
        assertNull(model.pipelineTag)
        assertTrue(model.tags.isEmpty())
    }

    @Test
    fun `listFiles keeps only gguf files and maps the lfs hash`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "Code": 200, "Success": true,
                  "Data": { "Files": [
                    {"Path": "README.md", "Size": 4460, "Type": "blob"},
                    {"Path": "subdir/model-Q4_K_M.gguf", "Size": 500, "Type": "blob",
                     "IsLFS": true, "Sha256": "$SHA_A"},
                    {"Path": "mmproj-model-f16.gguf", "Size": 100, "Type": "blob",
                     "IsLFS": true, "Sha256": "$SHA_B"}
                  ] }
                }
                """.trimIndent(),
            ),
        )

        val files = source().listFiles(RepoId("Qwen", "Qwen3-VL-4B-GGUF"))

        assertEquals(listOf("subdir/model-Q4_K_M.gguf", "mmproj-model-f16.gguf"), files.map { it.path })
        val model = files[0]
        assertEquals(500L, model.sizeBytes)
        assertEquals(SHA_A, model.sha256)
        assertTrue(model.isGguf)
        assertFalse(model.isProjectorCandidate)
        val projector = files[1]
        assertTrue(projector.isProjectorCandidate)
        assertEquals(SHA_B, projector.sha256)

        val request = server.takeRequest()
        assertEquals("/api/v1/models/Qwen/Qwen3-VL-4B-GGUF/repo/files", request.requestUrl?.encodedPath)
        // The interface's `main` default is translated to ModelScope's branch name.
        assertEquals("master", request.requestUrl?.queryParameter("Revision"))
        assertEquals("true", request.requestUrl?.queryParameter("Recursive"))
    }

    @Test
    fun `listFiles honours an explicit revision`() = runTest {
        server.enqueue(MockResponse().setBody("""{"Code":200,"Success":true,"Data":{"Files":[]}}"""))

        source().listFiles(RepoId("o", "n"), revision = "v1.0.0")

        assertEquals("v1.0.0", server.takeRequest().requestUrl?.queryParameter("Revision"))
    }

    @Test
    fun `downloadUrl mirrors the ModelScope convention`() = runTest {
        val file = RemoteFile("sub/model-Q4_K_M.gguf", 500, SHA_A, isGguf = true, isProjectorCandidate = false)

        val url = source().downloadUrl(RepoId("Qwen", "Qwen3-VL-4B-GGUF"), file).toHttpUrl()

        assertEquals("/api/v1/models/Qwen/Qwen3-VL-4B-GGUF/repo", url.encodedPath)
        assertEquals("master", url.queryParameter("Revision"))
        assertEquals("sub/model-Q4_K_M.gguf", url.queryParameter("FilePath"))
    }

    @Test
    fun `resolveSha256 returns the listed hash without a request`() = runTest {
        // The listing's hash is uppercase-normalised on the way in; the expectation is lowercase.
        val file = RemoteFile("a.gguf", 1, SHA_A.uppercase(), isGguf = true, isProjectorCandidate = false)

        assertEquals(SHA_A, source().resolveSha256(RepoId("o", "n"), file))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `resolveSha256 ignores a value that is not a sha256`() = runTest {
        // A git blob hash is SHA-1; using one as the expected SHA-256 would fail every download.
        val sha1 = RemoteFile("a.gguf", 1, "6634c8cc3133b3848ec74b9f275acaaa1ea618ab", true, false)
        val none = RemoteFile("a.gguf", 1, null, true, false)

        assertNull(source().resolveSha256(RepoId("o", "n"), sha1))
        assertNull(source().resolveSha256(RepoId("o", "n"), none))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `license reads the model info envelope`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"Code":200,"Success":true,"Data":{"License":"apache-2.0","LicenseLink":"https://example.com/LICENSE"}}""",
            ),
        )

        val license = source().license(RepoId("Qwen", "Qwen3-VL-4B-GGUF"))!!

        assertEquals("apache-2.0", license.name)
        assertEquals("https://example.com/LICENSE", license.url)
        // ModelScope does not expose gating, so nothing is ever blocked behind acceptance.
        assertFalse(license.requiresAcceptance)
        assertEquals("/api/v1/models/Qwen/Qwen3-VL-4B-GGUF", server.takeRequest().requestUrl?.encodedPath)
    }

    @Test
    fun `license returns none when the repo declares none`() = runTest {
        server.enqueue(MockResponse().setBody("""{"Code":200,"Success":true,"Data":{}}"""))

        assertNull(source().license(RepoId("o", "n")))
    }

    @Test
    fun `requests carry the browser-like headers ModelScope requires`() = runTest {
        server.enqueue(MockResponse().setBody("""{"Code":200,"Success":true,"Data":{"Files":[]}}"""))

        source().listFiles(RepoId("o", "n"))

        val request = server.takeRequest()
        assertTrue(request.getHeader("User-Agent")!!.startsWith("Mozilla/5.0"))
        assertEquals("application/json, text/plain, */*", request.getHeader("Accept"))
        assertEquals("${server.url("/")}models/o/n/files", request.getHeader("Referer"))
    }

    @Test
    fun `listFiles falls back to the model endpoint when the file browser is throttled`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(403).setBody("""{"Code":10013201001,"Success":false}"""),
        )
        server.enqueue(MockResponse().setBody(modelInfoBody()))

        val files = source().listFiles(RepoId("Qwen", "Qwen2.5-0.5B-Instruct-GGUF"))

        // Shards are flattened in order and only real SHA-256s survive the format check.
        assertEquals(
            listOf("model-Q4_K_M.gguf", "model-00001-of-00002.gguf", "model-00002-of-00002.gguf"),
            files.map { it.path },
        )
        assertEquals(491400032L, files[0].sizeBytes)
        assertEquals(SHA_B, files[0].sha256)
        assertNull(files[2].sha256)

        assertEquals(
            "/api/v1/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/repo/files",
            server.takeRequest().requestUrl?.encodedPath,
        )
        assertEquals(
            "/api/v1/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF",
            server.takeRequest().requestUrl?.encodedPath,
        )
    }

    @Test
    fun `a failure on both listings surfaces the status code`() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"Code":10013201001,"Success":false}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"Code":10013201001,"Success":false}"""))

        val error = runCatching { source().listFiles(RepoId("o", "n")) }.exceptionOrNull()

        val http = error as SourceHttpException
        assertEquals(403, http.statusCode)
        assertTrue(http.url.contains("/api/v1/models/o/n"))
    }

    /** A search envelope with [count] models and a catalogue [total], as the `PUT` returns it. */
    private fun searchBody(total: Long, count: Int): String = buildString {
        append("""{"Code":200,"Success":true,"Data":{"Model":{"TotalCount":$total,"Models":[""")
        append((1..count).joinToString(",") { """{"Path":"owner","Name":"model-$it"}""" })
        append("]}}}")
    }

    /** The model endpoint's listing, as `GET /api/v1/models/{owner}/{name}` returns it (abridged). */
    private fun modelInfoBody(): String =
        """
        {
          "Code": 200, "Success": true, "Message": "success",
          "Data": {
            "License": "apache-2.0",
            "ModelInfos": { "gguf": { "gguf_file_list": [
              { "key_name": "model-q4_k_m", "quantized": "Q4_K_M",
                "file_info": [{"name": "model-Q4_K_M.gguf", "size": 491400032, "sha256": "$SHA_B"}] },
              { "key_name": "model-q8_0", "quantized": "Q8_0",
                "file_info": [
                  {"name": "model-00001-of-00002.gguf", "size": 100, "sha256": "$SHA_A"},
                  {"name": "model-00002-of-00002.gguf", "size": 200}
                ] }
            ] } }
          }
        }
        """.trimIndent()

    private companion object {
        /** Real 64-hex LFS SHA-256s, so the format checks in the source are exercised. */
        const val SHA_A = "8e0ae26000627ed62de0e78e41860af70094558b9d2913385c842a6aa06cf3fc"
        const val SHA_B = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"
    }
}
