package com.droidllm.data.sources

import com.droidllm.core.model.DownloadJob
import com.droidllm.core.model.DownloadStatus
import com.droidllm.data.store.LocalModelRepository
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody

/**
 * Resumable, hash-verified transfer of one remote file into the model directory
 * (`docs/03-sources-and-store.md` §5).
 *
 * The engine is source-agnostic: it takes a plain URL, so it serves Hugging Face, ModelScope and
 * anything else. Xet-backed HF repos need no special handling — `/resolve/` redirects to a CDN
 * bridge that answers `Range` with `206`, and the SHA-256 still arrives as `X-Linked-ETag`.
 *
 * Three properties it guarantees:
 * - **Resumable**: progress (`bytesDownloaded`, validator) is persisted to `download_jobs`, and a
 *   later call with the same [DownloadRequest.jobId] continues from the partial `.part` file. A
 *   resume is only attempted when a validator (`ETag`/`Last-Modified`) was stored, and it is sent as
 *   `If-Range` so a changed remote file restarts instead of appending onto stale bytes.
 * - **Verified**: SHA-256 is computed while streaming and compared to [DownloadRequest.expectedSha256]
 *   *before* anything lands at the target path.
 * - **Atomic**: bytes go to `<name>.part` and are only moved into place after verification, so a
 *   half-written model can never be seen as complete.
 *
 * Resuming re-reads the partial file to seed the digest, because a single pass cannot hash bytes it
 * never saw. That cost only applies when a transfer is actually resumed.
 *
 * Model-state transitions are deliberately *not* here: the caller owns the model state machine
 * (`docs/03-sources-and-store.md` §9), this class owns the file transfer and its job row.
 */
class FileDownloader(
    private val http: OkHttpClient,
    private val repository: LocalModelRepository,
    private val clock: () -> Instant = Instant::now,
    /** How often transfer progress is written to the job row, in milliseconds. */
    private val progressIntervalMillis: Long = PROGRESS_INTERVAL_MILLIS,
) {

    /**
     * Downloads [DownloadRequest.url] to [DownloadRequest.target], resuming [DownloadRequest.jobId]
     * when it names a job whose partial file and validator are still intact.
     *
     * @param onProgress called off the main thread as bytes land, throttled by
     *   [progressIntervalMillis]; the foreground service drives its notification from it.
     * @throws SourceHttpException when the server answers with a non-success status (401/403 means a
     *   gated repo needs a token; the job row is left `FAILED` either way).
     * @throws DownloadVerificationException when the downloaded bytes do not match
     *   [DownloadRequest.expectedSha256] or [DownloadRequest.expectedSizeBytes]; the partial file is
     *   discarded, since retrying it could never succeed.
     * @throws InsufficientStorageException when the remaining bytes do not fit in the free space
     *   left on the device; nothing is transferred and nothing is written.
     * @throws IOException on a transport failure; the partial file is kept so the next call resumes.
     * @throws CancellationException when the caller cancels; the job is marked `PAUSED`, not `FAILED`.
     */
    suspend fun download(
        request: DownloadRequest,
        onProgress: (bytesDownloaded: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): CompletedDownload = withContext(Dispatchers.IO) {
        request.target.parentFile?.mkdirs()
        val partial = partialFileFor(request.target)

        val prior = request.jobId.takeIf { it > 0L }?.let { repository.findDownloadJob(it) }
        // Without a stored validator we cannot tell whether the remote file changed, so start over.
        val resumeFrom = if (prior?.etag != null) partial.length() else 0L
        requireFreeSpace(request, resumeFrom)

        val jobId = repository.saveDownloadJob(
            DownloadJob(
                id = prior?.id ?: 0L,
                modelId = request.modelId,
                fileId = request.fileId,
                sourceUrl = request.url,
                bytesDownloaded = resumeFrom,
                totalBytes = prior?.totalBytes,
                etag = prior?.etag,
                status = DownloadStatus.RUNNING,
                updatedAt = clock(),
            ),
        )

        transfer(request, partial, resumeFrom, prior?.etag, jobId, onProgress)
    }

    private suspend fun transfer(
        request: DownloadRequest,
        partial: File,
        resumeFrom: Long,
        validator: String?,
        jobId: Long,
        onProgress: (Long, Long?) -> Unit,
    ): CompletedDownload {
        var validatorInUse = validator
        var total: Long? = null
        try {
            return http.newCall(buildRequest(request, resumeFrom, validator)).execute().use { response ->
                // 416 means our resume point is already at EOF — the file is complete, not an error.
                val alreadyComplete = resumeFrom > 0L && response.code == HTTP_RANGE_NOT_SATISFIABLE
                if (!response.isSuccessful && !alreadyComplete) {
                    throw SourceHttpException(response.code, request.url)
                }
                validatorInUse = response.header(HEADER_ETAG)
                    ?: response.header(HEADER_LAST_MODIFIED)
                    ?: validator

                val resuming = resumeFrom > 0L && response.code == HTTP_PARTIAL
                val startAt = if (resuming || alreadyComplete) resumeFrom else 0L
                if (startAt == 0L) partial.delete()

                total = totalBytesOf(response, startAt)
                val digest = MessageDigest.getInstance(SHA_256)
                if (startAt > 0L) digest.updateFrom(partial)

                val written = if (alreadyComplete) {
                    startAt
                } else {
                    copyBody(
                        body = response.body ?: throw IOException("HTTP ${response.code} carried no body"),
                        partial = partial,
                        startAt = startAt,
                        digest = digest,
                        onProgress = { bytes ->
                            persist(jobId, request, bytes, total, validatorInUse, DownloadStatus.RUNNING)
                            onProgress(bytes, total)
                        },
                    )
                }

                val sha256 = digest.digest().toHex()
                verify(sha256, written, request, partial)
                commit(partial, request.target)
                persist(jobId, request, written, total ?: written, validatorInUse, DownloadStatus.COMPLETED)
                CompletedDownload(request.target, written, sha256, jobId)
            }
        } catch (canceled: CancellationException) {
            // The coroutine is already cancelled, so the write needs its own scope to land.
            withContext(NonCancellable) {
                persist(jobId, request, partial.length(), total, validatorInUse, DownloadStatus.PAUSED)
            }
            throw canceled
        } catch (failure: IOException) {
            persist(jobId, request, partial.length(), total, validatorInUse, DownloadStatus.FAILED, failure.message)
            throw failure
        }
    }

    /**
     * Refuses a transfer the device cannot hold before any bytes are fetched
     * (`docs/08-improvement-plan.md` §3.3 B9). The check runs on every path, including a resume, so
     * a download can never run itself out of storage and leave the library half-written. A source
     * that reports no size skips the check — nothing to compare against.
     */
    private fun requireFreeSpace(request: DownloadRequest, resumeFrom: Long) {
        val expected = request.expectedSizeBytes ?: return
        val remaining = expected - resumeFrom
        if (remaining <= 0L) return
        val free = request.target.parentFile?.usableSpace ?: return
        if (remaining > free) {
            throw InsufficientStorageException(
                "not enough free space for ${request.target.name}: " +
                    "${(remaining + MIB - 1) / MIB} MiB still to fetch, only ${free / MIB} MiB free",
            )
        }
    }

    /**
     * Streams the body into [partial], hashing as it goes. Returns the total bytes now on disk.
     *
     * The loop checks for cancellation on every chunk so the service's cancel action takes effect
     * within a chunk rather than waiting for the next progress tick; the bytes already read stay in
     * [partial], so the job resumes from there.
     */
    private suspend fun copyBody(
        body: ResponseBody,
        partial: File,
        startAt: Long,
        digest: MessageDigest,
        onProgress: suspend (Long) -> Unit,
    ): Long {
        var written = startAt
        var lastProgressAt = clock().toEpochMilli()
        FileOutputStream(partial, startAt > 0L).use { output ->
            body.byteStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    written += read
                    val now = clock().toEpochMilli()
                    if (now - lastProgressAt >= progressIntervalMillis) {
                        lastProgressAt = now
                        onProgress(written)
                    }
                }
            }
            output.flush()
            // Flush to the device before committing, so a crash cannot leave a short file in place.
            output.fd.sync()
        }
        return written
    }

    private fun buildRequest(request: DownloadRequest, resumeFrom: Long, validator: String?): Request =
        Request.Builder()
            .url(request.url)
            .apply { request.headers.forEach { (name, value) -> header(name, value) } }
            .apply {
                if (resumeFrom > 0L && validator != null) {
                    header(HEADER_RANGE, "bytes=$resumeFrom-")
                    header(HEADER_IF_RANGE, validator)
                }
            }
            .build()

    /** Total file size: `Content-Range` beats `Content-Length`, which is absent for a chunked body. */
    private fun totalBytesOf(response: Response, startAt: Long): Long? {
        response.header(HEADER_CONTENT_RANGE)
            ?.substringAfterLast('/')
            ?.trim()
            ?.toLongOrNull()
            ?.let { return it }
        val length = response.body?.contentLength() ?: -1L
        return if (length >= 0L) startAt + length else null
    }

    private fun verify(sha256: String, written: Long, request: DownloadRequest, partial: File) {
        val expectedHash = request.expectedSha256
        if (expectedHash != null && !sha256.equals(expectedHash, ignoreCase = true)) {
            partial.delete()
            throw DownloadVerificationException(
                "SHA-256 mismatch for ${request.url}: expected $expectedHash, got $sha256",
            )
        }
        val expectedSize = request.expectedSizeBytes
        if (expectedSize != null && written != expectedSize) {
            partial.delete()
            throw DownloadVerificationException(
                "size mismatch for ${request.url}: expected $expectedSize bytes, got $written",
            )
        }
    }

    /**
     * Moves the verified partial file onto the target. `ATOMIC_MOVE` is what we want on Android;
     * hosts whose rename cannot replace an existing file (and filesystems without atomic moves) fall
     * back to a plain replace.
     */
    private fun commit(partial: File, target: File) {
        runCatching { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            .recoverCatching { Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            .getOrThrow()
    }

    private suspend fun persist(
        jobId: Long,
        request: DownloadRequest,
        bytes: Long,
        total: Long?,
        etag: String?,
        status: DownloadStatus,
        error: String? = null,
    ) {
        repository.saveDownloadJob(
            DownloadJob(
                id = jobId,
                modelId = request.modelId,
                fileId = request.fileId,
                sourceUrl = request.url,
                bytesDownloaded = bytes,
                totalBytes = total,
                etag = etag,
                status = status,
                error = error,
                updatedAt = clock(),
            ),
        )
    }

    /** Re-reads [file] into [this] digest in bounded chunks — the partial file may be gigabytes. */
    private fun MessageDigest.updateFrom(file: File) {
        val buffer = ByteArray(BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                update(buffer, 0, read)
            }
        }
    }

    private fun partialFileFor(target: File): File = File(target.parentFile, target.name + PARTIAL_SUFFIX)

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            append(HEX_DIGITS[(byte.toInt() shr 4) and 0xF])
            append(HEX_DIGITS[byte.toInt() and 0xF])
        }
    }

    private companion object {
        const val BUFFER_BYTES = 1 shl 16
        const val MIB = 1024L * 1024L
        const val PROGRESS_INTERVAL_MILLIS = 2_000L
        const val SHA_256 = "SHA-256"
        const val PARTIAL_SUFFIX = ".part"
        const val HEX_DIGITS = "0123456789abcdef"
        const val HTTP_PARTIAL = 206
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val HEADER_RANGE = "Range"
        const val HEADER_IF_RANGE = "If-Range"
        const val HEADER_CONTENT_RANGE = "Content-Range"
        const val HEADER_ETAG = "ETag"
        const val HEADER_LAST_MODIFIED = "Last-Modified"
    }
}

/**
 * What to download, where to put it, and how to check it.
 *
 * `Serializable` so the foreground service can be handed one as an `Intent` extra.
 */
data class DownloadRequest(
    /** Owning model's id — the `download_jobs` foreign key (`docs/03-sources-and-store.md` §7). */
    val modelId: Long,
    /** The `files` row this transfer fills in. */
    val fileId: Long,
    val url: String,
    /** Final absolute path; the transfer stages through `<target>.part` and moves it here. */
    val target: File,
    /** Expected whole-file SHA-256, normally from `ModelSource.resolveSha256`; `null` skips the check. */
    val expectedSha256: String? = null,
    /** Expected size in bytes, normally `RemoteFile.sizeBytes`; `null` skips the check. */
    val expectedSizeBytes: Long? = null,
    /** Extra request headers — e.g. `Authorization: Bearer …` for a gated repo. */
    val headers: Map<String, String> = emptyMap(),
    /** An existing `download_jobs` row to resume; `0` starts a fresh one. */
    val jobId: Long = 0L,
) : Serializable

/** A committed, verified file. */
data class CompletedDownload(
    val file: File,
    val bytesDownloaded: Long,
    /** The SHA-256 computed while streaming; the caller stores it on the `files` row. */
    val sha256: String,
    val jobId: Long,
)

/**
 * The bytes did not match what the source promised
 * (`docs/03-sources-and-store.md` §5). The partial file is discarded, so this is not retryable
 * without a fresh download.
 */
class DownloadVerificationException(message: String) : IOException(message)

/**
 * The device does not have room for the remaining bytes
 * (`docs/08-improvement-plan.md` §3.3 B9). Raised before the network is touched, so retrying after
 * freeing space is always safe.
 */
class InsufficientStorageException(message: String) : IOException(message)
