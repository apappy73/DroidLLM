package com.droidllm.feature.library

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.DownloadStatus
import com.droidllm.core.model.FileRole
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelRecommender
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.ModelSuggestion
import com.droidllm.core.model.ProjectorPairing
import com.droidllm.core.model.SourceType
import com.droidllm.core.model.StarterModel
import com.droidllm.data.sources.RemoteFile
import com.droidllm.data.sources.RemoteModel
import com.droidllm.data.sources.ModelSource
import com.droidllm.data.sources.selectRemoteProjector
import com.droidllm.data.store.AppSettingsRepository
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.StorageMaintenance
import com.droidllm.data.sources.FileDownloader
import com.droidllm.data.sources.LocalFileSource
import java.io.File
import java.util.Locale

/** Shared by the repository, storage and settings screens so they read as one surface. */
internal val ScreenBackground = Color(0xFF0B0D10)
internal val PanelBackground = Color(0xFF14191F)
internal val PanelRaised = Color(0xFF1C232C)
internal val PanelStroke = Color(0xFF27313D)
internal val PrimaryText = Color(0xFFEAF0F8)
internal val MutedText = Color(0xFF8794A6)
internal val AccentBlue = Color(0xFF7C9CFF)
internal val AccentMint = Color(0xFF6EE7B7)
internal val AccentAmber = Color(0xFFFFB86B)
internal val ErrorRed = Color(0xFFFF8D8D)

@Composable
fun rememberLibraryViewModel(
    repository: LocalModelRepository,
    localFiles: LocalFileSource,
    sources: Map<SourceType, ModelSource>,
    downloader: FileDownloader,
    appSettings: AppSettingsRepository,
    modelDirectory: File,
    projectorDirectory: File,
    storageMaintenance: StorageMaintenance,
    device: () -> DeviceProfile,
): LibraryViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel(
        factory = LibraryViewModel.Factory(
            context = context,
            resolver = context.contentResolver,
            repository = repository,
            localFiles = localFiles,
            sources = sources,
            downloader = downloader,
            appSettings = appSettings,
            modelDirectory = modelDirectory,
            projectorDirectory = projectorDirectory,
            storageMaintenance = storageMaintenance,
            device = device,
        ),
    )
}

@Composable
fun ModelRepositoryRoute(
    viewModel: LibraryViewModel,
    loadedModelId: Long?,
    onBack: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenSettings: () -> Unit,
    onLoadModel: (Long) -> Unit,
    onBeforeRemove: (Long, () -> Unit) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(PersistableOpenMultipleDocuments()) { uris ->
        viewModel.importModels(uris)
    }
    ModelRepositoryScreen(
        state = state,
        loadedModelId = loadedModelId,
        onBack = onBack,
        onOpenStorage = onOpenStorage,
        onOpenSettings = onOpenSettings,
        onImport = { picker.launch(arrayOf("*/*")) },
        onQueryChange = viewModel::setQuery,
        onSourceChange = viewModel::setSource,
        onFilterChange = viewModel::setFilter,
        onLoadMore = viewModel::loadMore,
        onOpenModel = viewModel::openRemoteModel,
        onOpenStarter = viewModel::openStarter,
        onCloseModel = viewModel::closeRemoteModel,
        onDownload = viewModel::download,
        onDownloadWithProjector = viewModel::downloadWithProjector,
        onLoadModel = onLoadModel,
        onRemoveModel = { id -> onBeforeRemove(id) { viewModel.removeModel(id) } },
        onPauseDownload = viewModel::pauseDownload,
        onResumeDownload = viewModel::resumeDownload,
        onDismissMessage = viewModel::dismissMessage,
    )
}

@Composable
fun ModelRepositoryScreen(
    state: LibraryUiState,
    loadedModelId: Long?,
    onBack: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenSettings: () -> Unit,
    onImport: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSourceChange: (SourceType) -> Unit,
    onFilterChange: (RepositoryFilter) -> Unit,
    onLoadMore: () -> Unit,
    onOpenModel: (RemoteModel) -> Unit,
    onOpenStarter: (StarterModel) -> Unit,
    onCloseModel: () -> Unit,
    onDownload: (RemoteFile) -> Unit,
    onDownloadWithProjector: (RemoteFile, RemoteFile) -> Unit,
    onLoadModel: (Long) -> Unit,
    onRemoveModel: (Long) -> Unit,
    /** Stops a running transfer, leaving it resumable (`docs/08-improvement-plan.md` §3.3 B9). */
    onPauseDownload: (Long) -> Unit,
    /** Restarts a paused transfer from its partial file. */
    onResumeDownload: (Long) -> Unit,
    onDismissMessage: () -> Unit,
) {
    var sourceMenu by remember { mutableStateOf(false) }
    var modelToRemove by remember { mutableStateOf<LocalModel?>(null) }
    // These scans run over the whole library and the current remote page. Keyed `remember` keeps them
    // off the recomposition path — otherwise every unrelated state change (a keystroke, a download
    // tick) re-filters every model.
    val installed = remember(state.models, state.query, state.filter) {
        state.models.filter { matchesLocalModel(it, state.query, state.filter) }
    }
    // A repo that already has an installed model stays listed: it usually holds more quantisations,
    // or the projector for an LM already downloaded (`docs/06-ux-flows.md` §4). The row is tagged
    // INSTALLED so it still reads as "yours".
    val installedRepoIds = remember(state.models) {
        state.models.mapNotNullTo(mutableSetOf()) { it.repoId?.toString() }
    }
    val available = remember(state.remoteModels, state.filter) {
        if (state.filter == RepositoryFilter.INSTALLED) {
            emptyList()
        } else {
            state.remoteModels.filter { matchesRemoteModel(it, state.filter) }
        }
    }
    val selectedRemote = state.selectedRemoteModel
    // Files already fetched from this repo, by base name. The dialog marks them so reopening an
    // installed repo to grab a projector can't quietly re-pull a multi-GB quant; a failed download
    // is left out so its retry still works.
    val installedFileNames = remember(state.models, selectedRemote?.repoId) {
        state.models
            .filter { it.repoId == selectedRemote?.repoId && it.state != ModelState.ERROR }
            .flatMap { it.files }
            .mapTo(mutableSetOf()) { it.fileName.substringAfterLast('/') }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBackground)
            // The chat screen gets this from `Scaffold`; the theme draws edge-to-edge (targetSdk 35),
            // so without it the top bar sits under the status bar and the last row under the
            // navigation bar. Applied after `background` so the panel still bleeds behind both.
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        RepositoryTopBar(
            onBack = onBack,
            onImport = onImport,
            onOpenStorage = onOpenStorage,
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SearchBox(
                query = state.query,
                sourceType = state.sourceType,
                sourceMenuExpanded = sourceMenu,
                onQueryChange = onQueryChange,
                onSourceButton = { sourceMenu = true },
                onSourceDismiss = { sourceMenu = false },
                onSourceChange = {
                    sourceMenu = false
                    onSourceChange(it)
                },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RepositoryFilter.entries.forEach { filter ->
                    FilterChip(
                        text = filter.label,
                        selected = filter == state.filter,
                        onClick = { onFilterChange(filter) },
                    )
                }
            }

            state.error?.let { MessageBanner(it, isError = true, onDismissMessage) }
            state.notice?.let { MessageBanner(it, isError = false, onDismissMessage) }
            if (state.importing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AccentBlue)
                    Text("Checking selected GGUF files…", color = MutedText, fontSize = 12.sp)
                }
            }

            SectionLabel("Installed", installed.size)
            if (installed.isEmpty()) {
                EmptyCard(
                    title = if (state.models.isEmpty()) "Your library is empty" else "No installed models match",
                    detail = if (state.models.isEmpty()) {
                        "Search above or import a GGUF file with +."
                    } else {
                        "Try another filter or search."
                    },
                )
            } else {
                ModelCard(
                    models = installed,
                    loadedModelId = loadedModelId,
                    downloads = state.downloads,
                    onLoadModel = onLoadModel,
                    onRemoveModel = { modelToRemove = it },
                    onPauseDownload = onPauseDownload,
                    onResumeDownload = onResumeDownload,
                )
            }

            // A brand-new user gets a short, hand-picked shelf rather than a blank page, and only the
            // entries this device can actually run appear (`docs/08-improvement-plan.md` §2 A4).
            val recommended = state.suggestions.filter { it.fits }
            if (state.models.isEmpty() && recommended.isNotEmpty()) {
                SectionLabel("Recommended for your device", recommended.size)
                StarterModelCard(suggestions = recommended, onOpen = onOpenStarter)
            }

            if (state.filter != RepositoryFilter.INSTALLED) {
                SectionLabel("Available", available.size.takeIf { !state.searching })
                when {
                    state.searching -> LoadingCard("Searching ${sourceName(state.sourceType)}…")
                    available.isEmpty() -> EmptyCard(
                        title = if (state.query.isBlank()) "Search for a model" else "No matching models",
                        detail = if (state.query.isBlank()) {
                            "Enter a model name or repository ID."
                        } else {
                            "Try a shorter name, or switch sources."
                        },
                    )
                    else -> RemoteModelCard(
                        models = available,
                        installedRepoIds = installedRepoIds,
                        onOpen = onOpenModel,
                    )
                }
                if (state.nextPage != null) {
                    TextButton(
                        onClick = onLoadMore,
                        enabled = !state.loadingMore,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    ) {
                        if (state.loadingMore) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = AccentBlue,
                            )
                        } else {
                            Text("Load more", color = AccentBlue)
                        }
                    }
                }
            }
        }
    }

    if (selectedRemote != null) {
        RemoteFilesDialog(
            model = selectedRemote,
            files = state.remoteFiles,
            loading = state.loadingFiles,
            error = state.error,
            hasToken = !state.hfToken.isNullOrBlank(),
            device = state.device,
            onDownload = onDownload,
            onDownloadWithProjector = onDownloadWithProjector,
            installedFileNames = installedFileNames,
            onOpenSettings = onOpenSettings,
            onDismiss = onCloseModel,
        )
    }

    modelToRemove?.let { model ->
        RemoveModelDialog(
            model = model,
            onConfirm = {
                modelToRemove = null
                onRemoveModel(model.id)
            },
            onDismiss = { modelToRemove = null },
        )
    }
}

@Composable
private fun RepositoryTopBar(
    onBack: () -> Unit,
    onImport: () -> Unit,
    onOpenStorage: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onBack,
            modifier = Modifier
                .widthIn(min = 48.dp)
                .semantics { contentDescription = "Back" },
        ) {
            Text("‹", color = PrimaryText, fontSize = 27.sp, lineHeight = 28.sp)
        }
        Text(
            "Model Repository",
            modifier = Modifier.weight(1f),
            color = PrimaryText,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            maxLines = 1,
        )
        TextButton(onClick = onOpenStorage) {
            Text("Storage", color = MutedText, fontSize = 12.sp)
        }
        TextButton(
            onClick = onImport,
            modifier = Modifier
                .widthIn(min = 48.dp)
                .semantics { contentDescription = "Import model file" },
        ) {
            Text("+", color = PrimaryText, fontSize = 24.sp)
        }
    }
}

@Composable
private fun SearchBox(
    query: String,
    sourceType: SourceType,
    sourceMenuExpanded: Boolean,
    onQueryChange: (String) -> Unit,
    onSourceButton: () -> Unit,
    onSourceDismiss: () -> Unit,
    onSourceChange: (SourceType) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(14.dp))
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Search", color = MutedText, fontSize = 11.sp)
        Spacer(Modifier.width(10.dp))
        androidx.compose.foundation.text.BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall.copy(color = PrimaryText),
            decorationBox = { inner ->
                Box {
                    if (query.isEmpty()) {
                        Text(
                            "Models or owner/name…",
                            color = MutedText.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                        )
                    }
                    inner()
                }
            },
        )
        Box {
            TextButton(onClick = onSourceButton) {
                Text(if (sourceType == SourceType.HUGGING_FACE) "HF ▾" else "MS ▾", color = AccentBlue, fontSize = 11.sp)
            }
            DropdownMenu(expanded = sourceMenuExpanded, onDismissRequest = onSourceDismiss) {
                DropdownMenuItem(
                    text = { Text("Hugging Face") },
                    onClick = { onSourceChange(SourceType.HUGGING_FACE) },
                )
                DropdownMenuItem(
                    text = { Text("ModelScope") },
                    onClick = { onSourceChange(SourceType.MODEL_SCOPE) },
                )
            }
        }
    }
}

@Composable
private fun FilterChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (selected) AccentBlue.copy(alpha = 0.15f) else ScreenBackground)
                .border(1.dp, if (selected) AccentBlue.copy(alpha = 0.7f) else PanelStroke, CircleShape)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text,
                color = if (selected) PrimaryText else MutedText,
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

@Composable
internal fun SectionLabel(title: String, count: Int?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            title.uppercase(Locale.ROOT),
            color = MutedText,
            fontSize = 10.sp,
            letterSpacing = 1.5.sp,
            fontWeight = FontWeight.Bold,
        )
        if (count != null) Text(count.toString(), color = MutedText.copy(alpha = 0.65f), fontSize = 10.sp)
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun ModelCard(
    models: List<LocalModel>,
    loadedModelId: Long?,
    downloads: Map<Long, DownloadProgress>,
    onLoadModel: (Long) -> Unit,
    onRemoveModel: (LocalModel) -> Unit,
    onPauseDownload: (Long) -> Unit,
    onResumeDownload: (Long) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp)),
    ) {
        models.forEachIndexed { index, model ->
            if (index > 0) androidx.compose.material3.HorizontalDivider(color = PanelStroke.copy(alpha = 0.75f))
            ModelRow(
                model = model,
                loadedModelId = loadedModelId,
                download = downloads[model.id],
                onLoadModel = onLoadModel,
                onRemove = { onRemoveModel(model) },
                onPause = { onPauseDownload(model.id) },
                onResume = { onResumeDownload(model.id) },
            )
        }
    }
}

@Composable
private fun ModelRow(
    model: LocalModel,
    loadedModelId: Long?,
    download: DownloadProgress?,
    onLoadModel: (Long) -> Unit,
    onRemove: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
) {
    val isLoaded = model.id == loadedModelId
    val isProjector = model.projectorType != null
    val canLoad = model.state == ModelState.READY && !isProjector
    // A paused transfer keeps `ModelState.DOWNLOADING` (that is what makes it resumable), so the two
    // are told apart by the job row's status rather than the model's (`docs/08-improvement-plan.md` §3.3 B9).
    val paused = download?.status == DownloadStatus.PAUSED
    val transferring = model.state == ModelState.DOWNLOADING && !paused
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 13.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 4.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isLoaded) AccentMint else MutedText.copy(alpha = 0.48f)),
            )
            // The name owns the full row width and wraps, so a long repo/quant name reads in full
            // instead of being clipped by the action buttons (`docs/08-improvement-plan.md` §3).
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    model.displayName,
                    color = PrimaryText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(model.files.firstOrNull { it.role != FileRole.PROJECTOR }?.quantization
                            ?.dominantType?.name ?: if (isProjector) "Vision projector" else "GGUF")
                        append(" · ")
                        append(formatBytes(model.sizeBytes))
                        model.contextLength?.let { append(" · ctx ${formatTokenCount(it)}") }
                    },
                    color = MutedText,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (model.hasVision) TagBadge("VISION", AccentBlue)
                    if (model.prismFormats) TagBadge("PRISM", Color(0xFFB69CFF))
                    when (model.state) {
                        ModelState.DOWNLOADING -> TagBadge("DOWNLOADING", AccentAmber)
                        ModelState.ERROR -> TagBadge("NEEDS ATTENTION", ErrorRed)
                        ModelState.IMPORTED -> TagBadge("CHECKING FILES", AccentAmber)
                        ModelState.DISCOVERED, ModelState.DOWNLOADED -> TagBadge("NOT READY", MutedText)
                        ModelState.READY -> Unit
                    }
                }
                if (download != null) {
                    val total = download.totalBytes?.takeIf { it > 0L }
                    val fraction = total?.let { (download.downloadedBytes.toFloat() / it).coerceIn(0f, 1f) }
                    if (fraction != null) {
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(CircleShape),
                            color = AccentBlue,
                            trackColor = PanelRaised,
                        )
                    }
                    // Bytes, rate and time left under the bar, so a large transfer reads as progress
                    // rather than a stalled bar (`docs/08-improvement-plan.md` §3.3 B9).
                    downloadProgressText(download, total)?.let {
                        Text(it, color = MutedText, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        // Actions sit on their own line, right-aligned, so they never squeeze the name
        // (`docs/08-improvement-plan.md` §3).
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        ) {
            when {
                isLoaded -> SmallAction("Loaded", enabled = false)
                canLoad -> SmallAction("Load", primary = true) { onLoadModel(model.id) }
                transferring -> SmallAction("Pause") { onPause() }
                paused -> SmallAction("Resume", primary = true) { onResume() }
                else -> SmallAction(if (isProjector) "Paired" else "Details", enabled = false)
            }
            // Removing an installed model is here, next to Load, so a model can be freed from the
            // screen you pick it from; the same action lives in the Storage Manager.
            SmallAction("Remove", enabled = model.state != ModelState.DOWNLOADING) { onRemove() }
        }
    }
}

@Composable
private fun RemoteModelCard(
    models: List<RemoteModel>,
    installedRepoIds: Set<String>,
    onOpen: (RemoteModel) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp)),
    ) {
        models.forEachIndexed { index, model ->
            if (index > 0) androidx.compose.material3.HorizontalDivider(color = PanelStroke.copy(alpha = 0.75f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(MutedText.copy(alpha = 0.45f)),
                    )
                    // The repository name owns the full row width and wraps, so a long `owner/name`
                    // reads in full instead of being clipped by the Get button
                    // (`docs/08-improvement-plan.md` §3).
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            model.repoId.name,
                            color = PrimaryText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            model.repoId.toString(),
                            color = MutedText,
                            fontSize = 10.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (model.repoId.toString() in installedRepoIds) TagBadge("INSTALLED", AccentMint)
                            if (remoteIsVision(model)) TagBadge("VISION", AccentBlue)
                            if (remoteIsCoder(model)) TagBadge("CODER", Color(0xFF92B5CE))
                            model.license?.name?.takeIf(String::isNotBlank)?.let { TagBadge(it.uppercase(), MutedText) }
                            // The whole repository, not one file: a repo holds several quantisations, so
                            // the label reads "total" and only appears once the lookup has answered.
                            model.sizeBytes?.let {
                                Text("≈ ${formatBytes(it)} total", color = MutedText, fontSize = 10.sp, maxLines = 1)
                            }
                        }
                    }
                }
                // Get sits on its own line, right-aligned, so it never squeezes the name
                // (`docs/08-improvement-plan.md` §3).
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    SmallAction("↓ Get", primary = true) { onOpen(model) }
                }
            }
        }
    }
}

/**
 * The "Recommended for your device" shelf (`docs/08-improvement-plan.md` §2 A4): a handful of
 * hand-picked starter models this device can run, each with its quantisation and download size. Get
 * opens the model's repository so a file is picked and downloaded as usual. The name owns the full
 * width and the action sits on its own line, per §3.
 */
@Composable
private fun StarterModelCard(suggestions: List<ModelSuggestion>, onOpen: (StarterModel) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp)),
    ) {
        suggestions.forEachIndexed { index, suggestion ->
            if (index > 0) androidx.compose.material3.HorizontalDivider(color = PanelStroke.copy(alpha = 0.75f))
            val model = suggestion.model
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        model.displayName,
                        color = PrimaryText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        model.blurb,
                        color = MutedText,
                        fontSize = 10.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TagBadge(model.quantization, MutedText)
                        TagBadge("FITS", AccentMint)
                        if (model.vision) TagBadge("VISION", AccentBlue)
                        Text("≈ ${formatBytes(model.totalBytes)}", color = MutedText, fontSize = 10.sp, maxLines = 1)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    SmallAction("↓ Get", primary = true) { onOpen(model) }
                }
            }
        }
    }
}

@Composable
private fun RemoteFilesDialog(
    model: RemoteModel,
    files: List<RemoteFile>,
    loading: Boolean,
    error: String?,
    hasToken: Boolean,
    device: DeviceProfile?,
    onDownload: (RemoteFile) -> Unit,
    onDownloadWithProjector: (RemoteFile, RemoteFile) -> Unit,
    installedFileNames: Set<String>,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    // A gated repo hides its file list from an unauthenticated caller, so asking for a token is the
    // only useful next step (`docs/06-ux-flows.md` §2).
    val needsToken = model.gated && !hasToken
    // Set when an LM is tapped whose repo offers more than one mmproj: the nested picker asks which
    // one to download beside it (`docs/08-improvement-plan.md` §3.2).
    var projectorChoice by remember { mutableStateOf<ProjectorChoice?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelBackground,
        titleContentColor = PrimaryText,
        textContentColor = MutedText,
        title = { Text(model.repoId.toString(), fontSize = 16.sp) },
        text = {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                error?.let { Text(it, color = ErrorRed, fontSize = 11.sp) }
                if (needsToken) {
                    Text(
                        "This repository is gated, so it needs your Hugging Face token before its " +
                            "files can be listed or downloaded.",
                        color = AccentAmber,
                        fontSize = 12.sp,
                    )
                    SmallAction("Add token in Settings", primary = true) {
                        onOpenSettings()
                        onDismiss()
                    }
                } else if (loading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), color = AccentBlue, strokeWidth = 2.dp)
                        Text("Finding GGUF files…", color = MutedText, fontSize = 12.sp)
                    }
                } else if (files.isEmpty()) {
                    Text("No GGUF files were found in this repository.", color = MutedText, fontSize = 12.sp)
                } else {
                    Text("Choose a GGUF file to download:", color = MutedText, fontSize = 12.sp)
                    files.forEach { file ->
                        // A language model is offered with its matching mmproj, so vision can be set
                        // up with one tap (`docs/08-improvement-plan.md` §3.2).
                        val alreadyInstalled = file.path.substringAfterLast('/') in installedFileNames
                        val projectors = if (file.isProjectorCandidate) emptyList() else projectorsFor(files, file)
                        // Judged before the download, so a multi-GB quant is not pulled onto a device
                        // that cannot hold it (`docs/08-improvement-plan.md` §2 A4). A projector's own
                        // size says nothing about the run it joins, so it is left unjudged.
                        val fits = if (file.isProjectorCandidate) null else device?.let {
                            ModelRecommender.fits(it, file.sizeBytes)
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(PanelRaised)
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // The file name owns the full width and wraps, so a long
                            // `subdir/model-Q4_K_M.gguf` reads in full instead of being clipped by the
                            // Get buttons (`docs/08-improvement-plan.md` §3).
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    file.path,
                                    color = PrimaryText,
                                    fontSize = 11.sp,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    buildString {
                                        // For a remote file the quantisation only exists in its name,
                                        // so it is read back out of it (best effort) rather than waiting
                                        // for the header parse that runs after download.
                                        quantizationFromFileName(file.path)?.let {
                                            append(it)
                                            append(" · ")
                                        }
                                        append(formatBytes(file.sizeBytes))
                                        if (file.isProjectorCandidate) append(" · possible projector")
                                    },
                                    color = MutedText,
                                    fontSize = 10.sp,
                                )
                                // What the file will cost in memory once loaded, so the choice is not
                                // made blind (`docs/08-improvement-plan.md` §2 A4).
                                if (fits != null) {
                                    Text(
                                        buildString {
                                            append("≈ ")
                                            append(formatBytes(ModelRecommender.estimateBytes(file.sizeBytes)))
                                            append(if (fits) " RAM · runs on this device" else " RAM · may be too big for this device")
                                        },
                                        color = if (fits) AccentMint else ErrorRed,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                            // Actions sit on their own line, right-aligned, so they never squeeze the name.
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                            ) {
                                if (alreadyInstalled) {
                                    Text("Installed", color = AccentMint, fontSize = 11.sp)
                                } else {
                                    when (projectors.size) {
                                        // One sibling: no ambiguity, so both start together.
                                        1 -> SmallAction("Get + projector", primary = true) {
                                            onDownloadWithProjector(file, projectors.single())
                                            onDismiss()
                                        }
                                        // Several: ask which mmproj before downloading anything.
                                        in 2..Int.MAX_VALUE -> SmallAction("Get + projector", primary = true) {
                                            projectorChoice = ProjectorChoice(file, projectors)
                                        }
                                    }
                                    SmallAction("Get", primary = true) {
                                        onDownload(file)
                                        onDismiss()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = AccentBlue) }
        },
    )
    projectorChoice?.let { choice ->
        ProjectorPickerDialog(
            choice = choice,
            onPick = { projector ->
                onDownloadWithProjector(choice.model, projector)
                projectorChoice = null
                onDismiss()
            },
            onDismiss = { projectorChoice = null },
        )
    }
}

/**
 * Chooses which `mmproj` to download beside a language model when a repo offers several
 * (`docs/08-improvement-plan.md` §3.2). Picking one starts `[downloadWithProjector]` and closes both
 * dialogs; cancelling returns to the file list so another quant can be chosen instead.
 */
@Composable
private fun ProjectorPickerDialog(
    choice: ProjectorChoice,
    onPick: (RemoteFile) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelBackground,
        titleContentColor = PrimaryText,
        textContentColor = MutedText,
        title = { Text("Choose a projector", fontSize = 16.sp) },
        text = {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "This repository offers ${choice.projectors.size} projectors for the selected " +
                        "model. Pick the one to download alongside it.",
                    color = MutedText,
                    fontSize = 12.sp,
                )
                choice.projectors.forEach { projector ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(PanelRaised)
                            .padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                projector.path,
                                color = PrimaryText,
                                fontSize = 11.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                buildString {
                                    quantizationFromFileName(projector.path)?.let {
                                        append(it)
                                        append(" · ")
                                    }
                                    append(formatBytes(projector.sizeBytes))
                                },
                                color = MutedText,
                                fontSize = 10.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                        ) {
                            SmallAction("Get", primary = true) { onPick(projector) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = AccentBlue) }
        },
    )
}

@Composable
private fun TagBadge(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text,
            color = tint,
            fontSize = 8.sp,
            letterSpacing = 0.25.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SmallAction(
    label: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit = {},
) {
    Box(
        modifier = Modifier
            .widthIn(min = 48.dp)
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.height(32.dp),
            shape = RoundedCornerShape(8.dp),
            color = if (primary) AccentBlue.copy(alpha = 0.13f) else PanelRaised,
            border = BorderStroke(1.dp, if (primary) AccentBlue.copy(alpha = 0.55f) else PanelStroke),
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    color = if (enabled || primary) PrimaryText else MutedText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun EmptyCard(title: String, detail: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(title, color = PrimaryText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Text(detail, color = MutedText, fontSize = 11.sp)
    }
}

@Composable
private fun LoadingCard(label: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(16.dp))
            .padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AccentBlue)
        Text(label, color = MutedText, fontSize = 11.sp)
    }
}

/**
 * The confirmation both the repository and the storage manager raise before deleting an installed
 * model, so the wording and the guard rails cannot drift apart between the two screens.
 */
@Composable
internal fun RemoveModelDialog(
    model: LocalModel,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelBackground,
        titleContentColor = PrimaryText,
        textContentColor = MutedText,
        title = { Text("Remove model?") },
        text = {
            Text(
                if (model.state == ModelState.DOWNLOADING) {
                    "This download is still active. Wait for it to finish before removing it."
                } else if (model.repoId != null) {
                    "Remove ${model.displayName} and its app-managed model files?"
                } else {
                    "Remove ${model.displayName} from the library? Original picked files will remain untouched."
                },
            )
        },
        confirmButton = {
            TextButton(
                enabled = model.state != ModelState.DOWNLOADING,
                onClick = onConfirm,
            ) {
                Text("Remove", color = ErrorRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = AccentBlue) }
        },
    )
}

@Composable
internal fun MessageBanner(message: String, isError: Boolean, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(if (isError) ErrorRed.copy(alpha = 0.1f) else AccentMint.copy(alpha = 0.09f))
            .padding(start = 11.dp, end = 5.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            modifier = Modifier.weight(1f),
            color = if (isError) ErrorRed else AccentMint,
            fontSize = 11.sp,
        )
        TextButton(onClick = onDismiss) {
            Text("Dismiss", color = if (isError) ErrorRed else AccentMint, fontSize = 10.sp)
        }
    }
}

internal fun matchesLocalModel(
    model: LocalModel,
    query: String,
    filter: RepositoryFilter,
): Boolean {
    val searchable = listOfNotNull(model.displayName, model.repoId?.toString(), model.architecture)
        .joinToString(" ")
    if (query.isNotBlank() && !searchable.contains(query.trim(), ignoreCase = true)) return false
    return when (filter) {
        RepositoryFilter.ALL, RepositoryFilter.INSTALLED -> true
        RepositoryFilter.VISION -> model.hasVision || model.projectorType != null
        RepositoryFilter.CODER -> searchable.contains("coder", ignoreCase = true)
        RepositoryFilter.SMALL -> model.sizeBytes in 1..(2L * 1024 * 1024 * 1024)
    }
}

internal fun matchesRemoteModel(model: RemoteModel, filter: RepositoryFilter): Boolean =
    when (filter) {
        RepositoryFilter.ALL -> true
        RepositoryFilter.INSTALLED -> false
        RepositoryFilter.VISION -> remoteIsVision(model)
        RepositoryFilter.CODER -> remoteIsCoder(model)
        RepositoryFilter.SMALL -> remoteLooksSmall(model)
    }

private fun remoteIsVision(model: RemoteModel): Boolean =
    (model.repoId.toString() + " " + model.tags.joinToString(" ")).contains(VISION_PATTERN)

private fun remoteIsCoder(model: RemoteModel): Boolean =
    (model.repoId.toString() + " " + model.tags.joinToString(" "))
        .contains("coder", ignoreCase = true)

private fun remoteLooksSmall(model: RemoteModel): Boolean {
    val text = (model.repoId.toString() + " " + model.tags.joinToString(" ")).lowercase(Locale.ROOT)
    return "small" in text || SMALL_SIZE_PATTERN.containsMatchIn(text)
}

/**
 * The `mmproj` siblings [file] pairs with — empty when the listing holds none, one when the choice is
 * unambiguous, several when the repo offers a pick (`docs/08-improvement-plan.md` §3.2). A remote file
 * is judged by name affinity; the authoritative `clip.projector_type` check runs after download, in
 * [LocalModelRepository.attachUnpairedProjectors].
 */
private fun projectorsFor(files: List<RemoteFile>, file: RemoteFile): List<RemoteFile> {
    val pairing = selectRemoteProjector(architecture = null, modelName = file.path, files = files)
    val candidates = when (pairing) {
        is ProjectorPairing.Preselected -> listOf(pairing.candidate)
        is ProjectorPairing.Multiple -> pairing.candidates
        ProjectorPairing.Missing -> emptyList()
    }
    return candidates.mapNotNull { candidate -> files.firstOrNull { it.path == candidate.fileName } }
}

/** A language model whose "Get + projector" tap still needs the user to choose which mmproj. */
private data class ProjectorChoice(val model: RemoteFile, val projectors: List<RemoteFile>)

private fun sourceName(type: SourceType): String =
    if (type == SourceType.HUGGING_FACE) "Hugging Face" else "ModelScope"

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    do {
        value /= 1024.0
        unit++
    } while (value >= 1024.0 && unit < units.lastIndex)
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

private fun formatTokenCount(count: Int): String =
    if (count >= 1000) "${count / 1000}k" else count.toString()

/**
 * The line under a transfer's progress bar: how much has landed, how fast, and how long is left
 * (`docs/08-improvement-plan.md` §3.3 B9). A paused transfer says so rather than showing a rate that
 * has gone stale, and any part that is not yet known — the total, the rate — is simply left out.
 */
private fun downloadProgressText(download: DownloadProgress, total: Long?): String? {
    val done = formatBytes(download.downloadedBytes)
    if (download.status == DownloadStatus.PAUSED) {
        return if (total != null) "Paused · $done of ${formatBytes(total)}" else "Paused · $done downloaded"
    }
    val base = if (total != null) "$done of ${formatBytes(total)}" else "$done downloaded"
    val rate = download.bytesPerSecond?.takeIf { it > 0L } ?: return base
    val left = total?.let { (it - download.downloadedBytes).coerceAtLeast(0L) }
    val eta = left?.let { formatEta(it / rate) }
    return if (eta != null) "$base · ${formatBytes(rate)}/s · $eta left" else "$base · ${formatBytes(rate)}/s"
}

/** A coarse "time left", matching the wording of the download notification. */
private fun formatEta(seconds: Long): String = when {
    seconds < 60L -> "${seconds}s"
    seconds < 3_600L -> "${seconds / 60L}m ${seconds % 60L}s"
    else -> "${seconds / 3_600L}h ${(seconds % 3_600L) / 60L}m"
}

/**
 * The quantisation a remote GGUF file advertises in its name (`model-Q4_K_M.gguf` → `Q4_K_M`), or
 * `null` when the name carries none. A remote file has no parsed header yet, so its name is the only
 * place this is available before download; the token is matched against the known ggml labels rather
 * than guessed, so a name without one simply shows nothing.
 */
internal fun quantizationFromFileName(path: String): String? =
    QUANT_TOKEN.findAll(path.substringAfterLast('/'))
        .map { it.value.uppercase(Locale.ROOT) }
        .firstOrNull { it in QUANT_LABELS }

/** A candidate token in a file name: letters/digits containing at least one digit, e.g. `Q4_K_M`. */
private val QUANT_TOKEN = Regex("[A-Za-z0-9]*[0-9][A-Za-z0-9_]*")

/** ggml quantisation labels as they appear in file names, `_S`/`_M`/`_L` variants included. */
private val QUANT_LABELS = setOf(
    "F32", "F16", "BF16",
    "Q4_0", "Q4_1", "Q5_0", "Q5_1", "Q8_0",
    "Q2_K", "Q3_K", "Q4_K", "Q5_K", "Q6_K", "Q8_K",
    "Q3_K_S", "Q3_K_M", "Q3_K_L", "Q4_K_S", "Q4_K_M", "Q5_K_S", "Q5_K_M",
    "IQ1_S", "IQ1_M", "IQ2_XXS", "IQ2_XS", "IQ2_S", "IQ2_M",
    "IQ3_XXS", "IQ3_XS", "IQ3_S", "IQ3_M", "IQ4_XS", "IQ4_NL",
    "PQ2_0", "PTQ1_0",
)

/** Name/tag markers for a vision-capable remote repo; hoisted so it compiles once, not per row. */
private val VISION_PATTERN = Regex("vision|vl-|multimodal|image", RegexOption.IGNORE_CASE)

/** A size tag like "1b"/"3b" in a repo name or tag, matched against a lowercased string. */
private val SMALL_SIZE_PATTERN = Regex("""(?:^|[^0-9])(?:0\.5|1|1\.5|2|3)b(?:[^a-z]|$)""")

private class PersistableOpenMultipleDocuments : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addFlags(
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
}
