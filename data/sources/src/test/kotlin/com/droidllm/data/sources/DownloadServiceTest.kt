package com.droidllm.data.sources

import android.app.Notification
import android.app.NotificationManager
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
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Drives [DownloadService] the way the platform would: hand it an intent, let it run a real
 * transfer against a `MockWebServer`, and check that it reaches the foreground, surfaces the
 * outcome in a notification and stops itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadServiceTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: DroidLlmDatabase
    private lateinit var repository: LocalModelRepository
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, DroidLlmDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = LocalModelRepository(db)
        server = MockWebServer().apply { start() }
        DownloadService.downloader = FileDownloader(OkHttpClient(), repository)
    }

    @After
    fun tearDown() {
        DownloadService.downloader = null
        server.shutdown()
        db.close()
    }

    @Test
    fun `start builds an intent that carries the request`() {
        val request = request(modelId = 1L, fileId = 2L)

        val intent = DownloadService.intentFor(context, request)

        assertEquals(DownloadService::class.java.name, intent.component!!.className)
        assertEquals(DownloadService.ACTION_DOWNLOAD, intent.action)
        assertEquals(
            request,
            intent.getSerializableExtra(DownloadService.EXTRA_REQUEST, DownloadRequest::class.java),
        )
    }

    @Test
    fun `runs the transfer in the foreground, verifies it and stops itself`() {
        val (modelId, fileId) = runBlocking { registerModel() }
        val payload = "downloaded by the service".toByteArray()
        server.enqueue(ok(payload))

        val request = request(
            modelId,
            fileId,
            expectedSha256 = payload.sha256(),
            expectedSizeBytes = payload.size.toLong(),
        )
        drive(request)

        val job = runBlocking { awaitSettledJob(modelId) }
        assertEquals(DownloadStatus.COMPLETED, job.status)
        assertEquals(payload.size.toLong(), job.bytesDownloaded)
        assertEquals(payload.toList(), request.target.readBytes().toList())

        // startForeground posted an initial notification; the transfer then published the outcome.
        val texts = runBlocking { awaitNotificationTexts { it.startsWith("Downloaded") } }
        assertTrue("expected a completion notification, got $texts", texts.any { it.startsWith("Downloaded") })
    }

    @Test
    fun `reports a failed transfer in the notification`() {
        val (modelId, fileId) = runBlocking { registerModel() }
        server.enqueue(MockResponse().setResponseCode(500))

        drive(request(modelId, fileId))

        assertEquals(DownloadStatus.FAILED, runBlocking { awaitSettledJob(modelId) }.status)
        val texts = runBlocking { awaitNotificationTexts { it.contains("failed") } }
        assertTrue("expected a failure notification, got $texts", texts.any { it.contains("failed") })
    }

    @Test
    fun `the in-flight notification offers a cancel action that pauses the job`() {
        val (modelId, fileId) = runBlocking { registerModel() }
        // Trickle the body so the transfer is still running when the cancel is delivered.
        server.enqueue(ok(ByteArray(128 * 1024)).throttleBody(4 * 1024, 100, TimeUnit.MILLISECONDS))

        val request = request(modelId, fileId)
        val controller = Robolectric
            .buildService(DownloadService::class.java, DownloadService.intentFor(context, request))
            .create()
            .apply { startCommand(0, 0) }

        runBlocking { awaitRunningJob(modelId) }
        val actions = shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications.last().actions.orEmpty()
        assertTrue(
            "expected a cancel action, got ${actions.map { it.title }}",
            actions.any { it.title.toString() == "Cancel" },
        )

        controller.get().onStartCommand(DownloadService.cancelIntentFor(context, request), 0, 1)

        assertEquals(DownloadStatus.PAUSED, runBlocking { awaitSettledJob(modelId) }.status)
        val texts = runBlocking { awaitNotificationTexts { it == "Download cancelled" } }
        assertTrue("expected a cancellation notification, got $texts", texts.any { it == "Download cancelled" })
    }

    // --- fixtures ------------------------------------------------------------------------------

    private fun drive(request: DownloadRequest) {
        Robolectric.buildService(DownloadService::class.java, DownloadService.intentFor(context, request))
            .create()
            .startCommand(0, 0)
    }

    private fun notificationTexts(): List<String> =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .mapNotNull { it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() }

    /** Waits until the worker thread has begun the transfer and persisted its `RUNNING` row. */
    private suspend fun awaitRunningJob(modelId: Long) {
        withTimeout(15_000) {
            while (repository.downloadJobsFor(modelId).firstOrNull()?.status != DownloadStatus.RUNNING) {
                delay(5)
            }
        }
    }

    /** Waits for the worker thread to finish the job, so assertions see a settled row. */
    private suspend fun awaitSettledJob(modelId: Long): DownloadJob {
        withTimeout(15_000) {
            while (true) {
                val job = repository.downloadJobsFor(modelId).firstOrNull()
                if (job != null && job.status != DownloadStatus.RUNNING && job.status != DownloadStatus.PENDING) {
                    return@withTimeout
                }
                delay(20)
            }
        }
        return repository.downloadJobsFor(modelId).first()
    }

    /**
     * Polls the posted notifications until one's text satisfies [predicate]. A job row settles before
     * its outcome notification is published, so an assertion right after [awaitSettledJob] can race
     * the worker thread; on timeout the texts seen so far are returned for the assertion to report.
     */
    private suspend fun awaitNotificationTexts(predicate: (String) -> Boolean): List<String> =
        try {
            withTimeout(15_000) {
                var texts = notificationTexts()
                while (texts.none(predicate)) {
                    delay(5)
                    texts = notificationTexts()
                }
                texts
            }
        } catch (_: TimeoutCancellationException) {
            notificationTexts()
        }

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

    private fun request(
        modelId: Long,
        fileId: Long,
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
    ) = DownloadRequest(
        modelId = modelId,
        fileId = fileId,
        url = server.url("/$FILE_NAME").toString(),
        target = File(File(temp.root, "models"), FILE_NAME),
        expectedSha256 = expectedSha256,
        expectedSizeBytes = expectedSizeBytes,
    )

    private fun ok(payload: ByteArray): MockResponse =
        MockResponse().setResponseCode(200).setBody(Buffer().write(payload))

    private fun ByteArray.sha256(): String =
        MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }

    private companion object {
        const val FILE_NAME = "qwen3-4b-Q4_K_M.gguf"
    }
}
