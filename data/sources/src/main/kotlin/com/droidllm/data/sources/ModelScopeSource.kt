package com.droidllm.data.sources

import com.droidllm.core.model.License
import com.droidllm.core.model.RepoId
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * ModelScope as a [ModelSource] (`docs/03-sources-and-store.md` §3).
 *
 * ModelScope's URL scheme is not the Hub's, so every endpoint is pinned here — exactly what §3 asks
 * for, so a future upstream change stays localized to this class:
 *  - **list** — `GET /api/v1/models/{owner}/{name}/repo/files?Revision=master&Recursive=true`. The
 *    response is wrapped in the `{Code, Data, Message, RequestId, Success}` envelope; LFS files carry
 *    a full 64-hex SHA-256 in `Data.Files[].Sha256`, so [resolveSha256] needs no second request.
 *    ModelScope throttles that path far harder than the rest (403 while the model endpoint answers
 *    200), so a non-2xx falls back to `Data.ModelInfos.gguf.gguf_file_list` — GGUFs only, flat names,
 *    and therefore no projector files.
 *  - **download** — `GET /api/v1/models/{owner}/{name}/repo?Revision=master&FilePath={path}`, which
 *    answers `302` to a signed, expiring CDN URL. The CDN honours `Range`/`If-Range` and echoes the
 *    listing's hash as `X-Linked-ETag`, so [FileDownloader] resumes and verifies against it without
 *    any change.
 *  - **licence** — `GET /api/v1/models/{owner}/{name}` → `Data.License`.
 *  - **search** — `PUT /api/v1/dolphin/models` with a paged JSON body (`GET`/`POST` on that path, and
 *    `POST /api/v1/models`, answer 404/401), returning `Data.Model.Models[]` + `TotalCount`.
 *
 * Two ModelScope quirks are absorbed here rather than leaking to callers: its WAF answers a plain
 * client with `403` (`Code: 10013201001`, "too frequent") and its request rate is aggressively
 * limited, so these requests carry browser-like headers; and gating is **not** exposed (sampled
 * `ApprovalMode`/`ProtectedMode`/`Visibility` do not discriminate gated from open repos), so
 * [License.requiresAcceptance] and [RemoteModel.gated] are always `false`.
 *
 * @param http the shared client — timeouts, caching and interceptors are the caller's policy.
 * @param baseUrl the ModelScope origin; overridable for mirrors and for tests.
 */
class ModelScopeSource(
    private val http: OkHttpClient,
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL,
) : ModelSource {

    override suspend fun search(query: String, page: String?): ResultPage<RemoteModel> =
        withContext(Dispatchers.IO) {
            // The cursor is this source's own page number, 1-based (`PageNumber = 0` is a 400).
            val pageNumber = page?.toIntOrNull()?.takeIf { it > 0 } ?: FIRST_PAGE
            val request = newRequest(searchUrl())
                .put(
                    json.encodeToString(
                        SearchRequestDto(name = query, pageNumber = pageNumber, pageSize = SEARCH_PAGE_SIZE),
                    ).toRequestBody(JSON_MEDIA_TYPE),
                )
                .build()

            val data = json.decodeFromString<EnvelopeDto<SearchDataDto>>(execute(request)).data
            val models = data?.model?.models.orEmpty().mapNotNull { it.toRemoteModel() }
            val total = data?.model?.totalCount
            // A short page means the tail was reached; otherwise paginate until `TotalCount` is met
            // (a missing `TotalCount` therefore means "show one page and stop").
            val hasMore = models.size == SEARCH_PAGE_SIZE &&
                total != null &&
                pageNumber.toLong() * SEARCH_PAGE_SIZE < total
            ResultPage(items = models, nextPage = if (hasMore) (pageNumber + 1).toString() else null)
        }

    override suspend fun listFiles(repo: RepoId, revision: String): List<RemoteFile> =
        withContext(Dispatchers.IO) {
            // `/repo/files` is the richer listing — full paths and projector files — but ModelScope's
            // WAF throttles it hard (403 while the model endpoint answers 200), so a non-2xx falls
            // back to the model endpoint's `gguf_file_list`. A cancellation or I/O failure is not a
            // throttling signal, so it propagates untouched.
            try {
                files(repo, revision)
            } catch (throttled: SourceHttpException) {
                ggufFiles(repo, revision)
            }
        }

    private fun files(repo: RepoId, revision: String): List<RemoteFile> {
        val data = json.decodeFromString<EnvelopeDto<FilesDataDto>>(
            execute(newRequest(filesUrl(repo, revision), referer = repoUrl(repo) + FILES_PATH).get().build()),
        ).data
        return data?.files.orEmpty()
            .filter { it.path.endsWith(GGUF_SUFFIX, ignoreCase = true) }
            .map { it.toRemoteFile() }
    }

    /** The fallback listing: every GGUF the model endpoint knows about, shards flattened in order. */
    private fun ggufFiles(repo: RepoId, revision: String): List<RemoteFile> {
        val data = json.decodeFromString<EnvelopeDto<ModelScopeInfoDto>>(
            execute(newRequest(modelInfoUrl(repo, revision)).get().build()),
        ).data
        return data?.modelInfos?.gguf?.files.orEmpty()
            .flatMap { it.fileInfo }
            .mapNotNull { it.toRemoteFile() }
    }

    override fun downloadUrl(repo: RepoId, file: RemoteFile, revision: String): String =
        baseUrl.newBuilder()
            .addPathSegments(API_MODELS)
            .addPathSegment(repo.owner)
            .addPathSegment(repo.name)
            .addPathSegment(REPO)
            .addQueryParameter(REVISION_PARAM, branch(revision))
            .addQueryParameter(FILE_PATH_PARAM, file.path)
            .build()
            .toString()

    override suspend fun resolveSha256(repo: RepoId, file: RemoteFile): String? =
        // ModelScope names the LFS hash in the listing, so this is the same value the downloader's
        // `X-Linked-ETag` check would see — no request needed. Non-LFS files expose none, and the
        // downloader skips the check for those.
        file.sha256?.lowercase()?.takeIf { SHA256.matches(it) }

    override suspend fun license(repo: RepoId): License? = withContext(Dispatchers.IO) {
        val data = json.decodeFromString<EnvelopeDto<ModelScopeInfoDto>>(
            execute(newRequest(modelInfoUrl(repo)).get().build()),
        ).data
        val name = data?.license?.takeIf { it.isNotBlank() } ?: return@withContext null
        License(
            name = name,
            url = data.licenseLink?.takeIf { it.isNotBlank() },
            // Gating is not exposed by ModelScope (see the class docs).
            requiresAcceptance = false,
        )
    }

    // --- HTTP ----------------------------------------------------------------------------------

    private fun execute(request: Request): String {
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw SourceHttpException(response.code, request.url.toString())
            return response.body?.string().orEmpty()
        }
    }

    /**
     * ModelScope's WAF rejects a client that does not look like its own web UI, so every request
     * carries a browser `User-Agent`/`Accept`; the file browser also sends the page it was made from.
     */
    private fun newRequest(url: HttpUrl, referer: String? = null): Request.Builder =
        Request.Builder()
            .url(url)
            .header(USER_AGENT, BROWSER_USER_AGENT)
            .header(ACCEPT, ACCEPT_JSON)
            .apply { referer?.let { header(REFERER, it) } }

    private fun searchUrl(): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(API_DOLPHIN_MODELS)
        .build()

    private fun filesUrl(repo: RepoId, revision: String): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(API_MODELS)
        .addPathSegment(repo.owner)
        .addPathSegment(repo.name)
        .addPathSegment(REPO)
        .addPathSegment(FILES)
        .addQueryParameter(REVISION_PARAM, branch(revision))
        .addQueryParameter(RECURSIVE_PARAM, "true")
        .build()

    private fun modelInfoUrl(repo: RepoId, revision: String? = null): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(API_MODELS)
        .addPathSegment(repo.owner)
        .addPathSegment(repo.name)
        .apply { revision?.let { addQueryParameter(REVISION_PARAM, branch(it)) } }
        .build()

    /** The catalogue page for [repo], used as the `Referer` the file browser would send. */
    private fun repoUrl(repo: RepoId): String = baseUrl.newBuilder()
        .addPathSegment(MODELS)
        .addPathSegment(repo.owner)
        .addPathSegment(repo.name)
        .build()
        .toString()

    /**
     * [ModelSource] borrows Hugging Face's default branch name (`main`); ModelScope's is `master`, so
     * the interface's default is translated here and an explicit revision is passed through as-is.
     */
    private fun branch(revision: String): String =
        if (revision == HUB_DEFAULT_BRANCH) DEFAULT_BRANCH else revision

    // --- decoding ------------------------------------------------------------------------------

    private fun ModelDto.toRemoteModel(): RemoteModel? {
        val owner = path?.takeIf { it.isNotBlank() } ?: return null
        val modelName = name?.takeIf { it.isNotBlank() } ?: return null
        return RemoteModel(
            repoId = RepoId(owner, modelName),
            author = owner,
            // ModelScope's task labels (`Tasks[].Name`) are the Hub's pipeline tags.
            pipelineTag = tasks.firstNotNullOfOrNull { it.name?.takeIf(String::isNotBlank) },
            downloads = downloads,
            // The field is `Stars`, but a "like" is what the UI shows.
            likes = stars,
            lastModified = lastUpdatedTime?.let(Instant::ofEpochSecond),
            tags = tags,
            license = license?.takeIf { it.isNotBlank() }?.let { License(name = it) },
            gated = false,
            // Unlike the Hub, the search itself reports the repository's total size, so no second
            // request is needed (`ModelSource.sizeHint`).
            sizeBytes = storageSize?.takeIf { it > 0L },
        )
    }

    private fun FileDto.toRemoteFile() = RemoteFile(
        path = path,
        sizeBytes = size ?: 0L,
        sha256 = sha256?.lowercase()?.takeIf { SHA256.matches(it) },
        isGguf = path.endsWith(GGUF_SUFFIX, ignoreCase = true),
        isProjectorCandidate = path.substringAfterLast('/').contains(MMPROJ, ignoreCase = true),
    )

    /** A `gguf_file_list` file: flat name (which is also what `FilePath=` wants) and possibly no hash. */
    private fun GgufFileDto.toRemoteFile(): RemoteFile? {
        if (!name.endsWith(GGUF_SUFFIX, ignoreCase = true)) return null
        return RemoteFile(
            path = name,
            sizeBytes = size ?: 0L,
            sha256 = sha256?.lowercase()?.takeIf { SHA256.matches(it) },
            isGguf = true,
            isProjectorCandidate = name.substringAfterLast('/').contains(MMPROJ, ignoreCase = true),
        )
    }

    // `encodeDefaults` matters: the search DTO documents the wire body through defaults, and the
    // endpoint expects the whole body (bare `Name`/`PageNumber` is not enough for it to filter).
    // `coerceInputValues` matters too: ModelScope writes an explicit `null` for a list it has no
    // values for (`"Tasks":null`), which would otherwise fail the whole search rather than fall back
    // to the field's default. `ignoreUnknownKeys` does not cover that case.
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private companion object {
        val DEFAULT_BASE_URL: HttpUrl = "https://modelscope.cn".toHttpUrl()
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val SHA256 = Regex("[0-9a-f]{64}")

        const val FIRST_PAGE = 1
        const val SEARCH_PAGE_SIZE = 30
        const val API_MODELS = "api/v1/models"
        const val API_DOLPHIN_MODELS = "api/v1/dolphin/models"
        const val REPO = "repo"
        const val FILES = "files"
        const val MODELS = "models"
        const val FILES_PATH = "/files"
        const val REVISION_PARAM = "Revision"
        const val FILE_PATH_PARAM = "FilePath"
        const val RECURSIVE_PARAM = "Recursive"
        const val HUB_DEFAULT_BRANCH = "main"
        const val DEFAULT_BRANCH = "master"
        const val GGUF_SUFFIX = ".gguf"
        const val MMPROJ = "mmproj"
        const val USER_AGENT = "User-Agent"
        const val ACCEPT = "Accept"
        const val REFERER = "Referer"
        const val ACCEPT_JSON = "application/json, text/plain, */*"
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"
    }
}

/**
 * ModelScope's uniform `{Code, Data, Message, RequestId, Success}` envelope. Only `Data` is read: a
 * failure arrives as a non-2xx status (`403` `Code: 10013201001` when rate-limited), which
 * [execute] turns into a [SourceHttpException].
 */
@Serializable
private data class EnvelopeDto<T>(
    @SerialName("Data") val data: T? = null,
)

@Serializable
private data class SearchRequestDto(
    @SerialName("Name") val name: String,
    @SerialName("PageNumber") val pageNumber: Int,
    @SerialName("PageSize") val pageSize: Int,
    @SerialName("SortBy") val sortBy: String = "Default",
    @SerialName("Target") val target: String = "gguf",
    @SerialName("SingleCriterion") val singleCriterion: List<String> = emptyList(),
)

@Serializable
private data class SearchDataDto(
    @SerialName("Model") val model: PagedModelsDto? = null,
)

@Serializable
private data class PagedModelsDto(
    @SerialName("Models") val models: List<ModelDto> = emptyList(),
    @SerialName("TotalCount") val totalCount: Long? = null,
)

@Serializable
private data class ModelDto(
    /** The owner, e.g. `Qwen`. */
    @SerialName("Path") val path: String? = null,
    /** The repository name, e.g. `Qwen3-VL-4B-GGUF`. */
    @SerialName("Name") val name: String? = null,
    @SerialName("Downloads") val downloads: Long? = null,
    @SerialName("Stars") val stars: Long? = null,
    /** Unix seconds. */
    @SerialName("LastUpdatedTime") val lastUpdatedTime: Long? = null,
    @SerialName("License") val license: String? = null,
    @SerialName("Tags") val tags: List<String> = emptyList(),
    @SerialName("Tasks") val tasks: List<TaskDto> = emptyList(),
    /** Total bytes the repository occupies, reported by the search itself. */
    @SerialName("StorageSize") val storageSize: Long? = null,
)

@Serializable
private data class TaskDto(
    @SerialName("Name") val name: String? = null,
)

@Serializable
private data class FilesDataDto(
    @SerialName("Files") val files: List<FileDto> = emptyList(),
)

@Serializable
private data class FileDto(
    @SerialName("Path") val path: String = "",
    /** The real file size — ModelScope reports the object's size, not the LFS pointer's. */
    @SerialName("Size") val size: Long? = null,
    /** Only LFS files carry a hash; it is the same value the CDN echoes as `X-Linked-ETag`. */
    @SerialName("Sha256") val sha256: String? = null,
)

@Serializable
private data class ModelScopeInfoDto(
    @SerialName("License") val license: String? = null,
    @SerialName("LicenseLink") val licenseLink: String? = null,
    @SerialName("ModelInfos") val modelInfos: ModelInfosDto? = null,
)

/** The model endpoint's per-library metadata; only the GGUF listing is read here. */
@Serializable
private data class ModelInfosDto(
    @SerialName("gguf") val gguf: GgufListingDto? = null,
)

@Serializable
private data class GgufListingDto(
    @SerialName("gguf_file_list") val files: List<GgufQuantDto> = emptyList(),
)

/** One quantisation; a split model carries several shards in [fileInfo]. */
@Serializable
private data class GgufQuantDto(
    @SerialName("file_info") val fileInfo: List<GgufFileDto> = emptyList(),
)

@Serializable
private data class GgufFileDto(
    @SerialName("name") val name: String = "",
    @SerialName("size") val size: Long? = null,
    @SerialName("sha256") val sha256: String? = null,
)
