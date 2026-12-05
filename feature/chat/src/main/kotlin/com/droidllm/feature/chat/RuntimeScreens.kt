package com.droidllm.feature.chat

import android.app.ActivityManager
import android.content.Context
import android.os.Process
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
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidllm.core.model.AccelerationMode
import com.droidllm.core.model.KvCacheMode
import com.droidllm.core.model.RuntimeSettings
import kotlin.math.roundToInt

/** Slider bounds for the runtime knobs. Threads `0` means "let the engine choose". */
private const val MAX_THREADS = 12
private const val MIN_CONTEXT = 2048
private const val MAX_CONTEXT = 32768
private const val CONTEXT_STEP = 1024

/** Bounds for the optional GPU-layer cap; the load clamps it to the model's own layer count. */
private const val MIN_GPU_LAYERS = 1
private const val MAX_GPU_LAYERS = 64
private const val DEFAULT_GPU_LAYERS = 32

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
    var acceleration by remember(state.runtime) { mutableStateOf(state.runtime.acceleration) }
    var experimentalVulkan by remember(state.runtime) { mutableStateOf(state.runtime.experimentalVulkan) }
    var gpuLayers by remember(state.runtime) { mutableStateOf(state.runtime.gpuLayers) }
    var kvCache by remember(state.runtime) { mutableStateOf(state.runtime.kvCache) }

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
                text = state.selectedTarget?.displayName ?: "No model selected",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = when {
                    // A remote target has no local load-time knobs (decision: remote context is
                    // unlimited); these settings apply to the on-device models only.
                    state.isRemoteTarget -> "This model runs on the provider; these settings apply to on-device models."
                    state.loaded -> "Loaded with ${state.contextLength} tokens of context."
                    else -> "Load a model to apply these; they are read when a model loads."
                },
                style = MaterialTheme.typography.bodySmall,
            )

            // Plain notice when the device is held back for heat or battery (§4.3 C3), so a slower
            // reply is explained rather than mysterious.
            state.thermalNotice?.let { notice ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("Running reduced", style = MaterialTheme.typography.titleSmall)
                        Text(notice, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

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
                    Text("Acceleration", style = MaterialTheme.typography.labelMedium)
                    // Offloading is opt-in (`docs/08-improvement-plan.md` §2 A3): the backend is off
                    // and never selected automatically, so the choices below only mean anything once
                    // this switch is on. It is offered only on a device that reports a GPU driver.
                    if (state.hasGpuBackend) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Experimental GPU backend (Vulkan)", modifier = Modifier.weight(1f))
                            Switch(
                                checked = experimentalVulkan,
                                onCheckedChange = { experimentalVulkan = it },
                            )
                        }
                        Text(
                            text = "Off by default. This GPU driver can make the app abort rather " +
                                "than fall back, so enable it only to experiment.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AccelerationChip("Auto", AccelerationMode.AUTO, acceleration, enabled = experimentalVulkan) { acceleration = it }
                        AccelerationChip("GPU", AccelerationMode.GPU, acceleration, enabled = experimentalVulkan && state.hasGpuBackend) { acceleration = it }
                        AccelerationChip("NPU", AccelerationMode.NPU, acceleration, enabled = experimentalVulkan && state.hasNpuBackend) { acceleration = it }
                        AccelerationChip("CPU", AccelerationMode.CPU, acceleration) { acceleration = it }
                    }
                    Text(
                        text = accelerationHint(acceleration, state.hasGpuBackend, state.hasNpuBackend, experimentalVulkan),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (experimentalVulkan && acceleration != AccelerationMode.CPU) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Offload all layers", modifier = Modifier.weight(1f))
                            Switch(
                                checked = gpuLayers == null,
                                onCheckedChange = { all ->
                                    gpuLayers = if (all) null else DEFAULT_GPU_LAYERS
                                },
                            )
                        }
                        val layers = gpuLayers
                        if (layers != null) {
                            Text("Layers: $layers", style = MaterialTheme.typography.bodyMedium)
                            Slider(
                                value = layers.toFloat(),
                                onValueChange = { gpuLayers = it.roundToInt() },
                                valueRange = MIN_GPU_LAYERS.toFloat()..MAX_GPU_LAYERS.toFloat(),
                                steps = MAX_GPU_LAYERS - MIN_GPU_LAYERS - 1,
                            )
                        }
                        Text(
                            text = "The count is capped to the model's own layer count at load time.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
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

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Save memory", style = MaterialTheme.typography.labelMedium)
                    // The KV cache is what makes a long context possible; storing it at a narrower
                    // type fits far more context in the same memory (`docs/08-improvement-plan.md`
                    // §5.3 D5). Off by default, since a quantized cache trades a little quality.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        KvCacheChip("Off", KvCacheMode.F16, kvCache) { kvCache = it }
                        KvCacheChip("Q8_0", KvCacheMode.Q8_0, kvCache) { kvCache = it }
                        KvCacheChip("2-bit", KvCacheMode.PQ2_0M, kvCache) { kvCache = it }
                    }
                    Text(
                        text = kvCacheHint(kvCache),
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
                            acceleration = acceleration,
                            experimentalVulkan = experimentalVulkan,
                            gpuLayers = gpuLayers,
                            kvCache = kvCache,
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
    val context = LocalContext.current
    // A snapshot taken when the screen opens, not a live meter, so it cannot jitter while read.
    val memory = remember { readMemorySnapshot(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                title = {
                    Text(
                        text = when {
                            max > 0 -> "Context · $used / $max tokens"
                            state.isRemoteTarget -> "Context · $used tokens used"
                            else -> "Context Inspector"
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
            if (max <= 0 && !state.isRemoteTarget) {
                Text("Load a model to inspect its context window.")
                return@Column
            }

            if (max > 0) {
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
            } else {
                // A remote target declares no window (decision: remote context is unlimited), so there
                // is no bar to fill; the provider reports when a prompt grows past what it accepts.
                Text(
                    text = "This model runs on the provider and declares no context window, so there " +
                        "is no bar to fill. The figures below are from the last completed run.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatRow("Used (prompt + reply)", used.toString())
                    StatRow("Reply tokens", state.lastGeneratedTokens.toString())
                    StatRow("Speed", state.tokensPerSec?.let { "%.1f tok/s".format(it) } ?: "—")
                    StatRow("Memory in use", "${formatBytes(memory.usedBytes)} of ${formatBytes(memory.totalBytes)}")
                }
            }

            Text(
                text = "Figures are from the last completed run; the total is the whole conversation " +
                    "resent each turn.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = "Memory is this app's own footprint (loaded model included), sampled when you " +
                    "opened this screen.",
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

/** A one-off read of this app's memory footprint and the device's total RAM, both in bytes. */
private data class MemorySnapshot(val usedBytes: Long, val totalBytes: Long)

/**
 * Reads the process's proportional set size — which includes the native model weights and KV cache,
 * not just the ART heap — and the device's total RAM. Called once per screen entry so the figure is
 * a snapshot; a `0` used size is shown as "—" rather than a misleading zero.
 */
private fun readMemorySnapshot(context: Context): MemorySnapshot {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        ?: return MemorySnapshot(0L, 0L)
    val device = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
    val usedKb = runCatching {
        am.getProcessMemoryInfo(intArrayOf(Process.myPid())).firstOrNull()?.totalPss
    }.getOrNull() ?: 0
    return MemorySnapshot(usedKb.toLong() * 1024L, device.totalMem)
}

/** Human-readable bytes, e.g. "1.4 GB" or "820 MB"; "—" when the figure is unavailable. */
private fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    else -> "%.0f MB".format(bytes / (1024.0 * 1024))
}

/** One choice of the acceleration selector; [enabled] greys out a backend the device lacks. */
@Composable
private fun AccelerationChip(
    label: String,
    mode: AccelerationMode,
    selected: AccelerationMode,
    enabled: Boolean = true,
    onSelect: (AccelerationMode) -> Unit,
) {
    FilterChip(
        selected = selected == mode,
        onClick = { onSelect(mode) },
        enabled = enabled,
        label = { Text(label) },
    )
}

/** One choice of the KV-cache preset selector (`docs/08-improvement-plan.md` §5.3 D5). */
@Composable
private fun KvCacheChip(
    label: String,
    mode: KvCacheMode,
    selected: KvCacheMode,
    onSelect: (KvCacheMode) -> Unit,
) {
    FilterChip(
        selected = selected == mode,
        onClick = { onSelect(mode) },
        label = { Text(label) },
    )
}

/** One line explaining what the chosen KV-cache preset will do on the next load. */
private fun kvCacheHint(mode: KvCacheMode): String = when (mode) {
    KvCacheMode.F16 ->
        "Full precision (default). Nothing is saved, so the context costs the most memory."
    KvCacheMode.Q8_0 ->
        "Shrinks the cache at little quality cost — the safe way to fit a longer context."
    KvCacheMode.PQ2_0M ->
        "2-bit cache, the smallest; roughly doubles usable context on small-memory devices, at " +
            "some quality cost."
}

/** One line explaining what the chosen backend will do on a device with these capabilities. */
private fun accelerationHint(
    mode: AccelerationMode,
    hasGpu: Boolean,
    hasNpu: Boolean,
    experimentalVulkan: Boolean,
): String {
    if (!hasGpu && !hasNpu) {
        return "This device reports no accelerator; everything runs on the CPU."
    }
    if (!experimentalVulkan) {
        return "Offloading is off, so everything runs on the CPU. Turn on the experimental GPU " +
            "backend to try the accelerator."
    }
    return when (mode) {
        AccelerationMode.AUTO ->
            if (hasGpu) "Uses the GPU when one is available, otherwise the CPU." else "No GPU detected; runs on the CPU."
        AccelerationMode.GPU ->
            if (hasGpu) "Offloads to the GPU." else "This device reports no GPU backend; the CPU is used instead."
        AccelerationMode.NPU ->
            if (hasNpu) "Offloads to the NPU." else "This device reports no NPU backend; the CPU is used instead."
        AccelerationMode.CPU -> "Keeps everything on the CPU."
    }
}
