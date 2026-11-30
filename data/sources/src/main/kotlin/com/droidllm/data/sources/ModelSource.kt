package com.droidllm.data.sources

import com.droidllm.core.model.License
import com.droidllm.core.model.RepoId
import java.io.IOException
import java.time.Instant

/**
 * A browsable, downloadable remote catalogue of GGUF models (`docs/03-sources-and-store.md` §1).
 *
 * Implemented by [HuggingFaceSource] and [ModelScopeSource]. Local imports are deliberately
 * **not** a `ModelSource` — there is nothing to search or download — and use [LocalFileSource]
 * instead.
 *
 * Every source feeds the same validated local store, so once a model is imported callers must not
 * branch on where it came from. Blocking I/O is confined to the implementation; the functions are
 * `suspend` and jump to a background dispatcher.
 */
interface ModelSource {

    /**
     * Searches the catalogue.
     *
     * @param query free-text query, interpreted by the source.
     * @param page opaque continuation token from a previous [ResultPage.nextPage], or `null` for the
     *   first page. Sources treat it as opaque: it is a source-specific cursor, not a page number.
     */
    suspend fun search(query: String, page: String? = null): ResultPage<RemoteModel>

    /**
     * Lists a repository's `.gguf` files, **including sibling `mmproj` files** so the UI can offer
     * vision pairing (`docs/03-sources-and-store.md` §6).
     */
    suspend fun listFiles(repo: RepoId, revision: String = "main"): List<RemoteFile>

    /**
     * The URL a file is downloaded from. The downloader adds auth and `Range` headers itself, which
     * is why this is a plain URL rather than a request.
     */
    fun downloadUrl(repo: RepoId, file: RemoteFile, revision: String = "main"): String

    /**
     * Headers the downloader must attach for this source to serve the file — e.g.
     * `Authorization: Bearer …` for a gated Hugging Face repo, which answers 401/403 without it.
     * [FileDownloader] merges them in; `Range`/`If-Range` remain its own business. Empty for sources
     * that serve open files.
     */
    fun downloadHeaders(): Map<String, String> = emptyMap()

    /**
     * The file's expected SHA-256, or `null` when the source does not expose one. The downloader
     * computes the hash while streaming and compares it before committing; a `null` here means that
     * single check has to be skipped (`docs/03-sources-and-store.md` §5).
     */
    suspend fun resolveSha256(repo: RepoId, file: RemoteFile): String?

    /**
     * The repository's licence, or `null` when it declares none. [License.requiresAcceptance] reports
     * whether the download is gated and the licence must be accepted first (§8).
     */
    suspend fun license(repo: RepoId): License?

    /**
     * The repository's total size, for a source whose search response cannot carry one
     * ([RemoteModel.sizeBytes]). Hugging Face's `/api/models` listing omits `usedStorage`, so this
     * costs one request per repository; ModelScope reports `StorageSize` in the search itself and
     * leaves this `null`. Callers treat it as best-effort and fill sizes in afterwards, so an
     * implementation must **not** fail on a source that simply has nothing to report.
     */
    suspend fun sizeHint(repo: RepoId): Long? = null
}

/**
 * One page of a paged listing.
 *
 * @param items the page's entries, in the order the source returned them.
 * @param nextPage opaque continuation token to pass back as `page`; `null` on the last page.
 */
data class ResultPage<T>(val items: List<T>, val nextPage: String? = null) {
    val hasMore: Boolean get() = nextPage != null
}

/** A model as it appears in remote search results — not yet downloaded or validated. */
data class RemoteModel(
    val repoId: RepoId,
    /** The repository owner as the source reports it; usually equal to [RepoId.owner]. */
    val author: String? = null,
    /** The source's task label (e.g. `text-generation`); for display only. */
    val pipelineTag: String? = null,
    val downloads: Long? = null,
    val likes: Long? = null,
    val lastModified: Instant? = null,
    /** Raw source tags; `license:*` entries are also surfaced through [license]. */
    val tags: List<String> = emptyList(),
    /** Best-effort licence from the search result; [ModelSource.license] is authoritative. */
    val license: License? = null,
    /** `true` for gated repositories: the licence must be accepted before downloading. */
    val gated: Boolean = false,
    /**
     * The repository's **total** size in bytes, or `null` while unknown. This is not the size of the
     * file that would end up on disk — a repository usually holds several quantisations — so the UI
     * labels it as a total. ModelScope reports it in the search itself; Hugging Face does not, and
     * needs the extra request [ModelSource.sizeHint] makes.
     */
    val sizeBytes: Long? = null,
)

/**
 * One file inside a remote repository (`docs/03-sources-and-store.md` §1).
 *
 * [isProjectorCandidate] is a **name** heuristic. The authoritative check needs
 * `clip.projector_type`, which is only known after the header has been parsed — that is,
 * `listFiles` can only shortlist candidates (`docs/03-sources-and-store.md` §6.2).
 */
data class RemoteFile(
    /** Path relative to the repository root, e.g. `subdir/model-Q4_K_M.gguf`. */
    val path: String,
    val sizeBytes: Long,
    /** SHA-256 when the source exposes one (LFS objects do); `null` otherwise. */
    val sha256: String?,
    val isGguf: Boolean,
    val isProjectorCandidate: Boolean,
)

/**
 * A non-2xx response from a remote source.
 *
 * Sources raise this rather than a bare [IOException] so the UI can tell "gated / needs a token"
 * ([statusCode] 401/403) from a transient network failure (`docs/06-ux-flows.md` §2).
 */
class SourceHttpException(
    val statusCode: Int,
    val url: String,
    message: String = "HTTP $statusCode for $url",
) : IOException(message)
