package com.droidllm.feature.library

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.droidllm.core.model.AppSettings
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.DownloadStatus
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.License
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelFile
import com.droidllm.core.model.ModelRecommender
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.ModelSuggestion
import com.droidllm.core.model.SourceType
import com.droidllm.core.model.StarterModel
import com.droidllm.core.model.meaningfulModelName
import com.droidllm.data.sources.DownloadRequest
import com.droidllm.data.sources.DownloadService
import com.droidllm.data.sources.FileDownloader
import com.droidllm.data.sources.LocalFileKind
import com.droidllm.data.sources.LocalFileSource
import com.droidllm.data.sources.ModelSource
import com.droidllm.data.sources.RemoteFile
import com.droidllm.data.sources.RemoteModel
import com.droidllm.data.sources.SourceHttpException
import com.droidllm.data.store.AppSettingsRepository
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.StorageMaintenance
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class RepositoryFilter(val label: String) {
    ALL("All"),
    INSTALLED("Installed"),
    VISION("Vision"),
    CODER("Coder"),
    SMALL("Small"),
}

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long?,
    val status: DownloadStatus,
)

data class StorageUsage(
    val modelsBytes: Long = 0L,
    val databaseBytes: Long = 0L,
    val cacheBytes: Long = 0L,
) {
    val totalBytes: Long get() = modelsBytes + databaseBytes + cacheBytes
}

data class LibraryUiState(
    val models: List<LocalModel> = emptyList(),
    /**
     * The device facts the "fits" checks are made against, or `null` until the profile has been read
     * (`docs/08-improvement-plan.md` §2 A4). Nullable so the first frame shows no badge rather than a
     * wrong one.
     */
    val device: DeviceProfile? = null,
    /** The curated starter list judged against [device], best first (`docs/08-improvement-plan.md` §2 A4). */
    val suggestions: List<ModelSuggestion> = emptyList(),
    val query: String = "gguf",
    val sourceType: SourceType = SourceType.HUGGING_FACE,
    val filter: RepositoryFilter = RepositoryFilter.ALL,
    val remoteModels: List<RemoteModel> = emptyList(),
    val nextPage: String? = null,
    val searching: Boolean = false,
    val loadingMore: Boolean = false,
    val loadingFiles: Boolean = false,
    val selectedRemoteModel: RemoteModel? = null,
    val remoteFiles: List<RemoteFile> = emptyList(),
    /** The saved Hugging Face token, or `null`; gated downloads need one (`SettingsScreen`). */
    val hfToken: String? = null,
    val downloads: Map<Long, DownloadProgress> = emptyMap(),
    val importing: Boolean = false,
    val maintenanceBusy: Boolean = false,
    val storageUsage: StorageUsage = StorageUsage(),
    val error: String? = null,
    val notice: String? = null,
)

/**
 * Drives the Model Repository and Storage Manager. Model files are only counted or deleted when
 * they are inside app-owned directories; SAF imports remain in their original user-selected location.
 */
class LibraryViewModel(
    context: Context,
    private val resolver: ContentResolver,
    private val repository: LocalModelRepository,
    private val localFiles: LocalFileSource,
    private val sources: Map<SourceType, ModelSource>,
    private val downloader: FileDownloader,
    private val appSettings: AppSettingsRepository,
    private val modelDirectory: File,
    private val projectorDirectory: File,
    private val storageMaintenance: StorageMaintenance,
    /** Reads the current device profile; called once at construction for the starter recommendations. */
    private val device: () -> DeviceProfile,
) : ViewModel() {

    private val appContext = context.applicationContext
    private val databaseFile = appContext.getDatabasePath("droidllm.db")
    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private var searchJob: Job? = null
    private var sizeJob: Job? = null
    private val downloadJobs = mutableMapOf<Long, Job>()

    init {
        // Judged once against the device the app is running on; the starter list itself is static.
        val profile = device()
        _state.update { it.copy(device = profile, suggestions = ModelRecommender.suggest(profile)) }
        viewModelScope.launch {
            repository.observeAll().collect { models ->
                _state.update { it.copy(models = models) }
                refreshStorage()
            }
        }
        viewModelScope.launch {
            appSettings.observe().collect { settings ->
                _state.update { it.copy(hfToken = settings.hfToken?.takeIf(String::isNotBlank)) }
            }
        }
        searchJob = viewModelScope.launch { searchPage(query = _state.value.query) }
        reconcileActiveDownloads()
        // Heal names written by earlier builds that copied a placeholder `general.name` verbatim.
        viewModelScope.launch { repository.repairDisplayNames() }
    }

    /**
     * Stores (or clears, when [token] is blank) the Hugging Face token used for gated repositories.
     * The source reads it lazily, so the next search or download picks it up without a restart.
     */
    fun saveHfToken(token: String?) {
        viewModelScope.launch {
            val value = token?.trim()?.takeIf(String::isNotEmpty)
            try {
                appSettings.save(AppSettings(hfToken = value))
                _state.update {
                    it.copy(
                        error = null,
                        notice = if (value == null) {
                            "Hugging Face token removed."
                        } else {
                            "Hugging Face token saved."
                        },
                    )
                }
            } catch (failure: Exception) {
                _state.update { it.copy(error = "Couldn't save the token: ${failure.message.orEmpty()}") }
            }
        }
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query, error = null) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(400)
            searchPage(query = query)
        }
    }

    fun setSource(sourceType: SourceType) {
        if (sourceType == SourceType.LOCAL || sourceType == _state.value.sourceType) return
        _state.update {
            it.copy(sourceType = sourceType, remoteModels = emptyList(), nextPage = null, error = null)
        }
        searchJob?.cancel()
        searchJob = viewModelScope.launch { searchPage(query = _state.value.query) }
    }

    fun setFilter(filter: RepositoryFilter) = _state.update { it.copy(filter = filter) }

    fun loadMore() {
        val next = _state.value.nextPage ?: return
        if (_state.value.loadingMore) return
        viewModelScope.launch { searchPage(query = _state.value.query, page = next, append = true) }
    }

    private suspend fun searchPage(query: String, page: String? = null, append: Boolean = false) {
        val source = sources[_state.value.sourceType] ?: return
        _state.update {
            it.copy(
                searching = !append,
                loadingMore = append,
                error = null,
            )
        }
        try {
            val result = source.search(query.trim(), page)
            _state.update {
                it.copy(
                    remoteModels = if (append) it.remoteModels + result.items else result.items,
                    nextPage = result.nextPage,
                    searching = false,
                    loadingMore = false,
                )
            }
            fillSizes(source, result.items)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            _state.update {
                it.copy(
                    searching = false,
                    loadingMore = false,
                    error = "Couldn't search ${sourceLabel(it.sourceType)}. ${sourceFailureReason(failure)}",
                )
            }
        }
    }

    /**
     * Fills in the repository sizes a search cannot carry ([ModelSource.sizeHint]) without holding up
     * the list: the rows appear at once and each size arrives a moment later. Hugging Face needs one
     * request per repository, so the lookups run four at a time; ModelScope already reports its size
     * in the search itself and never reaches here. A lookup that fails is dropped silently — a
     * missing size is a cosmetic gap, not something worth an error banner.
     */
    private fun fillSizes(source: ModelSource, entries: List<RemoteModel>) {
        val pending = entries.filter { it.sizeBytes == null }
        if (pending.isEmpty()) return
        sizeJob?.cancel()
        sizeJob = viewModelScope.launch {
            val permits = Semaphore(permits = 4)
            coroutineScope {
                pending.forEach { model ->
                    launch {
                        val size = try {
                            permits.withPermit { source.sizeHint(model.repoId) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        } ?: return@launch
                        _state.update { state ->
                            state.copy(
                                remoteModels = state.remoteModels.map {
                                    if (it.repoId == model.repoId) it.copy(sizeBytes = size) else it
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Opens a starter model's repository so its files can be browsed and downloaded
     * (`docs/08-improvement-plan.md` §2 A4). The starter list is Hugging Face only, so the source is
     * switched first when the user happens to be browsing ModelScope; otherwise `openRemoteModel`
     * would look the repo up in the wrong catalogue.
     */
    fun openStarter(model: StarterModel) {
        if (_state.value.sourceType != model.sourceType) setSource(model.sourceType)
        openRemoteModel(RemoteModel(repoId = model.repoId))
    }

    fun openRemoteModel(model: RemoteModel) {
        viewModelScope.launch {
            val source = sources[_state.value.sourceType] ?: return@launch
            _state.update {
                it.copy(
                    selectedRemoteModel = model,
                    remoteFiles = emptyList(),
                    loadingFiles = true,
                    error = null,
                )
            }
            try {
                val files = source.listFiles(model.repoId)
                    .filter(RemoteFile::isGguf)
                    .sortedWith(compareBy(RemoteFile::isProjectorCandidate, RemoteFile::path))
                _state.update { it.copy(remoteFiles = files, loadingFiles = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update {
                    it.copy(
                        loadingFiles = false,
                        error = "Couldn't list model files. ${sourceFailureReason(failure)}",
                    )
                }
            }
        }
    }

    fun closeRemoteModel() = _state.update {
        it.copy(selectedRemoteModel = null, remoteFiles = emptyList(), error = null)
    }

    /** Downloads one file. [downloadWithProjector] fetches its matching `mmproj` in the same action. */
    fun download(file: RemoteFile) = startDownloads(file, projector = null)

    /**
     * Downloads a vision language model together with the projector it pairs with
     * (`docs/08-improvement-plan.md` §3.2). Both files are fetched as one action; the existing
     * [LocalModelRepository.attachUnpairedProjectors] links them once both have finished, whichever
     * order they complete in.
     */
    fun downloadWithProjector(model: RemoteFile, projector: RemoteFile) =
        startDownloads(model, projector)

    private fun startDownloads(file: RemoteFile, projector: RemoteFile?) {
        val remote = _state.value.selectedRemoteModel ?: return
        val sourceType = _state.value.sourceType
        viewModelScope.launch {
            val source = sources[sourceType] ?: return@launch
            try {
                // A gated repo can only be fetched with a token; without one the Hub answers 401/403,
                // so the start is refused up front with the fix rather than a raw status code
                // (`docs/06-ux-flows.md` §2).
                val token = _state.value.hfToken
                if (remote.gated && token == null) {
                    error("Add your Hugging Face token in Settings to download this gated model.")
                }
                val license = source.license(remote.repoId)
                if (license?.requiresAcceptance == true && token == null) {
                    error("This model needs an accepted licence and a Hugging Face token. Add your token in Settings.")
                }

                watchDownload(startDownload(source, remote, file, license))

                var projectorStarted = false
                if (projector != null) {
                    try {
                        watchDownload(
                            startDownload(source, remote, projector, license, FileRole.PROJECTOR),
                        )
                        projectorStarted = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        // The model is already on its way, so report the projector's failure rather
                        // than discarding the download that did start.
                        _state.update {
                            it.copy(
                                error = "The model is downloading, but its projector couldn't " +
                                    "start: ${failure.message ?: "unknown error"}.",
                            )
                        }
                    }
                }

                _state.update {
                    it.copy(
                        selectedRemoteModel = null,
                        remoteFiles = emptyList(),
                        notice = if (projectorStarted) {
                            "Download started for ${remote.repoId.name} and its projector."
                        } else {
                            "Download started for ${remote.repoId.name}."
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(error = failure.message ?: "Couldn't start this download.") }
            }
        }
    }

    /**
     * Creates [file]'s model row and asks the download service to fetch it, returning the new model
     * id. A failure after the row is written is recorded on it, so no row is left stuck downloading.
     */
    private suspend fun startDownload(
        source: ModelSource,
        remote: RemoteModel,
        file: RemoteFile,
        license: License?,
        role: FileRole = FileRole.MAIN,
    ): Long {
        val target = targetFile(remote, file)
        target.parentFile?.mkdirs()
        val initialFile = ModelFile(
            role = role,
            fileName = file.path,
            localPath = target.absolutePath,
            sizeBytes = file.sizeBytes,
            sha256 = file.sha256,
        )
        val modelId = repository.add(
            LocalModel(
                displayName = remote.repoId.name,
                sourceType = _state.value.sourceType,
                repoId = remote.repoId,
                revision = "main",
                sizeBytes = file.sizeBytes,
                license = license,
                state = ModelState.DOWNLOADING,
                files = listOf(initialFile),
            ),
        )
        try {
            val storedFile = repository.findById(modelId)?.files?.singleOrNull()
                ?: error("The model record could not be created.")
            val expectedHash = source.resolveSha256(remote.repoId, file)
            DownloadService.downloader = downloader
            DownloadService.start(
                appContext,
                DownloadRequest(
                    modelId = modelId,
                    fileId = storedFile.id,
                    url = source.downloadUrl(remote.repoId, file),
                    target = target,
                    expectedSha256 = expectedHash,
                    expectedSizeBytes = file.sizeBytes.takeIf { it > 0L },
                    headers = source.downloadHeaders(),
                ),
            )
        } catch (failure: Exception) {
            runCatching {
                repository.updateState(
                    modelId,
                    ModelState.ERROR,
                    failure.message ?: "Download could not be started.",
                )
            }
            throw failure
        }
        return modelId
    }

    private fun watchDownload(modelId: Long) {
        downloadJobs.remove(modelId)?.cancel()
        downloadJobs[modelId] = viewModelScope.launch {
            while (isActive) {
                val job = repository.downloadJobsFor(modelId).maxByOrNull { it.id }
                if (job != null) {
                    _state.update { current ->
                        current.copy(
                            downloads = current.downloads + (
                                modelId to DownloadProgress(
                                    downloadedBytes = job.bytesDownloaded,
                                    totalBytes = job.totalBytes,
                                    status = job.status,
                                )
                                ),
                        )
                    }
                    when (job.status) {
                        DownloadStatus.COMPLETED -> {
                            finishDownload(modelId)
                            downloadJobs.remove(modelId)
                            return@launch
                        }
                        DownloadStatus.FAILED -> {
                            val reason = downloadFailureReason(job.error)
                            repository.updateState(modelId, ModelState.ERROR, reason)
                            _state.update {
                                it.copy(downloads = it.downloads - modelId, error = "Download failed: $reason")
                            }
                            downloadJobs.remove(modelId)
                            return@launch
                        }
                        DownloadStatus.PAUSED, DownloadStatus.CANCELED -> {
                            repository.updateState(modelId, ModelState.ERROR, "Download paused. Remove it and retry.")
                            _state.update { it.copy(downloads = it.downloads - modelId) }
                            downloadJobs.remove(modelId)
                            return@launch
                        }
                        DownloadStatus.PENDING, DownloadStatus.RUNNING -> Unit
                    }
                }
                delay(900)
            }
        }
    }

    private suspend fun finishDownload(modelId: Long) {
        val model = repository.findById(modelId) ?: return
        val storedFile = model.files.singleOrNull() ?: return
        try {
            val inspection = localFiles.inspect(Uri.parse(storedFile.localPath))
            val role = when (inspection.kind) {
                LocalFileKind.PROJECTOR -> FileRole.PROJECTOR
                LocalFileKind.SPLIT_PART -> FileRole.SPLIT_PART
                LocalFileKind.LANGUAGE_MODEL -> FileRole.MAIN
            }
            val file = storedFile.copy(
                role = role,
                orderIndex = inspection.partIndex,
                fileName = inspection.fileName,
                sizeBytes = inspection.sizeBytes,
                quantization = inspection.info.quantization,
            )
            repository.updateFile(file)
            repository.update(
                model.copy(
                    displayName = meaningfulModelName(inspection.info.name) ?: model.displayName,
                    architecture = inspection.info.architecture,
                    contextLength = inspection.info.contextLength,
                    chatTemplate = inspection.info.chatTemplate,
                    prismFormats = inspection.info.quantization.prismFormats,
                    projectorType = inspection.info.projector?.projectorType,
                    state = ModelState.IMPORTED,
                    error = null,
                    files = model.files.map { if (it.id == file.id) file else it },
                ),
            )
            if (role == FileRole.PROJECTOR) {
                repository.updateState(modelId, ModelState.READY)
                repository.attachUnpairedProjectors()
            } else if (repository.markReadyIfComplete(modelId, inspection.partCount)) {
                // The LM just became READY; if its projector download landed first, pairing can now
                // complete (`docs/03-sources-and-store.md` §6 step 3).
                repository.attachUnpairedProjectors()
            }
            _state.update {
                it.copy(
                    downloads = it.downloads - modelId,
                    notice = "Downloaded and checked ${model.displayName}.",
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            repository.updateState(modelId, ModelState.ERROR, "Downloaded file couldn't be checked: ${failure.message}")
            _state.update {
                it.copy(downloads = it.downloads - modelId, error = "Downloaded file couldn't be checked.")
            }
        }
        refreshStorage()
    }

    private fun reconcileActiveDownloads() {
        viewModelScope.launch {
            repository.observeAll().collect { models ->
                models.filter { it.state == ModelState.DOWNLOADING }.forEach { model ->
                    if (model.id !in downloadJobs) watchDownload(model.id)
                }
            }
        }
    }

    fun importModels(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(importing = true, error = null, notice = null) }
            uris.forEach { uri ->
                runCatching {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            try {
                val ids = localFiles.importAll(uris)
                _state.update {
                    it.copy(importing = false, notice = "Imported ${ids.size} model file${if (ids.size == 1) "" else "s"}.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(importing = false, error = "Import failed: ${failure.message.orEmpty()}") }
            }
            refreshStorage()
        }
    }

    fun removeModel(id: Long) {
        viewModelScope.launch {
            try {
                if (localFiles.remove(id)) {
                    _state.update { it.copy(notice = "Model removed from the library.") }
                }
            } catch (failure: Exception) {
                _state.update { it.copy(error = failure.message ?: "Couldn't remove this model.") }
            }
            refreshStorage()
        }
    }

    fun vacuumDatabase() {
        viewModelScope.launch {
            _state.update { it.copy(maintenanceBusy = true, error = null, notice = null) }
            try {
                storageMaintenance.vacuum()
                _state.update { it.copy(maintenanceBusy = false, notice = "Database optimized.") }
            } catch (failure: Exception) {
                _state.update {
                    it.copy(maintenanceBusy = false, error = "Couldn't optimize the database: ${failure.message.orEmpty()}")
                }
            }
            refreshStorage()
        }
    }

    fun refreshStorage() {
        viewModelScope.launch {
            val usage = withContext(Dispatchers.IO) {
                StorageUsage(
                    modelsBytes = directoryBytes(modelDirectory) + directoryBytes(projectorDirectory),
                    databaseBytes = listOf(
                        databaseFile,
                        File(databaseFile.path + "-wal"),
                        File(databaseFile.path + "-shm"),
                    ).sumOf { if (it.isFile) it.length() else 0L },
                    cacheBytes = directoryBytes(appContext.cacheDir),
                )
            }
            _state.update { it.copy(storageUsage = usage) }
        }
    }

    fun dismissMessage() = _state.update { it.copy(error = null, notice = null) }

    private fun targetFile(model: RemoteModel, file: RemoteFile): File {
        val relativeRepo = "${safeSegment(model.repoId.owner)}/${safeSegment(model.repoId.name)}"
        val relativeFile = file.path.split('/').joinToString(File.separator) { safeSegment(it) }
        val root = modelDirectory.canonicalFile
        val target = File(root, "$relativeRepo${File.separator}$relativeFile").canonicalFile
        require(target.path.startsWith(root.path + File.separator, ignoreCase = true)) {
            "The download path is invalid."
        }
        return target
    }

    private fun safeSegment(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.')
            .ifBlank { "model" }

    private fun directoryBytes(directory: File): Long =
        if (!directory.exists()) 0L
        else directory.walkTopDown().filter(File::isFile).sumOf(File::length)

    private fun sourceLabel(type: SourceType): String =
        if (type == SourceType.HUGGING_FACE) "Hugging Face" else "ModelScope"

    /**
     * Turns a transfer failure into something actionable. A gated repo refuses with 401/403 when the
     * token is missing, invalid, or its licence has not been accepted on the Hub, and the raw status
     * code would not say which (`docs/06-ux-flows.md` §5).
     */
    private fun downloadFailureReason(raw: String?): String {
        val message = raw?.trim().orEmpty()
        return when {
            message.contains("401") || message.contains("403") ->
                "the source refused the download. If this model is gated, add a valid Hugging Face " +
                    "token in Settings and accept its licence on huggingface.co."
            message.isNotEmpty() -> message
            else -> "please try again."
        }
    }

    /**
     * Turns a browsing failure into something a user can act on, for the same reason as
     * [downloadFailureReason]: the raw text is machine-facing. A decoding fault reads as "Unexpected
     * JSON token at offset 49164 … Expected start of the array '['", and a status code says nothing
     * on its own (`docs/06-ux-flows.md` §5). Anything unrecognised still gets a plain sentence
     * rather than the exception's own message.
     */
    private fun sourceFailureReason(failure: Exception): String = when (failure) {
        is SourceHttpException -> when (failure.statusCode) {
            401, 403 ->
                "the source refused the request. If this model is gated, add a valid Hugging Face " +
                    "token in Settings."
            else -> "the source is not answering right now. Try again in a moment."
        }
        is IOException -> "check your connection and try again."
        else -> "the source sent a response that could not be read. Try again."
    }

    class Factory(
        private val context: Context,
        private val resolver: ContentResolver,
        private val repository: LocalModelRepository,
        private val localFiles: LocalFileSource,
        private val sources: Map<SourceType, ModelSource>,
        private val downloader: FileDownloader,
        private val appSettings: AppSettingsRepository,
        private val modelDirectory: File,
        private val projectorDirectory: File,
        private val storageMaintenance: StorageMaintenance,
        private val device: () -> DeviceProfile,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            LibraryViewModel(
                context,
                resolver,
                repository,
                localFiles,
                sources,
                downloader,
                appSettings,
                modelDirectory,
                projectorDirectory,
                storageMaintenance,
                device,
            ) as T
    }
}
