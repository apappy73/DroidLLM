package com.droidllm.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidllm.core.model.RuntimeSettings
import kotlin.math.roundToInt

/** Slider bounds for the runtime knobs. Threads `0` means "let the engine choose". */
private const val MAX_THREADS = 12
private const val MIN_CONTEXT = 2048
private const val MAX_CONTEXT = 32768
private const val CONTEXT_STEP = 1024

/** The chat, runtime and context screens share one ViewModel (`docs/06-ux-flows.md` §1). */
@Composable
fun RuntimeRoute(viewModel: ChatViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    RuntimeSettingsScreen(state = state, onBack = onBack, onApply = viewModel::applyRuntimeSettings)
}

@Composable
fun ContextRoute(viewModel: ChatViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ContextInspectorScreen(state = state, onBack = onBack)
}

/**
 * Runtime settings (`docs/06-ux-flows.md` §4): the load-time knobs — decode threads and context
 * window. Edits are held locally and only applied on **Apply**, because applying reloads the model.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuntimeSettingsScreen(
    state: ChatUiState,
    onBack: () -> Unit,
    onApply: (RuntimeSettings) -> Unit,
) {
    // A local draft, seeded from the saved settings, so dragging a slider doesn't reload the model.
    var threads by remember(state.runtime) { mutableStateOf(state.runtime.nThreads ?: 0) }
    var autoContext by remember(state.runtime) { mutableStateOf(state.runtime.contextLength == null) }
    var context by remember(state.runtime) {
        mutableFloatStateOf((state.runtime.contextLength ?: MAX_CONTEXT).toFloat())
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                title = { Text("Runtime Settings") },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = state.selectedModel?.displayName ?: "No model selected",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (state.loaded) {
                    "Loaded with ${state.contextLength} tokens of context."
                } else {
                    "Load a model to apply these; they are read when a model loads."
                },
                style = MaterialTheme.typography.bodySmall,
            )

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Backend", style = MaterialTheme.typography.labelMedium)
                    Text(
                        text = if (threads == 0) "Threads: Auto" else "Threads: $threads",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Slider(
                        value = threads.toFloat(),
                        onValueChange = { threads = it.roundToInt() },
                        valueRange = 0f..MAX_THREADS.toFloat(),
                        steps = MAX_THREADS - 1,
                    )
                    Text(
                        text = "0 uses the engine's performance-core default.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Context", style = MaterialTheme.typography.labelMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Use the model's default", modifier = Modifier.weight(1f))
                        Switch(checked = autoContext, onCheckedChange = { autoContext = it })
                    }
                    if (!autoContext) {
                        Text(
                            text = "Context length: ${context.roundToInt()} tokens",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Slider(
                            value = context,
                            onValueChange = { context = it },
                            valueRange = MIN_CONTEXT.toFloat()..MAX_CONTEXT.toFloat(),
                            steps = (MAX_CONTEXT - MIN_CONTEXT) / CONTEXT_STEP - 1,
                        )
                    }
                    Text(
                        text = "A larger context costs memory linearly and is clamped to what the " +
                            "device can hold.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Button(
                onClick = {
                    onApply(
                        RuntimeSettings(
                            nThreads = threads.takeIf { it > 0 },
                            contextLength = if (autoContext) null else context.roundToInt(),
                        ),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.loaded) "Apply & reload" else "Save")
            }
        }
    }
}

/**
 * Context inspector (`docs/06-ux-flows.md` §4): how much of the loaded model's context window the
 * last run used. Token counts come from the engine's stats event, since the app cannot tokenize on
 * its own (`docs/04-engine-api.md` §4).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContextInspectorScreen(state: ChatUiState, onBack: () -> Unit) {
    val max = state.contextLength
    val used = state.contextUsed.coerceAtMost(max)

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                title = {
                    Text(
                        text = if (max > 0) {
                            "Context · $used / $max tokens"
                        } else {
                            "Context Inspector"
                        },
                    )
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (max <= 0) {
                Text("Load a model to inspect its context window.")
                return@Column
            }

            val fraction = (used.toFloat() / max).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
            Text(
                text = "${(fraction * 100).roundToInt()}% used · ${max - used} tokens free",
                style = MaterialTheme.typography.bodyMedium,
            )

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatRow("Used (prompt + reply)", used.toString())
                    StatRow("Reply tokens", state.lastGeneratedTokens.toString())
                    StatRow("Speed", state.tokensPerSec?.let { "%.1f tok/s".format(it) } ?: "—")
                }
            }

            Text(
                text = "Figures are from the last completed run; the total is the whole conversation " +
                    "resent each turn.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.width(200.dp), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
