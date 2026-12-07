package com.droidllm.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.droidllm.core.model.KnownProvider
import com.droidllm.core.model.KnownProviders
import com.droidllm.core.model.RemoteProvider
import com.droidllm.data.sources.RemoteModelsClient
import com.droidllm.data.store.RemoteProviderRepository

@Composable
fun rememberProvidersViewModel(
    repository: RemoteProviderRepository,
    models: RemoteModelsClient,
): ProvidersViewModel = viewModel(factory = ProvidersViewModel.Factory(repository, models))

@Composable
fun ProvidersRoute(viewModel: ProvidersViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ProvidersScreen(
        state = state,
        onBack = onBack,
        onAdd = viewModel::openAdd,
        onEdit = viewModel::openEdit,
        onRemove = viewModel::remove,
        onRefresh = viewModel::refresh,
        onDismissMessage = viewModel::dismissMessage,
        onDismissEditor = viewModel::dismissEditor,
        onEditorName = viewModel::setEditorName,
        onEditorUrl = viewModel::setEditorUrl,
        onEditorKey = viewModel::setEditorKey,
        onTogglePresets = viewModel::togglePresets,
        onApplyPreset = viewModel::applyPreset,
        onTest = viewModel::testConnection,
        onSave = viewModel::saveEditor,
    )
}

/**
 * The dedicated Providers destination (`docs/09-remote-providers.md` §5–§6, decision R10). It is
 * either showing the provider list or the Add/Edit form; the form's simple two-mode split keeps the
 * whole flow on one route.
 */
@Composable
fun ProvidersScreen(
    state: ProvidersUiState,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (RemoteProvider) -> Unit,
    onRemove: (RemoteProvider) -> Unit,
    onRefresh: (RemoteProvider) -> Unit,
    onDismissMessage: () -> Unit,
    onDismissEditor: () -> Unit,
    onEditorName: (String) -> Unit,
    onEditorUrl: (String) -> Unit,
    onEditorKey: (String) -> Unit,
    onTogglePresets: () -> Unit,
    onApplyPreset: (KnownProvider) -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBackground)
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        val editor = state.editor
        if (editor == null) {
            ProvidersList(
                state = state,
                onBack = onBack,
                onAdd = onAdd,
                onEdit = onEdit,
                onRemove = onRemove,
                onRefresh = onRefresh,
                onDismissMessage = onDismissMessage,
            )
        } else {
            ProviderEditor(
                editor = editor,
                onBack = onDismissEditor,
                onName = onEditorName,
                onUrl = onEditorUrl,
                onKey = onEditorKey,
                onTogglePresets = onTogglePresets,
                onApplyPreset = onApplyPreset,
                onTest = onTest,
                onSave = onSave,
            )
        }
    }
}

@Composable
private fun ProvidersList(
    state: ProvidersUiState,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (RemoteProvider) -> Unit,
    onRemove: (RemoteProvider) -> Unit,
    onRefresh: (RemoteProvider) -> Unit,
    onDismissMessage: () -> Unit,
) {
    var providerToRemove by remember { mutableStateOf<RemoteProvider?>(null) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        TopBar(title = "Remote providers", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            state.error?.let { MessageBanner(it, isError = true, onDismissMessage) }
            state.notice?.let { MessageBanner(it, isError = false, onDismissMessage) }

            Text(
                text = "Chat with models hosted by a cloud or aggregator service, next to your " +
                    "on-device models. API keys are encrypted on this device and never leave it " +
                    "except to the provider you choose.",
                color = MutedText,
                fontSize = 12.sp,
            )

            PrimaryAction(label = "Add provider", enabled = true, onClick = onAdd)

            SectionLabel("Your providers", state.providers.size)
            if (state.providers.isEmpty()) {
                Panel {
                    Text(
                        text = "No providers yet. Tap Add provider, pick a service and paste your key.",
                        color = MutedText,
                        fontSize = 12.sp,
                    )
                }
            } else {
                Panel {
                    state.providers.forEachIndexed { index, provider ->
                        if (index > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(PanelStroke.copy(alpha = 0.75f)),
                            )
                        }
                        ProviderRow(
                            provider = provider,
                            modelCount = state.modelsByProvider[provider.id]?.size,
                            refreshing = state.refreshingId == provider.id,
                            onEdit = { onEdit(provider) },
                            onRefresh = { onRefresh(provider) },
                            onRemove = { providerToRemove = provider },
                        )
                    }
                }
            }
        }
    }

    providerToRemove?.let { provider ->
        AlertDialog(
            onDismissRequest = { providerToRemove = null },
            containerColor = PanelRaised,
            title = { Text("Remove ${provider.displayName}?", color = PrimaryText, fontSize = 15.sp) },
            text = {
                Text(
                    text = "Its saved key and cached model list are deleted. Your chats are kept.",
                    color = MutedText,
                    fontSize = 12.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRemove(provider)
                    providerToRemove = null
                }) {
                    Text("Remove", color = ErrorRed, fontSize = 12.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { providerToRemove = null }) {
                    Text("Cancel", color = MutedText, fontSize = 12.sp)
                }
            },
        )
    }
}

@Composable
private fun ProviderRow(
    provider: RemoteProvider,
    modelCount: Int?,
    refreshing: Boolean,
    onEdit: () -> Unit,
    onRefresh: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                provider.displayName,
                modifier = Modifier.weight(1f),
                color = PrimaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Badge(
                text = if (provider.hasKey) "Key set" else "No key",
                color = if (provider.hasKey) AccentMint else AccentAmber,
            )
        }
        Text(provider.baseUrl, color = MutedText, fontSize = 11.sp, maxLines = 1)
        Text(
            text = when {
                refreshing -> "Refreshing models…"
                modelCount == null -> "Models not fetched yet"
                modelCount == 1 -> "1 model"
                else -> "$modelCount models"
            },
            color = MutedText,
            fontSize = 11.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onRefresh, enabled = !refreshing) {
                Text("Refresh", color = AccentBlue, fontSize = 12.sp)
            }
            TextButton(onClick = onEdit) { Text("Edit", color = AccentBlue, fontSize = 12.sp) }
            TextButton(onClick = onRemove) { Text("Remove", color = ErrorRed, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun ProviderEditor(
    editor: ProviderEditorState,
    onBack: () -> Unit,
    onName: (String) -> Unit,
    onUrl: (String) -> Unit,
    onKey: (String) -> Unit,
    onTogglePresets: () -> Unit,
    onApplyPreset: (KnownProvider) -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
) {
    var reveal by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        TopBar(title = if (editor.isNew) "Add provider" else "Edit provider", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (editor.isNew) {
                SectionLabel("Choose a service", null)
                PresetPicker(
                    expanded = editor.showPresets,
                    onToggle = onTogglePresets,
                    onChoose = onApplyPreset,
                )
            }

            SectionLabel("Details", null)
            Panel {
                ProviderField(
                    label = "Display name",
                    value = editor.displayName,
                    hint = "e.g. OpenAI",
                    onChange = onName,
                )
                Spacer(Modifier.height(8.dp))
                ProviderField(
                    label = "Base URL",
                    value = editor.baseUrl,
                    hint = "https://api.openai.com/v1",
                    onChange = onUrl,
                )
                Spacer(Modifier.height(8.dp))
                ProviderField(
                    label = "API key",
                    value = editor.apiKey,
                    hint = if (editor.keyIsSet) "Leave blank to keep the saved key" else "Paste your key",
                    maskable = true,
                    reveal = reveal,
                    onToggleReveal = { reveal = !reveal },
                    onChange = onKey,
                )
                if (editor.keyIsSet) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "A key is already saved for this provider. Leaving the field blank keeps it.",
                        color = MutedText,
                        fontSize = 11.sp,
                    )
                }
            }

            editor.status?.let {
                Text(
                    it,
                    color = if (editor.statusIsError) ErrorRed else AccentMint,
                    fontSize = 12.sp,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                PrimaryAction(
                    label = if (editor.busy) "Working…" else "Save",
                    enabled = editor.canSave,
                    onClick = onSave,
                )
                TextButton(onClick = onTest, enabled = !editor.busy) {
                    Text("Test connection", color = AccentBlue, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun PresetPicker(
    expanded: Boolean,
    onToggle: () -> Unit,
    onChoose: (KnownProvider) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Popular services",
                modifier = Modifier.weight(1f),
                color = PrimaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(if (expanded) "▲" else "▼", color = MutedText, fontSize = 11.sp)
        }
        if (expanded) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(PanelStroke.copy(alpha = 0.75f)),
            )
            KnownProviders.ALL.forEach { preset ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onChoose(preset) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(preset.displayName, color = PrimaryText, fontSize = 13.sp)
                        Text(preset.baseUrl, color = MutedText, fontSize = 10.sp, maxLines = 1)
                    }
                    Text("›", color = MutedText, fontSize = 18.sp)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(PanelStroke.copy(alpha = 0.75f)),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggle)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Custom (self-hosted, LiteLLM, Ollama…)",
                    modifier = Modifier.weight(1f),
                    color = MutedText,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun ProviderField(
    label: String,
    value: String,
    hint: String,
    onChange: (String) -> Unit,
    maskable: Boolean = false,
    reveal: Boolean = false,
    onToggleReveal: () -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = MutedText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PanelRaised)
                .border(1.dp, PanelStroke, RoundedCornerShape(14.dp))
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = PrimaryText),
                visualTransformation = if (maskable && !reveal) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                decorationBox = { inner ->
                    Box {
                        if (value.isEmpty()) Text(hint, color = MutedText.copy(alpha = 0.8f), fontSize = 12.sp)
                        inner()
                    }
                },
            )
            if (maskable) {
                TextButton(onClick = onToggleReveal) {
                    Text(if (reveal) "Hide" else "Show", color = AccentBlue, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(
        text = text,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        color = color,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
            .padding(14.dp),
    ) { content() }
}

@Composable
private fun TopBar(title: String, onBack: () -> Unit) {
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
            title,
            modifier = Modifier.weight(1f),
            color = PrimaryText,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun PrimaryAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) AccentBlue else AccentBlue.copy(alpha = 0.35f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = ScreenBackground, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
