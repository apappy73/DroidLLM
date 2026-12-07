package com.droidllm.feature.chat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.droidllm.core.model.ChatTarget
import com.droidllm.core.model.Conversation
import com.droidllm.core.model.DeviceProfile
import com.droidllm.core.model.MessageRole
import com.droidllm.data.store.AppSettingsRepository
import com.droidllm.data.store.ChatHistoryRepository
import com.droidllm.data.store.LocalModelRepository
import com.droidllm.data.store.RemoteProviderRepository
import com.droidllm.data.store.RuntimeSettingsRepository
import java.io.File

/** Image-token budgets offered by the vision control; `null` is the projector's own default. */
private val IMAGE_TOKEN_CHOICES: List<Pair<String, Int?>> = listOf(
    "Default" to null,
    "64" to 64,
    "128" to 128,
    "256" to 256,
    "512" to 512,
    "1024" to 1024,
)

/**
 * Builds the one [ChatViewModel] shared by the chat, runtime and context screens
 * (`docs/00-architecture.md` §2). `:app` calls this once, outside the nav graph, so every destination
 * sees the same loaded model.
 */
@Composable
fun rememberChatViewModel(
    repository: LocalModelRepository,
    history: ChatHistoryRepository,
    runtime: RuntimeSettingsRepository,
    backends: ChatBackends,
    remoteProviders: RemoteProviderRepository,
    appSettings: AppSettingsRepository,
    device: () -> DeviceProfile,
    thermalMonitor: ThermalMonitor,
): ChatViewModel {
    val context = LocalContext.current.applicationContext
    return viewModel(
        factory = ChatViewModelFactory(
            context = context,
            repository = repository,
            history = history,
            runtime = runtime,
            resolver = context.contentResolver,
            backends = backends,
            remoteProviders = remoteProviders,
            appSettings = appSettings,
            device = device,
            thermalMonitor = thermalMonitor,
        ),
    )
}

/**
 * Wires [ChatViewModel] to [ChatScreen] (`docs/06-ux-flows.md` §4). The runtime and context screens are
 * separate destinations reached from the top bar.
 */
@Composable
fun ChatRoute(
    viewModel: ChatViewModel,
    onOpenRuntime: () -> Unit,
    onOpenContext: () -> Unit,
    onOpenRepository: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    ChatScreen(
        state = state,
        onTargetSelected = viewModel::onTargetSelected,
        onOpenRepository = onOpenRepository,
        onOpenProviders = onOpenProviders,
        onOpenSettings = onOpenSettings,
        onOpenAbout = onOpenAbout,
        onUnload = viewModel::unload,
        onUnloadProjector = viewModel::unloadProjector,
        onImageMaxTokensChange = viewModel::onImageMaxTokensChange,
        onSystemPromptChange = viewModel::onSystemPromptChange,
        onInputChange = viewModel::onInputChange,
        onAttachImages = viewModel::onAttachImages,
        onAttachDocument = viewModel::onAttachDocument,
        onAttachPdf = viewModel::onAttachPdf,
        onSaveOcr = viewModel::saveOcr,
        onDismissOcrSave = viewModel::dismissOcrSave,
        onScanNoticeShown = viewModel::clearScanNotice,
        onRemoveAttachment = viewModel::onRemoveAttachment,
        onSamplerChange = viewModel::onSamplerChange,
        onSend = viewModel::send,
        onStop = viewModel::stop,
        onRetry = viewModel::retry,
        onEditMessage = viewModel::editMessage,
        onCancelEdit = viewModel::cancelEdit,
        onHistoryOpenChange = viewModel::onHistoryOpenChange,
        onNewConversation = viewModel::newConversation,
        onSelectConversation = viewModel::selectConversation,
        onRenameConversation = viewModel::renameConversation,
        onDeleteConversation = viewModel::deleteConversation,
        onOpenRuntime = onOpenRuntime,
        onOpenContext = onOpenContext,
        onSpeakMessage = viewModel::speakMessage,
        onStopSpeaking = viewModel::stopSpeaking,
        onDismissError = viewModel::clearError,
        onDismissAttachAlert = viewModel::dismissAttachAlert,
        onTryAnyway = viewModel::loadAnyway,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    onTargetSelected: (String) -> Unit,
    onOpenRepository: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    onUnload: () -> Unit,
    onUnloadProjector: () -> Unit,
    onImageMaxTokensChange: (Int?) -> Unit,
    onSystemPromptChange: (String) -> Unit,
    onInputChange: (String) -> Unit,
    onAttachImages: (List<Uri>) -> Unit,
    /** Adds a picked text document to the message, size-checked against the context. */
    onAttachDocument: (Uri) -> Unit,
    /** Scans a picked PDF to text with the OCR model and saves the text to a file the user picks. */
    onAttachPdf: (Uri) -> Unit,
    /** Writes a finished scan to the file returned by the system save dialog. */
    onSaveOcr: (Uri) -> Unit,
    /** Discards a finished scan whose save dialog the user dismissed. */
    onDismissOcrSave: () -> Unit,
    /** Consumes the one-shot "saved" confirmation once it has been shown. */
    onScanNoticeShown: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onSamplerChange: (SamplerSettings) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onRetry: (Int) -> Unit,
    onEditMessage: (Int) -> Unit,
    onCancelEdit: () -> Unit,
    onHistoryOpenChange: (Boolean) -> Unit,
    onNewConversation: () -> Unit,
    onSelectConversation: (Long) -> Unit,
    onRenameConversation: (Long, String) -> Unit,
    onDeleteConversation: (Long) -> Unit,
    onOpenRuntime: () -> Unit,
    onOpenContext: () -> Unit,
    /** Reads the assistant turn at the given index aloud (`docs/08-improvement-plan.md` §4.1 C1). */
    onSpeakMessage: (Int) -> Unit,
    onStopSpeaking: () -> Unit,
    onDismissError: () -> Unit,
    /** Dismisses the popup explaining why a picked document was refused. */
    onDismissAttachAlert: () -> Unit,
    /** Retries the load past the router's memory gate (`docs/08-improvement-plan.md` §5 D4). */
    onTryAnyway: () -> Unit,
) {
    val context = LocalContext.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    // Dialog visibility survives a rotation so an open settings sheet is not lost.
    var showSampling by rememberSaveable { mutableStateOf(false) }
    var showResponseStyle by rememberSaveable { mutableStateOf(false) }
    var showInstructions by rememberSaveable { mutableStateOf(false) }
    var showImageSettings by rememberSaveable { mutableStateOf(false) }

    // The composer's image sources: gallery, camera, and whatever image is on the clipboard.
    val pickImages = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris -> onAttachImages(uris) }
    var pendingCapture by remember { mutableStateOf<Uri?>(null) }
    val capturePhoto = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { saved -> pendingCapture?.takeIf { saved }?.let { onAttachImages(listOf(it)) } }
    // A text file the user may fold into their message, or a PDF the OCR model scans to text; the
    // ViewModel sizes whichever it is against the context.
    val pickDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            if (isPdf(context, uri)) onAttachPdf(uri) else onAttachDocument(uri)
        }
    }
    // A finished scan is written to a file the user names, via the system save dialog; dismissing the
    // dialog discards the text.
    val saveScan = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri -> if (uri != null) onSaveOcr(uri) else onDismissOcrSave() }
    LaunchedEffect(state.pendingOcrSave) {
        state.pendingOcrSave?.let { saveScan.launch(it.suggestedName) }
    }
    // Transient feedback for the save ("Saved notes.txt").
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(state.scanNotice) {
        state.scanNotice?.let {
            snackbarHostState.showSnackbar(it)
            onScanNoticeShown()
        }
    }
    // One source of truth for the drawer: the ViewModel asks for it open or closed.
    LaunchedEffect(state.historyOpen) {
        if (state.historyOpen) drawerState.open() else drawerState.close()
    }
    LaunchedEffect(drawerState.isClosed) {
        if (drawerState.isClosed) onHistoryOpenChange(false)
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            HistoryDrawer(
                conversations = state.conversations,
                currentId = state.conversationId,
                state = state,
                onNewConversation = onNewConversation,
                onSelectConversation = onSelectConversation,
                onRenameConversation = onRenameConversation,
                onDeleteConversation = onDeleteConversation,
                onOpenRepository = onOpenRepository,
                onOpenProviders = {
                    onHistoryOpenChange(false)
                    onOpenProviders()
                },
                onOpenSettings = {
                    onHistoryOpenChange(false)
                    onOpenSettings()
                },
                onOpenAbout = {
                    onHistoryOpenChange(false)
                    onOpenAbout()
                },
                onOpenRuntime = {
                    onHistoryOpenChange(false)
                    onOpenRuntime()
                },
                onOpenContext = {
                    onHistoryOpenChange(false)
                    onOpenContext()
                },
                onOpenSampling = {
                    onHistoryOpenChange(false)
                    showSampling = true
                },
                onOpenResponseStyle = {
                    onHistoryOpenChange(false)
                    showResponseStyle = true
                },
                onOpenInstructions = {
                    onHistoryOpenChange(false)
                    showInstructions = true
                },
                onOpenImageSettings = {
                    onHistoryOpenChange(false)
                    showImageSettings = true
                },
                onUnload = onUnload,
            )
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding()
                    .padding(horizontal = 12.dp),
            ) {
                ChatHeader(
                    state = state,
                    onOpenMenu = { onHistoryOpenChange(true) },
                    onTargetSelected = onTargetSelected,
                    onOpenContext = onOpenContext,
                )

                if (state.loading) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text("  Loading model…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                state.error?.let { message ->
                    if (state.canTryAnyway) {
                        // The router's memory gate is uncalibrated, so offer a bypass alongside dismiss
                        // (`docs/08-improvement-plan.md` §5 D4).
                        Banner(
                            text = message,
                            isError = true,
                            action = "Try anyway",
                            onAction = onTryAnyway,
                            secondaryAction = "Dismiss",
                            onSecondaryAction = onDismissError,
                        )
                    } else {
                        Banner(text = message, isError = true, action = "Dismiss", onAction = onDismissError)
                    }
                }
                state.warnings.forEach { code ->
                    Banner(text = warningMessage(code), isError = false, action = null, onAction = {})
                }

                MessageList(
                    messages = state.messages,
                    canRetry = state.loaded && !state.generating,
                    canEdit = state.loaded && !state.generating,
                    speakingMessageId = state.speakingMessageId,
                    onRetry = onRetry,
                    onEdit = onEditMessage,
                    onCopy = { copyToClipboard(context, it) },
                    onSpeak = onSpeakMessage,
                    onStopSpeak = onStopSpeaking,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 4.dp),
                )

                if (state.editingMessageId != null) {
                    EditingBanner(onCancel = onCancelEdit)
                }

                AttachmentRow(attachments = state.attachments, onRemove = onRemoveAttachment)

                Composer(
                    state = state,
                    onInputChange = onInputChange,
                    onPickImage = {
                        pickImages.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    onCameraClick = {
                        val uri = runCatching { newCaptureUri(context) }.getOrNull()
                        if (uri != null) {
                            pendingCapture = uri
                            capturePhoto.launch(uri)
                        }
                    },
                    onPasteClick = {
                        clipboardImageUri(context)?.let { onAttachImages(listOf(it)) }
                    },
                    onPickDocument = { pickDocument.launch(documentTypes(state.isOcrModel)) },
                    onSend = onSend,
                    onStop = onStop,
                )
            }
        }
    }

    if (showSampling) {
        SamplingDialog(
            sampler = state.sampler,
            supportsThinking = state.supportsThinking,
            onChange = onSamplerChange,
            onDismiss = { showSampling = false },
        )
    }
    state.attachAlert?.let { message ->
        AlertDialog(
            onDismissRequest = onDismissAttachAlert,
            confirmButton = {
                TextButton(onClick = onDismissAttachAlert) { Text("OK") }
            },
            title = { Text("Can't add this file") },
            text = { Text(message) },
        )
    }
    if (showResponseStyle) {
        ResponseStyleDialog(
            state = state,
            onSelect = onSystemPromptChange,
            onDismiss = { showResponseStyle = false },
        )
    }
    if (showInstructions) {
        InstructionsDialog(
            value = state.systemPrompt,
            onChange = onSystemPromptChange,
            onDismiss = { showInstructions = false },
        )
    }
    if (showImageSettings) {
        ImageSettingsDialog(
            state = state,
            onUnloadProjector = onUnloadProjector,
            onImageMaxTokensChange = onImageMaxTokensChange,
            onDismiss = { showImageSettings = false },
        )
    }
}

@Composable
private fun ChatHeader(
    state: ChatUiState,
    onOpenMenu: () -> Unit,
    onTargetSelected: (String) -> Unit,
    onOpenContext: () -> Unit,
) {
    val contextFraction = if (state.contextLength > 0) {
        (state.contextUsed.toFloat() / state.contextLength).coerceIn(0f, 1f)
    } else {
        0f
    }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(
                onClick = onOpenMenu,
                modifier = Modifier
                    .size(44.dp)
                    .semantics { contentDescription = "Open chat history" },
            ) {
                Text("☰", style = MaterialTheme.typography.titleMedium)
            }
            ModelPicker(
                state = state,
                onTargetSelected = onTargetSelected,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onOpenContext,
                modifier = Modifier.widthIn(min = 48.dp),
            ) {
                Text(
                    text = if (state.contextLength > 0) {
                        "${(contextFraction * 100).toInt()}%"
                    } else {
                        "CTX"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.loaded) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            // A PDF scan narrates its page; otherwise, while a reply is being produced the header
            // narrates the phase, so prefill (which can take seconds before the first token) no
            // longer looks frozen and the speed is live (`docs/08-improvement-plan.md` §2 A2). Idle
            // falls back to the last-run stats.
            text = state.scanProgress ?: when (state.phase) {
                GenerationPhase.READING -> "Reading your prompt…"
                GenerationPhase.GENERATING -> state.liveTokensPerSec
                    ?.let { "Generating · %.1f tok/s".format(it) }
                    ?: "Generating…"
                GenerationPhase.IDLE -> state.stats ?: when {
                    state.loading -> "Preparing your model…"
                    // A remote target has no local window (decision: remote context is unlimited).
                    state.isRemoteTarget && state.loaded ->
                        "Cloud · ${state.selectedTarget?.displayName ?: "provider model"}"
                    state.loaded -> "On-device · ${state.contextLength} token context"
                    else -> "On-device · choose a model to begin"
                }
            },
            modifier = Modifier.padding(start = 58.dp, bottom = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    }
}

@Composable
private fun ModelPicker(
    state: ChatUiState,
    onTargetSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { expanded = true },
            modifier = modifier.height(40.dp),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
            ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (state.loaded) "●" else "○",
                    color = if (state.loaded) Color(0xFF6EE7B7)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    text = state.selectedTarget?.displayName ?: "Choose a model",
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelLarge,
                )
                Text("⌄", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (state.targets.isEmpty()) {
                DropdownMenuItem(text = { Text("No models in the library") }, onClick = {}, enabled = false)
            }
            // One list of every target — the on-device library and each provider's models — each row
            // carrying its source badge (`docs/09-remote-providers.md` §6).
            state.targets.forEach { target ->
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(target.displayName)
                            Text(
                                text = if (target.isRemote) "cloud" else "device",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onTargetSelected(target.id)
                    },
                )
            }
        }
    }
}

/** The saved chats, with new/select/rename/delete (`docs/06-ux-flows.md` §4). */
@Composable
private fun HistoryDrawer(
    conversations: List<Conversation>,
    currentId: Long?,
    state: ChatUiState,
    onNewConversation: () -> Unit,
    onSelectConversation: (Long) -> Unit,
    onRenameConversation: (Long, String) -> Unit,
    onDeleteConversation: (Long) -> Unit,
    onOpenRepository: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenRuntime: () -> Unit,
    onOpenContext: () -> Unit,
    onOpenSampling: () -> Unit,
    onOpenResponseStyle: () -> Unit,
    onOpenInstructions: () -> Unit,
    onOpenImageSettings: () -> Unit,
    onUnload: () -> Unit,
) {
    var renaming by remember { mutableStateOf<Conversation?>(null) }
    var deleting by remember { mutableStateOf<Conversation?>(null) }

    ModalDrawerSheet {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 20.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    modifier = Modifier.size(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("D", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold)
                    }
                }
                Column {
                    Text("DroidLLM", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "On-device inference",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(
                onClick = onNewConversation,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("+   New chat")
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                item {
                    DrawerSectionLabel("Recent")
                    if (conversations.isEmpty()) {
                        Text(
                            text = "Your saved chats will appear here.",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(conversations, key = { it.id }) { conversation ->
                    var menuExpanded by remember(conversation.id) { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { onSelectConversation(conversation.id) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = conversation.title.ifBlank { "Untitled chat" },
                                modifier = Modifier.fillMaxWidth(),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (conversation.id == currentId) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Normal
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box {
                            TextButton(onClick = { menuExpanded = true }) { Text("⋮") }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Rename") },
                                    onClick = {
                                        menuExpanded = false
                                        renaming = conversation
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Delete") },
                                    onClick = {
                                        menuExpanded = false
                                        deleting = conversation
                                    },
                                )
                            }
                        }
                    }
                }
                item {
                    DrawerSectionLabel("Models")
                    DrawerAction("Model repository", "Search or import models", onOpenRepository)
                    DrawerAction("Remote providers", "Chat with cloud models", onOpenProviders)

                    DrawerSectionLabel("Options")
                    DrawerAction(
                        "Response style",
                        state.persona?.name ?: "Choose how replies should sound",
                        onOpenResponseStyle,
                    )
                    DrawerAction(
                        "Extra instructions",
                        "Optional guidance for this chat",
                        onOpenInstructions,
                    )
                    DrawerAction(
                        "Response controls",
                        "Adjust how varied answers are",
                        onOpenSampling,
                    )
                    // The photo-detail budget and the projector's memory are local concerns; a remote
                    // target has no projector, so this is offered only on-device (§7).
                    if (state.isVisionModel && state.loaded && !state.isRemoteTarget) {
                        DrawerAction(
                            "Image settings",
                            "Photo detail and memory",
                            onOpenImageSettings,
                        )
                    }
                    DrawerAction(
                        "Runtime settings",
                        "Threads and context size",
                        onOpenRuntime,
                    )
                    DrawerAction(
                        "Context usage",
                        "See space used by this chat",
                        onOpenContext,
                    )
                    if (state.loaded) DrawerAction("Unload model", null, onUnload)

                    DrawerSectionLabel("App")
                    DrawerAction(
                        "Settings",
                        "Downloads, read-aloud and access token",
                        onOpenSettings,
                    )
                    DrawerAction(
                        "About",
                        "Version, device and libraries",
                        onOpenAbout,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }

    renaming?.let { conversation ->
        RenameDialog(
            initial = conversation.title,
            onDismiss = { renaming = null },
            onConfirm = { title ->
                onRenameConversation(conversation.id, title)
                renaming = null
            },
        )
    }
    deleting?.let { conversation ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete chat?") },
            text = { Text("\"${conversation.title.ifBlank { "Untitled chat" }}\" and its messages will be removed.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteConversation(conversation.id)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DrawerSectionLabel(label: String) {
    Text(
        text = label.uppercase(),
        modifier = Modifier.padding(start = 12.dp, top = 18.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DrawerAction(label: String, detail: String?, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (detail != null) {
                Text(
                    detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RenameDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    // The typed name survives a rotation instead of resetting to [initial].
    var title by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename chat") },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                singleLine = true,
                label = { Text("Title") },
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(title) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Banner(
    text: String,
    isError: Boolean,
    action: String?,
    onAction: () -> Unit,
    secondaryAction: String? = null,
    onSecondaryAction: () -> Unit = {},
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = if (isError) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
            )
            if (secondaryAction != null) {
                TextButton(onClick = onSecondaryAction) { Text(secondaryAction) }
            }
            if (action != null) {
                TextButton(onClick = onAction) { Text(action) }
            }
        }
    }
}

@Composable
private fun MessageList(
    messages: List<ChatMessage>,
    canRetry: Boolean,
    canEdit: Boolean,
    speakingMessageId: Long?,
    onRetry: (Int) -> Unit,
    onEdit: (Int) -> Unit,
    onCopy: (String) -> Unit,
    onSpeak: (Int) -> Unit,
    onStopSpeak: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val lastMessage = messages.lastOrNull()
    // Whether the newest content is in view. The list scrolls itself only while it already is, so
    // streaming keeps the growing reply visible without yanking the view back down when the user has
    // scrolled up to read history. The `- 2` slack counts the 1dp bottom anchor plus the turn a new
    // send appends, so appending at the bottom still reads as "at bottom".
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            lastVisible.index >= info.totalItemsCount - 2
        }
    }
    // A bottom anchor keeps the growing last bubble's newest lines visible during streaming.
    LaunchedEffect(messages.size, lastMessage?.id, lastMessage?.text?.length) {
        if (messages.isNotEmpty() && atBottom) listState.scrollToItem(messages.size)
    }
    LazyColumn(
        modifier = modifier,
        state = listState,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // `id` is the store row id, unique and stable for every turn, so a row keeps its identity and
        // scroll position as the list grows instead of resetting on each new message.
        itemsIndexed(items = messages, key = { _, message -> message.id }) { index, message ->
            MessageBubble(
                message = message,
                canRetry = canRetry && message.role == MessageRole.ASSISTANT,
                canEdit = canEdit && message.role == MessageRole.USER,
                isSpeaking = message.id != 0L && message.id == speakingMessageId,
                onRetry = { onRetry(index) },
                onEdit = { onEdit(index) },
                onCopy = onCopy,
                onSpeak = { onSpeak(index) },
                onStopSpeak = onStopSpeak,
            )
        }
        item(key = "chat-bottom-anchor") {
            Spacer(modifier = Modifier.height(1.dp))
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    canRetry: Boolean,
    canEdit: Boolean,
    /** Whether this turn is the one currently being read aloud (`docs/08-improvement-plan.md` §4.1 C1). */
    isSpeaking: Boolean,
    onRetry: () -> Unit,
    onEdit: () -> Unit,
    onCopy: (String) -> Unit,
    onSpeak: () -> Unit,
    onStopSpeak: () -> Unit,
) {
    val isUser = message.role == MessageRole.USER
    val visibleText = remember(message.text, isUser) {
        if (isUser) SplitAssistantText(reasoning = "", answer = message.text)
        else splitAssistantText(message.text)
    }
    var showReasoning by remember(message.id) { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        if (!isUser) {
            Surface(
                modifier = Modifier
                    .padding(end = 8.dp, bottom = 4.dp)
                    .size(28.dp),
                shape = RoundedCornerShape(9.dp),
                color = MaterialTheme.colorScheme.primary,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        "LM",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth(if (isUser) 0.86f else 0.91f)
                .widthIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        ) {
            if (!isUser && visibleText.reasoning.isNotBlank()) {
                ThinkingSection(
                    text = visibleText.reasoning,
                    expanded = showReasoning,
                    onToggle = { showReasoning = !showReasoning },
                )
            }

            if (isUser || visibleText.answer.isNotBlank() || message.text.isBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomEnd = if (isUser) 5.dp else 18.dp,
                        bottomStart = if (isUser) 18.dp else 5.dp,
                    ),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = if (isUser) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    ),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                        if (message.attachments.isNotEmpty()) {
                            Row(
                                modifier = Modifier.padding(bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                message.attachments.forEach { attachment ->
                                    Image(
                                        bitmap = attachment.preview.asImageBitmap(),
                                        contentDescription = "Attached image",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(64.dp)
                                            .clip(RoundedCornerShape(8.dp)),
                                    )
                                }
                            }
                        }
                        if (visibleText.answer.isNotBlank()) {
                            // Selectable so a substring can be copied; the Copy action takes the
                            // whole turn (`docs/08-improvement-plan.md` §6 E1).
                            SelectionContainer {
                                MarkdownMessageText(
                                    text = visibleText.answer,
                                    onCopy = onCopy,
                                )
                            }
                        } else if (!isUser) {
                            Text("…", style = MaterialTheme.typography.bodyLarge)
                        }
                        if (visibleText.answer.isNotBlank() || (!isUser && canRetry) || (isUser && canEdit)) {
                            HorizontalDivider(
                                modifier = Modifier.padding(top = 8.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            Row(
                                modifier = Modifier.padding(top = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TextButton(
                                    onClick = { onCopy(visibleText.answer) },
                                    enabled = visibleText.answer.isNotBlank(),
                                ) { Text("Copy") }
                                if (isUser) {
                                    if (canEdit) TextButton(onClick = onEdit) { Text("Edit") }
                                } else {
                                    if (visibleText.answer.isNotBlank()) {
                                        TextButton(
                                            onClick = if (isSpeaking) onStopSpeak else onSpeak,
                                        ) { Text(if (isSpeaking) "Stop" else "Read aloud") }
                                    }
                                    if (canRetry) TextButton(onClick = onRetry) { Text("Retry") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThinkingSection(
    text: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        TextButton(
            onClick = onToggle,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = 8.dp,
                vertical = 2.dp,
            ),
        ) {
            Text(
                if (expanded) "Hide reasoning" else "Reasoning hidden · Show",
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text = text,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ImageSettingsDialog(
    state: ChatUiState,
    onUnloadProjector: () -> Unit,
    onImageMaxTokensChange: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Image settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Choose how much detail to use for photos. Higher detail uses more memory.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Box {
                    OutlinedButton(onClick = { expanded = true }) {
                        Text("Photo detail: ${state.imageMaxTokens ?: "Default"}")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        IMAGE_TOKEN_CHOICES.forEach { (label, value) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    expanded = false
                                    onImageMaxTokensChange(value)
                                },
                            )
                        }
                    }
                }
                Text(
                    if (state.projectorLoaded) {
                        "Image processor is using memory while loaded."
                    } else {
                        "Image processor will load the next time you attach a photo."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Row {
                if (state.projectorLoaded) {
                    TextButton(onClick = onUnloadProjector) { Text("Free memory") }
                }
                TextButton(onClick = onDismiss) { Text("Done") }
            }
        },
    )
}

@Composable
private fun SamplingDialog(
    sampler: SamplerSettings,
    supportsThinking: Boolean,
    onChange: (SamplerSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Response controls") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    "These controls change how varied answers are. The defaults work well for most chats.",
                    style = MaterialTheme.typography.bodySmall,
                )
                // Only a model whose template honours `enable_thinking` shows this (§5 D2): on any
                // other model the switch would do nothing. Kept above the sliders so it stays on
                // screen without scrolling the dialog.
                if (supportsThinking) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Think before answering",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Switch(
                            checked = sampler.thinking,
                            onCheckedChange = { onChange(sampler.copy(thinking = it)) },
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                LabeledSlider("Variety", sampler.temperature, 0f..2f) {
                    onChange(sampler.copy(temperature = it))
                }
                LabeledSlider("Focus", sampler.topP, 0f..1f) {
                    onChange(sampler.copy(topP = it))
                }
                LabeledSlider("Repeat control", sampler.repeatPenalty, 1f..2f) {
                    onChange(sampler.copy(repeatPenalty = it))
                }
                LabeledSlider("Top-K", sampler.topK.toFloat(), 1f..100f) {
                    onChange(sampler.copy(topK = it.toInt()))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "$label: %.2f".format(value),
            modifier = Modifier.width(140.dp),
            style = MaterialTheme.typography.labelMedium,
        )
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

/** Shown while a user turn is being edited: the next send replaces it and everything after it. */
@Composable
private fun EditingBanner(onCancel: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Editing message",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun AttachmentRow(attachments: List<ChatAttachment>, onRemove: (Int) -> Unit) {
    if (attachments.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        attachments.forEachIndexed { index, attachment ->
            Box {
                Image(
                    bitmap = attachment.preview.asImageBitmap(),
                    contentDescription = "Attached image preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(6.dp)),
                )
                TextButton(
                    onClick = { onRemove(index) },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(20.dp)
                        .semantics { contentDescription = "Remove attached image" },
                ) {
                    Text("×", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun Composer(
    state: ChatUiState,
    onInputChange: (String) -> Unit,
    onPickImage: () -> Unit,
    onCameraClick: () -> Unit,
    onPasteClick: () -> Unit,
    /** Opens the file picker for a text document. */
    onPickDocument: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    var attachMenu by remember { mutableStateOf(false) }
    // Dictation through the system recogniser (`docs/08-improvement-plan.md` §4.1 C1). It runs as an
    // activity, so the app needs no RECORD_AUDIO permission; `null` hides the mic where unsupported.
    val context = LocalContext.current
    val dictation = remember(context) { recogniserIntent(context) }
    val dictate = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val spoken = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            ?.trim()
        if (!spoken.isNullOrEmpty()) {
            val prefix = if (state.input.isBlank()) "" else " "
            onInputChange(state.input + prefix + spoken)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 6.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.68f),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f),
            ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // One attach entry: a text document is always offered, the photo options only on a
                // model that can actually read images.
                Box {
                    IconButton(
                        onClick = { attachMenu = true },
                        enabled = state.loaded && !state.scanning,
                        modifier = Modifier
                            .size(42.dp)
                            .semantics { contentDescription = "Add attachment" },
                    ) {
                        Text("▧", style = MaterialTheme.typography.titleLarge)
                    }
                    DropdownMenu(
                        expanded = attachMenu,
                        onDismissRequest = { attachMenu = false },
                    ) {
                        DropdownMenuItem(
                            // The OCR model can also read a PDF, which it scans to text before the
                            // page images ever reach the chat.
                            text = { Text(if (state.isOcrModel) "Add a document or PDF" else "Add a document") },
                            enabled = state.loaded && !state.scanning,
                            onClick = {
                                attachMenu = false
                                onPickDocument()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Choose a photo") },
                            enabled = state.isVisionModel && state.loaded && !state.scanning,
                            onClick = {
                                attachMenu = false
                                onPickImage()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Take a photo") },
                            enabled = state.isVisionModel && state.loaded && !state.scanning,
                            onClick = {
                                attachMenu = false
                                onCameraClick()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Paste image") },
                            enabled = state.isVisionModel && state.loaded && !state.scanning,
                            onClick = {
                                attachMenu = false
                                onPasteClick()
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = state.input,
                    onValueChange = onInputChange,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Ask anything…") },
                    // Multi-line so a real prompt can be written on a phone; the field grows to five
                    // lines then scrolls, and Send stays the button (`docs/08-improvement-plan.md` §3.1).
                    maxLines = 5,
                    textStyle = MaterialTheme.typography.bodyLarge,
                    shape = RoundedCornerShape(16.dp),
                )
                if (dictation != null) {
                    IconButton(
                        onClick = { runCatching { dictate.launch(dictation) } },
                        modifier = Modifier.size(42.dp),
                    ) {
                        Text("🎤", style = MaterialTheme.typography.titleLarge)
                    }
                }
                if (state.generating) {
                    Button(
                        onClick = onStop,
                        modifier = Modifier.size(42.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("■") }
                } else {
                    Button(
                        onClick = onSend,
                        enabled = state.canSend,
                        modifier = Modifier.size(42.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("↑", style = MaterialTheme.typography.titleLarge) }
                }
            }
        }
    }
}

@Composable
private fun ResponseStyleDialog(
    state: ChatUiState,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Response style") },
        text = {
            Column {
                Text(
                    "Choose the kind of answer you prefer. This setting applies to this chat.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                PERSONAS.forEach { style ->
                    TextButton(
                        onClick = {
                            onSelect(style.prompt)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = style.name,
                            modifier = Modifier.fillMaxWidth(),
                            fontWeight = if (state.systemPrompt == style.prompt) {
                                FontWeight.SemiBold
                            } else {
                                FontWeight.Normal
                            },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun InstructionsDialog(
    value: String,
    onChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Extra instructions") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Optional guidance the model follows in this chat. For example: “Use short answers” or “Reply in Spanish.”",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = onChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Add instructions…") },
                    minLines = 3,
                    maxLines = 5,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

/** A fresh FileProvider URI for the camera to write into (`AndroidManifest.xml`, `res/xml/file_paths.xml`). */
private fun newCaptureUri(context: Context): Uri {
    val directory = File(context.cacheDir, "captures").apply { mkdirs() }
    val file = File(directory, "capture-${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
}

/** The image on the clipboard, if there is one; `null` when the clip holds anything else. */
private fun clipboardImageUri(context: Context): Uri? {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).uri
}

/** Puts [text] on the system clipboard; reads it back in [clipboardImageUri] via the same service. */
private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("message", text))
}

/** Pickable document types: PDFs only when the OCR model is loaded and can scan them to text. */
private fun documentTypes(ocrModel: Boolean): Array<String> =
    if (ocrModel) arrayOf("text/*", "application/pdf") else arrayOf("text/*")

/** Whether a picked file is a PDF, which is scanned to text rather than folded in verbatim. */
private fun isPdf(context: Context, uri: Uri): Boolean =
    context.contentResolver.getType(uri) == "application/pdf"

/**
 * A dictation intent when the device has an activity that handles it, else `null`
 * (`docs/08-improvement-plan.md` §4.1 C1). The recogniser runs as its own activity, so the app
 * needs no microphone permission; where none is installed the mic button is simply not shown.
 */
private fun recogniserIntent(context: Context): Intent? {
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your message")
    }
    val handlers = context.packageManager.queryIntentActivities(intent, 0)
    return intent.takeIf { handlers.isNotEmpty() }
}

/** Warning copy (`docs/06-ux-flows.md` §5). */
private fun warningMessage(code: String): String = when (code) {
    "W_UNKNOWN_QUANT" -> "Unrecognized quantization; it may not load."
    else -> code
}
