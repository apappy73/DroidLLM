package com.droidllm.data.sources

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.droidllm.core.model.DownloadJob
import com.droidllm.core.model.DownloadStatus
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.SourceType
import com.droidllm.data.store.DroidLlmDatabase
import com.droidllm.data.store.LocalModelRepository
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Covers resume, verification and the atomic commit against a real HTTP server
 * (`MockWebServer`), so the `Range`/`If-Range` headers, the streaming hash and the job rows are all
 * genuinely exercised rather than mocked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FileDownloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var db: DroidLlmDatabase
    private lateinit var repository: LocalModelRepository
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            DroidLlmDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = LocalModelRepository(db)
        server = MockWebServer().apply { start() }
        client = OkHttpClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    @Test
    fun `downloads a file, commits it and records a completed job`() = runTest {
        val (modelId, fileId) = registerModel()
        val payload = "a complete gguf file".toByteArray()
        server.enqueue(ok(payload, etag = "\"v1\""))

        val result = download(modelId, fileId, expectedSha256 = payload.sha256(), expectedSizeBytes = payload.size.toLong())

        assertEquals(payload.sha256(), result.sha256)
        assertEquals(payload.size.toLong(), result.bytesDownloaded)
        assertEquals(payload.toList(), result.file.readBytes().toList())
        assertFalse(partialOf(result.file).exists())

        val job = repository.findDownloadJob(result.jobId)!!
        assertEquals(DownloadStatus.COMPLETED, job.status)
        assertEquals(payload.size.toLong(), job.bytesDownloaded)
        assertEquals(payload.size.toLong(), job.totalBytes)
        assertEquals("\"v1\"", job.etag)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `resumes from the partial file with a range request`() = runTest {
        val (modelId, fileId) = registerModel()
        val full = "0123456789".toByteArray()
        val target = target()
        partialOf(target).apply { parentFile!!.mkdirs() }.writeBytes(full.copyOfRange(0, 4))
        val jobId = seedJob(modelId, fileId, bytes = 4, etag = "\"v1\"")
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 4-9/10")
                .setHeader("ETag", "\"v1\"")
                .setBody(Buffer().write(full.copyOfRange(4, 10))),
        )

        val result = download(modelId, fileId, target = target, expectedSha256 = full.sha256(), expectedSizeBytes = 10, jobId = jobId)

        val request = server.takeRequest()
        assertEquals("bytes=4-", request.getHeader("Range"))
        assertEquals("\"v1\"", request.getHeader("If-Range"))
        assertEquals(full.sha256(), result.sha256)
        assertEquals(full.toList(), target.readBytes().toList())
        assertEquals(DownloadStatus.COMPLETED, repository.findDownloadJob(jobId)!!.status)
    }

    @Test
    fun `a partial file without a validator restarts from zero`() = runTest {
        val (modelId, fileId) = registerModel()
        val full = "unchanged bytes".toByteArray()
        val target = target()
        partialOf(target).apply { parentFile!!.mkdirs() }.writeBytes("stale".toByteArray())
        server.enqueue(ok(full))

        download(modelId, fileId, target = target, expectedSha256 = full.sha256())

        assertNull(server.takeRequest().getHeader("Range"))
        assertEquals(full.toList(), target.readBytes().toList())
    }

    @Test
    fun `restarts when the server ignores the range`() = runTest {
        val (modelId, fileId) = registerModel()
        val full = "ignored range".toByteArray()
        val target = target()
        partialOf(target).apply { parentFile!!.mkdirs() }.writeBytes("stale".toByteArray())
        val jobId = seedJob(modelId, fileId, bytes = 5, etag = "\"v1\"")
        // A server that answers a ranged request with 200 must be treated as a full restart.
        server.enqueue(ok(full))

        val result = download(modelId, fileId, target = target, expectedSha256 = full.sha256(), jobId = jobId)

        assertEquals("bytes=5-", server.takeRequest().getHeader("Range"))
        assertEquals(full.sha256(), result.sha256)
        assertEquals(full.toList(), target.readBytes().toList())
    }

    @Test
    fun `a satisfied range is treated as an already complete file`() = runTest {
        val (modelId, fileId) = registerModel()
        val full = "complete".toByteArray()
        val target = target()
        partialOf(target).apply { parentFile!!.mkdirs() }.writeBytes(full)
        val jobId = seedJob(modelId, fileId, bytes = full.size.toLong(), etag = "\"v1\"")
        server.enqueue(MockResponse().setResponseCode(416))

        val result = download(
            modelId, fileId, target = target,
            expectedSha256 = full.sha256(), expectedSizeBytes = full.size.toLong(), jobId = jobId,
        )

        assertEquals("bytes=8-", server.takeRequest().getHeader("Range"))
        assertEquals(full.sha256(), result.sha256)
        assertEquals(full.toList(), target.readBytes().toList())
        assertEquals(DownloadStatus.COMPLETED, repository.findDownloadJob(jobId)!!.status)
    }

    @Test
    fun `a sha256 mismatch fails and leaves nothing committed`() = runTest {
        val (modelId, fileId) = registerModel()
        val target = target()
        server.enqueue(ok("real bytes".toByteArray()))

        val failure = expectFailure {
            download(modelId, fileId, target = target, expectedSha256 = "0".repeat(64))
        }

        assertTrue(failure is DownloadVerificationException)
        assertFalse(target.exists())
        assertFalse(partialOf(target).exists())
        assertEquals(DownloadStatus.FAILED, repository.downloadJobsFor(modelId).single().status)
    }

    @Test
    fun `a size mismatch fails verification`() = runTest {
        val (modelId, fileId) = registerModel()
        val target = target()
        server.enqueue(ok("short".toByteArray()))

        val failure = expectFailure { download(modelId, fileId, target = target, expectedSizeBytes = 99L) }

        assertTrue(failure is DownloadVerificationException)
        assertFalse(target.exists())
    }

    @Test
    fun `a gated response surfaces the status code and fails the job`() = runTest {
        val (modelId, fileId) = registerModel()
        val target = target()
        server.enqueue(MockResponse().setResponseCode(401))

        val failure = expectFailure { download(modelId, fileId, target = target) }

        assertEquals(401, (failure as SourceHttpException).statusCode)
        assertFalse(target.exists())
        assertEquals(DownloadStatus.FAILED, repository.downloadJobsFor(modelId).single().status)
    }

    @Test
    fun `forwards caller headers so a gated repo can authenticate`() = runTest {
        val (modelId, fileId) = registerModel()
        server.enqueue(ok("bytes".toByteArray()))

        download(modelId, fileId, headers = mapOf("Authorization" to "Bearer hf_token"))

        assertEquals("Bearer hf_token", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `a failed transfer can be retried without duplicating its job`() = runTest {
        val (modelId, fileId) = registerModel()
        val payload = "payload".toByteArray()
        server.enqueue(MockResponse().setResponseCode(500))

        expectFailure { download(modelId, fileId, expectedSha256 = payload.sha256()) }

        val failed = repository.downloadJobsFor(modelId).single()
        assertEquals(DownloadStatus.FAILED, failed.status)
        assertNotNull(failed.error)

        server.enqueue(ok(payload))
        val result = download(modelId, fileId, expectedSha256 = payload.sha256(), jobId = failed.id)

        assertEquals(failed.id, result.jobId)
        assertEquals(DownloadStatus.COMPLETED, repository.findDownloadJob(failed.id)!!.status)
        assertEquals(1, repository.downloadJobsFor(modelId).size)
    }

    @Test
    fun `a multi-chunk body is hashed and assembled correctly`() = runTest {
        val (modelId, fileId) = registerModel()
        val payload = ByteArray(200 * 1024) { (it % 251).toByte() }
        val target = target()
        server.enqueue(ok(payload))

        val result = downloader(progressIntervalMillis = 0L)
            .download(request(modelId, fileId, target = target, expectedSha256 = payload.sha256(), expectedSizeBytes = payload.size.toLong()))

        assertEquals(payload.sha256(), result.sha256)
        assertEquals(payload.toList(), target.readBytes().toList())
    }

    @Test
    fun `refuses a transfer the device cannot fit before touching the network`() = runTest {
        val (modelId, fileId) = registerModel()
        val target = target()

        val failure = expectFailure {
            download(modelId, fileId, target = target, expectedSizeBytes = Long.MAX_VALUE)
        }

        assertTrue(failure is InsufficientStorageException)
        assertFalse(target.exists())
        assertEquals(0, server.requestCount)
        assertTrue(repository.downloadJobsFor(modelId).isEmpty())
    }

    // --- fixtures ------------------------------------------------------------------------------

    /** A model plus its single file row, so the `download_jobs` foreign key is satisfiable. */
    private suspend fun registerModel(): Pair<Long, Long> {
        val modelId = repository.add(
            LocalModel(
                displayName = "Qwen3 4B",
                sourceType = SourceType.HUGGING_FACE,
                state = ModelState.DOWNLOADING,
                files = listOf(
                    ModelFile(role = FileRole.MAIN, fileName = FILE_NAME, localPath = "", sizeBytes = 0L),
                ),
            ),
        )
        return modelId to repository.findById(modelId)!!.files.single().id
    }

    /** A `PAUSED` job row as an interrupted transfer would have left behind. */
    private suspend fun seedJob(modelId: Long, fileId: Long, bytes: Long, etag: String): Long =
        repository.saveDownloadJob(
            DownloadJob(
                modelId = modelId,
                fileId = fileId,
                sourceUrl = server.url("/$FILE_NAME").toString(),
                bytesDownloaded = bytes,
                etag = etag,
                status = DownloadStatus.PAUSED,
            ),
        )

    private fun downloader(progressIntervalMillis: Long = 2_000L): FileDownloader =
        FileDownloader(client, repository, progressIntervalMillis = progressIntervalMillis)

    private suspend fun download(
        modelId: Long,
        fileId: Long,
        target: File = target(),
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
        headers: Map<String, String> = emptyMap(),
        jobId: Long = 0L,
    ): CompletedDownload = downloader().download(
        request(modelId, fileId, target, expectedSha256, expectedSizeBytes, headers, jobId),
    )

    private fun request(
        modelId: Long,
        fileId: Long,
        target: File = target(),
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
        headers: Map<String, String> = emptyMap(),
        jobId: Long = 0L,
    ) = DownloadRequest(
        modelId = modelId,
        fileId = fileId,
        url = server.url("/$FILE_NAME").toString(),
        target = target,
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
        headers = headers,
        jobId = jobId,
    )

    private suspend fun expectFailure(block: suspend () -> Unit): Throwable = try {
        block()
        throw AssertionError("expected the download to fail")
    } catch (failure: Throwable) {
        failure
    }

    private fun ok(payload: ByteArray, etag: String? = null): MockResponse =
        MockResponse().setResponseCode(200).apply {
            etag?.let { setHeader("ETag", it) }
            setBody(Buffer().write(payload))
        }

    private fun target(): File = File(File(temp.root, "models"), FILE_NAME)

    private fun partialOf(target: File): File = File(target.parentFile, target.name + ".part")

    private fun ByteArray.sha256(): String =
        MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }

    private companion object {
        const val FILE_NAME = "qwen3-4b-Q4_K_M.gguf"
    }
}
