package com.droidllm.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Settings (`docs/06-ux-flows.md` §1). Today it holds the Hugging Face token: gated repositories
 * answer 401/403 without one, so this is where the user unblocks them.
 */
@Composable
fun SettingsRoute(
    viewModel: LibraryViewModel,
    onBack: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenProviders: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SettingsScreen(
        state = state,
        onBack = onBack,
        onOpenAbout = onOpenAbout,
        onOpenProviders = onOpenProviders,
        onSaveToken = viewModel::saveHfToken,
        onWifiOnlyChange = viewModel::setWifiOnly,
        onReadAloudChange = viewModel::setReadAloud,
        onDismissMessage = viewModel::dismissMessage,
    )
}

@Composable
fun SettingsScreen(
    state: LibraryUiState,
    onBack: () -> Unit,
    onOpenAbout: () -> Unit,
    /** Opens the dedicated Providers destination (`docs/09-remote-providers.md` §5, R10). */
    onOpenProviders: () -> Unit,
    onSaveToken: (String?) -> Unit,
    /** Turns the Wi-Fi-only download gate on or off (`docs/08-improvement-plan.md` §3.3 B9). */
    onWifiOnlyChange: (Boolean) -> Unit,
    /** Turns "read replies aloud" on or off (`docs/08-improvement-plan.md` §4.1 C1). */
    onReadAloudChange: (Boolean) -> Unit,
    onDismissMessage: () -> Unit,
) {
    // A local draft seeded from the saved token, so typing never rewrites stored state.
    var draft by remember(state.hfToken) { mutableStateOf(state.hfToken.orEmpty()) }
    var reveal by remember { mutableStateOf(false) }
    val trimmed = draft.trim()
    val hasToken = !state.hfToken.isNullOrBlank()
    val changed = trimmed != state.hfToken.orEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBackground)
            // Edge-to-edge (targetSdk 35): inset the content so it clears the status and
            // navigation bars, as the chat screen's `Scaffold` does.
            .windowInsetsPadding(WindowInsets.systemBars)
            .verticalScroll(rememberScrollState()),
    ) {
        SettingsTopBar(onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            state.error?.let { MessageBanner(it, isError = true, onDismissMessage) }
            state.notice?.let { MessageBanner(it, isError = false, onDismissMessage) }

            SectionLabel("Hugging Face", null)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(PanelBackground)
                    .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Access token",
                        modifier = Modifier.weight(1f),
                        color = PrimaryText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (hasToken) "Set" else "Not set",
                        color = if (hasToken) AccentMint else MutedText,
                        fontSize = 11.sp,
                    )
                }
                TokenField(
                    value = draft,
                    reveal = reveal,
                    onValueChange = { draft = it },
                    onToggleReveal = { reveal = !reveal },
                )
                Text(
                    text = "Needed for gated repositories. It is sent to Hugging Face as a bearer " +
                        "token and stored on this device only.",
                    color = MutedText,
                    fontSize = 11.sp,
                )
                Text(
                    text = "A gated model also needs its licence accepted on huggingface.co while " +
                        "signed in as the token's account.",
                    color = MutedText,
                    fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PrimaryAction(
                        label = "Save token",
                        enabled = changed && trimmed.isNotEmpty(),
                    ) { onSaveToken(trimmed) }
                    if (hasToken) {
                        TextButton(onClick = {
                            draft = ""
                            onSaveToken(null)
                        }) {
                            Text("Clear", color = MutedText, fontSize = 12.sp)
                        }
                    }
                }
            }

            Text(
                text = "Create a read token at huggingface.co → Settings → Access tokens.",
                color = MutedText,
                fontSize = 11.sp,
            )

            SectionLabel("Downloads", null)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(PanelBackground)
                    .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            "Download over Wi-Fi only",
                            color = PrimaryText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Wait for Wi-Fi before a transfer starts, so a multi-gigabyte model " +
                                "never spends mobile data. A download already running is left alone.",
                            color = MutedText,
                            fontSize = 11.sp,
                        )
                    }
                    Switch(
                        checked = state.wifiOnly,
                        onCheckedChange = onWifiOnlyChange,
                        colors = SwitchDefaults.colors(checkedTrackColor = AccentMint),
                    )
                }
            }

            SectionLabel("Reading aloud", null)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(PanelBackground)
                    .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            "Read replies aloud",
                            color = PrimaryText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Speak each finished answer using your device's built-in voice. Uses no " +
                                "extra storage and stays silent where speech is not installed.",
                            color = MutedText,
                            fontSize = 11.sp,
                        )
                    }
                    Switch(
                        checked = state.readAloud,
                        onCheckedChange = onReadAloudChange,
                        colors = SwitchDefaults.colors(checkedTrackColor = AccentMint),
                    )
                }
            }

            SectionLabel("Remote models", null)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(PanelBackground)
                    .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
                    .clickable(onClick = onOpenProviders)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        "Remote providers",
                        color = PrimaryText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Chat with cloud models. Add a service and paste its API key.",
                        color = MutedText,
                        fontSize = 11.sp,
                    )
                }
                Text("›", color = MutedText, fontSize = 20.sp)
            }

            SectionLabel("About", null)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(17.dp))
                    .background(PanelBackground)
                    .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
                    .clickable(onClick = onOpenAbout)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        "About DroidLLM",
                        color = PrimaryText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Version, device and libraries",
                        color = MutedText,
                        fontSize = 11.sp,
                    )
                }
                Text("›", color = MutedText, fontSize = 20.sp)
            }
        }
    }
}

@Composable
private fun SettingsTopBar(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack, modifier = Modifier.widthIn(min = 48.dp)) {
            Text("‹", color = PrimaryText, fontSize = 27.sp, lineHeight = 28.sp)
        }
        Text(
            "Settings",
            modifier = Modifier.weight(1f),
            color = PrimaryText,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            maxLines = 1,
        )
    }
}

/** A masked single-line field: the token is long and never needs to be readable while typing. */
@Composable
private fun TokenField(
    value: String,
    reveal: Boolean,
    onValueChange: (String) -> Unit,
    onToggleReveal: () -> Unit,
) {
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
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall.copy(color = PrimaryText),
            visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text("hf_…", color = MutedText.copy(alpha = 0.8f), fontSize = 12.sp)
                    }
                    inner()
                }
            },
        )
        TextButton(onClick = onToggleReveal) {
            Text(if (reveal) "Hide" else "Show", color = AccentBlue, fontSize = 11.sp)
        }
    }
}

@Composable
private fun PrimaryAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) AccentBlue else AccentBlue.copy(alpha = 0.35f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = ScreenBackground, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
