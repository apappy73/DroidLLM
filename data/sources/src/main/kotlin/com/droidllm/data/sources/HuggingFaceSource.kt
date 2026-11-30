package com.droidllm.data.sources

import com.droidllm.core.model.License
import com.droidllm.core.model.RepoId
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Hugging Face Hub as a [ModelSource] (`docs/03-sources-and-store.md` §2).
 *
 * Listing walks `/api/models/{repo}/tree/{revision}?recursive=true` and follows the `Link` header
 * for pagination; downloads use the `/resolve/{revision}/{path}` convention. LFS files carry their
 * SHA-256 in the listing (`lfs.oid`), which [resolveSha256] returns without a second request; for the
 * rare file that has none it falls back to the `X-Linked-Etag` response header.
 *
 * @param http the shared client — timeouts, caching and interceptors are the caller's policy.
 * @param baseUrl the Hub origin; overridable for mirrors and for tests.
 * @param token supplies `HF_TOKEN` for gated repositories. It is read lazily so a change in settings
 *   takes effect without rebuilding the source.
 */
class HuggingFaceSource(
    private val http: OkHttpClient,
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL,
    private val token: () -> String? = { null },
) : ModelSource {

    override suspend fun search(query: String, page: String?): ResultPage<RemoteModel> =
        withContext(Dispatchers.IO) {
            // `page` is the source's own next link, so it is followed verbatim (resolved against the
            // base only so a relative link still lands on the right origin).
            val url = page?.let { baseUrl.resolve(it) } ?: searchUrl(query)
            val response = fetch(url)
            ResultPage(
                items = json.decodeFromString<List<SearchItemDto>>(response.body)
                    .mapNotNull { it.toRemoteModel() },
                nextPage = response.nextPage,
            )
        }

    override suspend fun listFiles(repo: RepoId, revision: String): List<RemoteFile> =
        withContext(Dispatchers.IO) {
            val files = mutableListOf<RemoteFile>()
            var url: HttpUrl? = treeUrl(repo, revision)
            while (url != null) {
                val response = fetch(url)
                json.decodeFromString<List<TreeEntryDto>>(response.body)
                    .filter { it.type == FILE_TYPE }
                    .filter { it.path?.endsWith(GGUF_SUFFIX, ignoreCase = true) == true }
                    .mapNotNullTo(files) { it.toRemoteFile() }
                url = response.nextPage?.let { baseUrl.resolve(it) }
            }
            files
        }

    override fun downloadUrl(repo: RepoId, file: RemoteFile, revision: String): String =
        baseUrl.newBuilder()
            .addPathSegment(repo.owner)
            .addPathSegment(repo.name)
            .addPathSegments(RESOLVE)
            .addPathSegments(revision)
            .addPathSegments(file.path)
            .build()
            .toString()

    /** A gated repo's `/resolve` URL answers 401/403 unless the token rides along on the transfer. */
    override fun downloadHeaders(): Map<String, String> =
        token()?.takeIf { it.isNotBlank() }?.let { mapOf(AUTHORIZATION to "Bearer $it") }.orEmpty()

    override suspend fun resolveSha256(repo: RepoId, file: RemoteFile): String? {
        file.sha256?.let { return it }
        return withContext(Dispatchers.IO) { linkedEtag(downloadUrl(repo, file)) }
    }

    override suspend fun license(repo: RepoId): License? = withContext(Dispatchers.IO) {
        val info = json.decodeFromString<ModelInfoDto>(fetch(modelInfoUrl(repo)).body)
        val name = info.cardData?.license.asLicenseName()
        val gated = info.gated.asGatedFlag()
        // A gated repo must report a licence even when its card omits one, otherwise the UI would
        // have nothing to gate the download on.
        if (name == null && !gated) return@withContext null
        License(
            name = name ?: UNKNOWN_LICENSE,
            url = info.cardData?.licenseLink,
            requiresAcceptance = gated,
        )
    }

    override suspend fun sizeHint(repo: RepoId): Long? = withContext(Dispatchers.IO) {
        val info = json.decodeFromString<ModelInfoDto>(fetch(modelInfoUrl(repo)).body)
        // `usedStorage` is the whole repository — every quantisation and the card — not the file a
        // download would fetch, so callers present it as a total.
        info.usedStorage?.takeIf { it > 0L }
    }

    // --- HTTP ----------------------------------------------------------------------------------

    private fun fetch(url: HttpUrl): Page {
        val request = newRequest().url(url).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw SourceHttpException(response.code, url.toString())
            return Page(
                body = response.body?.string().orEmpty(),
                nextPage = response.header(LINK_HEADER)?.nextLink(),
            )
        }
    }

    private fun newRequest(): Request.Builder = Request.Builder().apply {
        token()?.takeIf { it.isNotBlank() }?.let { header(AUTHORIZATION, "Bearer $it") }
    }

    /** Reads the SHA-256 HF echoes on a `/resolve` response, if it looks like one. */
    private fun linkedEtag(url: String): String? {
        val request = newRequest().url(url).head().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val etag = response.header(X_LINKED_ETAG) ?: response.header(ETAG)
            return etag?.trim()?.trim('"')?.lowercase()?.takeIf { SHA256.matches(it) }
        }
    }

    private fun searchUrl(query: String): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(API_MODELS)
        .addQueryParameter("search", query)
        .addQueryParameter("limit", SEARCH_LIMIT.toString())
        .addQueryParameter("full", "false")
        .build()

    private fun treeUrl(repo: RepoId, revision: String): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(API_MODELS)
        .addPathSegment(repo.owner)
        .addPathSegment(repo.name)
        .addPathSegments(TREE)
        // A revision may itself contain slashes (`refs/pr/1`), so it is added as raw path segments.
        .addPathSegments(revision)
        .addQueryParameter("recursive", "true")
        .build()

    private fun modelInfoUrl(repo: RepoId): HttpUrl = baseUrl.newBuilder()
        .addPathSegments(API_MODELS)
        .addPathSegment(repo.owner)
        .addPathSegment(repo.name)
        .build()

    // --- decoding ------------------------------------------------------------------------------

    private fun SearchItemDto.toRemoteModel(): RemoteModel? {
        val identifier = modelId ?: id ?: return null
        val repo = RepoId.parse(identifier) ?: return null
        val isGated = gated.asGatedFlag()
        return RemoteModel(
            repoId = repo,
            author = author ?: repo.owner,
            pipelineTag = pipelineTag,
            downloads = downloads,
            likes = likes,
            lastModified = lastModified.toInstantOrNull(),
            tags = tags,
            license = tags.licenseFromTags(isGated),
            gated = isGated,
        )
    }

    private fun TreeEntryDto.toRemoteFile(): RemoteFile? {
        val filePath = path ?: return null
        return RemoteFile(
            path = filePath,
            sizeBytes = size ?: lfs?.size ?: 0L,
            // The tree endpoint names the LFS SHA-256 `oid`; the model endpoint calls it `sha256`.
            sha256 = lfs?.sha256 ?: lfs?.oid,
            isGguf = filePath.endsWith(GGUF_SUFFIX, ignoreCase = true),
            isProjectorCandidate = filePath.substringAfterLast('/').contains(MMPROJ, ignoreCase = true),
        )
    }

    private fun List<String>.licenseFromTags(gated: Boolean): License? =
        firstOrNull { it.startsWith(LICENSE_TAG_PREFIX) }
            ?.removePrefix(LICENSE_TAG_PREFIX)
            ?.takeIf { it.isNotBlank() }
            ?.let { License(name = it, requiresAcceptance = gated) }

    private fun String?.toInstantOrNull(): Instant? =
        this?.let { runCatching { Instant.parse(it) }.getOrNull() }

    /**
     * HF reports `gated` as `false` when open and as a string (`"auto"` / `"manual"`) when gated, so
     * the field has to be read structurally rather than as a boolean.
     */
    private fun JsonElement?.asGatedFlag(): Boolean = when (this) {
        null -> false
        is JsonPrimitive ->
            if (isString) content.isNotEmpty() && !content.equals("false", ignoreCase = true)
            else booleanOrNull ?: false
        else -> false
    }

    /** `cardData.license` is either a string or a list of strings depending on the repo. */
    private fun JsonElement?.asLicenseName(): String? = when (this) {
        is JsonPrimitive -> content.takeIf { isString && it.isNotBlank() }
        is JsonArray -> firstNotNullOfOrNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
        else -> null
    }

    /** Extracts the `<url>` whose link parameters include `rel="next"`. */
    private fun String.nextLink(): String? {
        val segment = split(',').firstOrNull { it.contains(NEXT_REL) } ?: return null
        val start = segment.indexOf('<')
        val end = segment.indexOf('>', start + 1)
        return if (start >= 0 && end > start) segment.substring(start + 1, end) else null
    }

    /** One HTTP response's body plus its parsed continuation link. */
    private class Page(val body: String, val nextPage: String?)

    private val json = Json { ignoreUnknownKeys = true }

    private companion object {
        val DEFAULT_BASE_URL: HttpUrl = "https://huggingface.co".toHttpUrl()
        val SHA256 = Regex("[0-9a-f]{64}")

        const val SEARCH_LIMIT = 30
        const val API_MODELS = "api/models"
        const val TREE = "tree"
        const val RESOLVE = "resolve"
        const val FILE_TYPE = "file"
        const val GGUF_SUFFIX = ".gguf"
        const val MMPROJ = "mmproj"
        const val AUTHORIZATION = "Authorization"
        const val LINK_HEADER = "Link"
        const val X_LINKED_ETAG = "X-Linked-Etag"
        const val ETAG = "ETag"
        const val NEXT_REL = "rel=\"next\""
        const val LICENSE_TAG_PREFIX = "license:"
        const val UNKNOWN_LICENSE = "unknown"
    }
}

@Serializable
private data class SearchItemDto(
    val id: String? = null,
    val modelId: String? = null,
    val author: String? = null,
    @SerialName("pipeline_tag") val pipelineTag: String? = null,
    val downloads: Long? = null,
    val likes: Long? = null,
    val lastModified: String? = null,
    val tags: List<String> = emptyList(),
    val gated: JsonElement? = null,
)

@Serializable
private data class TreeEntryDto(
    /** `file` or `directory`. */
    val type: String? = null,
    val path: String? = null,
    val size: Long? = null,
    val lfs: LfsDto? = null,
)

@Serializable
private data class LfsDto(
    /** The SHA-256 as named by the tree endpoint. */
    val oid: String? = null,
    /** The same value as named by the model endpoint. */
    val sha256: String? = null,
    val size: Long? = null,
)

@Serializable
private data class ModelInfoDto(
    val gated: JsonElement? = null,
    val cardData: CardDataDto? = null,
    /** Total bytes the repository occupies; the search listing does not expose it. */
    @SerialName("usedStorage") val usedStorage: Long? = null,
)

@Serializable
private data class CardDataDto(
    val license: JsonElement? = null,
    @SerialName("license_link") val licenseLink: String? = null,
)
