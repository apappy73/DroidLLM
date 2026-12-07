package com.droidllm.feature.library

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidllm.core.model.LocalModel
import com.droidllm.core.model.ModelState
import com.droidllm.core.model.formatBytes

@Composable
fun StorageManagerRoute(
    viewModel: LibraryViewModel,
    isModelLoaded: Boolean,
    onBack: () -> Unit,
    onBeforeRemove: (Long, () -> Unit) -> Unit,
    onBeforeExport: (Long, () -> Unit) -> Unit,
    onClearKvCache: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    StorageManagerScreen(
        state = state,
        isModelLoaded = isModelLoaded,
        onBack = onBack,
        onRemoveModel = { id -> onBeforeRemove(id) { viewModel.removeModel(id) } },
        onExportModel = { id, destination, move ->
            onBeforeExport(id) { viewModel.exportModel(id, destination, move) }
        },
        onClearKvCache = onClearKvCache,
        onVacuumDatabase = viewModel::vacuumDatabase,
        onDismissMessage = viewModel::dismissMessage,
    )
}

@Composable
fun StorageManagerScreen(
    state: LibraryUiState,
    isModelLoaded: Boolean,
    onBack: () -> Unit,
    onRemoveModel: (Long) -> Unit,
    onExportModel: (Long, Uri, Boolean) -> Unit,
    onClearKvCache: () -> Unit,
    onVacuumDatabase: () -> Unit,
    onDismissMessage: () -> Unit,
) {
    var modelToRemove by remember { mutableStateOf<LocalModel?>(null) }
    // The model and copy-vs-move choice waiting on the folder picker; `null` when no picker is open.
    var pendingExport by remember { mutableStateOf<Pair<LocalModel, Boolean>?>(null) }
    // Confirmation visibility survives a rotation rather than silently dropping the prompt.
    var showClearCacheConfirm by rememberSaveable { mutableStateOf(false) }
    var showVacuumConfirm by rememberSaveable { mutableStateOf(false) }
    val exportFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { destination ->
        val request = pendingExport
        pendingExport = null
        if (destination != null && request != null) {
            onExportModel(request.first.id, destination, request.second)
        }
    }
    val usage = state.storageUsage
    val total = usage.totalBytes

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBackground)
            // Edge-to-edge (targetSdk 35): inset the content so it clears the status and
            // navigation bars, as the chat screen's `Scaffold` does.
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onBack,
                modifier = Modifier
                    .width(52.dp)
                    .semantics { contentDescription = "Back" },
            ) {
                Text("‹", color = PrimaryText, fontSize = 27.sp)
            }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Storage Manager", color = PrimaryText, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text("${formatBytes(total)} used", color = MutedText, fontSize = 10.sp)
            }
            Spacer(Modifier.width(52.dp))
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            UsageCard(usage)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionLabel("Models")
                Spacer(Modifier.weight(1f))
                Text("${state.models.size}", color = MutedText, fontSize = 10.sp)
            }
            if (state.models.isEmpty()) {
                InfoCard("No models in the library", "Imported models and downloads will appear here.")
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(17.dp))
                        .background(PanelBackground)
                        .border(1.dp, PanelStroke, RoundedCornerShape(17.dp)),
                ) {
                    state.models.forEachIndexed { index, model ->
                        if (index > 0) androidx.compose.material3.HorizontalDivider(color = PanelStroke)
                        ModelStorageRow(
                            model = model,
                            exportBusy = state.exportingId == model.id,
                            actionsEnabled = state.exportingId == null && model.state != ModelState.DOWNLOADING,
                            onRemove = { modelToRemove = model },
                            onExport = {
                                pendingExport = model to false
                                exportFolderPicker.launch(null)
                            },
                            onMove = {
                                pendingExport = model to true
                                exportFolderPicker.launch(null)
                            },
                        )
                    }
                }
                Text(
                    "Removing an imported model only removes it from DroidLLM; the original document stays where you chose it.",
                    color = MutedText,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    modifier = Modifier.padding(horizontal = 3.dp),
                )
            }

            SectionLabel("Cleanup")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(PanelBackground)
                    .border(1.dp, PanelStroke, RoundedCornerShape(17.dp)),
            ) {
                CleanupRow(
                    icon = "▣",
                    title = "Clear KV cache",
                    subtitle = if (isModelLoaded) {
                        "Unload the active model and release RAM"
                    } else {
                        "No model is currently loaded"
                    },
                    value = if (isModelLoaded) "RAM" else "—",
                    enabled = isModelLoaded,
                    onClick = { showClearCacheConfirm = true },
                )
                androidx.compose.material3.HorizontalDivider(color = PanelStroke)
                CleanupRow(
                    icon = "▤",
                    title = "Vacuum database",
                    subtitle = "Reclaim fragmented space without deleting data",
                    value = formatBytes(usage.databaseBytes),
                    enabled = !state.maintenanceBusy,
                    busy = state.maintenanceBusy,
                    onClick = { showVacuumConfirm = true },
                )
            }
            state.error?.let { InfoCard(it, "Dismiss", error = true, onClick = onDismissMessage) }
            state.notice?.let { InfoCard(it, "Dismiss", error = false, onClick = onDismissMessage) }
        }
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

    if (showClearCacheConfirm) {
        AlertDialog(
            onDismissRequest = { showClearCacheConfirm = false },
            containerColor = PanelBackground,
            titleContentColor = PrimaryText,
            textContentColor = MutedText,
            title = { Text("Release model memory?") },
            text = {
                Text(
                    "The active model and its KV cache are held in RAM. This unloads the model too; load it again before chatting.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearCacheConfirm = false
                        onClearKvCache()
                    },
                ) { Text("Clear KV cache", color = AccentBlue) }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheConfirm = false }) { Text("Cancel", color = MutedText) }
            },
        )
    }

    if (showVacuumConfirm) {
        AlertDialog(
            onDismissRequest = { showVacuumConfirm = false },
            containerColor = PanelBackground,
            titleContentColor = PrimaryText,
            textContentColor = MutedText,
            title = { Text("Optimize database?") },
            text = { Text("This rebuilds the local database to reclaim unused space. Your models and chats are preserved.") },
            confirmButton = {
                TextButton(
                    enabled = !state.maintenanceBusy,
                    onClick = {
                        showVacuumConfirm = false
                        onVacuumDatabase()
                    },
                ) { Text("Optimize", color = AccentBlue) }
            },
            dismissButton = {
                TextButton(onClick = { showVacuumConfirm = false }) { Text("Cancel", color = MutedText) }
            },
        )
    }
}

@Composable
private fun UsageCard(usage: StorageUsage) {
    val total = usage.totalBytes
    val segments = listOf(
        Triple("Models", usage.modelsBytes, AccentBlue),
        Triple("Database", usage.databaseBytes, AccentMint),
        Triple("Cache", usage.cacheBytes, AccentAmber),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
                .clip(CircleShape)
                .background(PanelRaised),
        ) {
            if (total > 0L) {
                segments.filter { it.second > 0L }.forEach { (_, bytes, color) ->
                    Box(
                        modifier = Modifier
                            .weight(bytes.toFloat())
                            .height(14.dp)
                            .background(color),
                    )
                }
            }
        }
        segments.forEach { (label, bytes, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(color),
                )
                Text(
                    label,
                    modifier = Modifier.padding(start = 8.dp).weight(1f),
                    color = MutedText,
                    fontSize = 11.sp,
                )
                Text(formatBytes(bytes), color = PrimaryText, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Text(
            "App-managed storage. Imported SAF files stay in their original location.",
            color = MutedText.copy(alpha = 0.85f),
            fontSize = 9.sp,
            lineHeight = 13.sp,
        )
    }
}

@Composable
private fun ModelStorageRow(
    model: LocalModel,
    exportBusy: Boolean,
    actionsEnabled: Boolean,
    onRemove: () -> Unit,
    onExport: () -> Unit,
    onMove: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(PanelRaised),
                contentAlignment = Alignment.Center,
            ) {
                Text("◇", color = MutedText, fontSize = 15.sp)
            }
            // The name owns the full row width and wraps, so long names read in full rather than
            // being clipped by the Remove button.
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    model.displayName,
                    color = PrimaryText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(formatBytes(model.sizeBytes), color = MutedText, fontSize = 9.sp)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        ) {
            if (exportBusy) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AccentBlue)
            } else {
                SmallAction(label = "Export", enabled = actionsEnabled, onClick = onExport)
                SmallAction(label = "Move", enabled = actionsEnabled, onClick = onMove)
            }
            SmallAction(label = "Remove", enabled = actionsEnabled, onClick = onRemove)
        }
    }
}

@Composable
private fun CleanupRow(
    icon: String,
    title: String,
    subtitle: String,
    value: String,
    enabled: Boolean,
    busy: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(68.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(PanelRaised),
            contentAlignment = Alignment.Center,
        ) {
            Text(icon, color = MutedText, fontSize = 14.sp)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = if (enabled) PrimaryText else MutedText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = MutedText, fontSize = 9.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AccentBlue)
        } else {
            Text(value, color = if (enabled) AccentBlue else MutedText, fontSize = 10.sp)
        }
        Text("›", color = MutedText, fontSize = 18.sp)
    }
}

@Composable
private fun SmallAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(width = 76.dp, height = 48.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.height(32.dp),
            shape = RoundedCornerShape(8.dp),
            color = PanelRaised,
            border = androidx.compose.foundation.BorderStroke(1.dp, PanelStroke),
        ) {
            Box(
                modifier = Modifier.padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    color = if (enabled) PrimaryText else MutedText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        color = MutedText,
        fontSize = 10.sp,
        letterSpacing = 1.5.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
private fun InfoCard(
    title: String,
    subtitle: String,
    error: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (error) ErrorRed.copy(alpha = 0.08f) else PanelBackground)
            .border(1.dp, if (error) ErrorRed.copy(alpha = 0.25f) else PanelStroke, RoundedCornerShape(14.dp))
            .then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick))
            .padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, color = if (error) ErrorRed else PrimaryText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Text(subtitle, color = MutedText, fontSize = 10.sp)
    }
}
