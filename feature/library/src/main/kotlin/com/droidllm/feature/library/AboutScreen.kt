package com.droidllm.feature.library

import android.content.Context
import android.os.Build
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * About (`docs/06-ux-flows.md` §1). Reports what is running where: the app build, the Android and
 * hardware it is installed on, the engine and libraries this build links against, and the
 * open-source licenses they ship under.
 */
@Composable
fun AboutRoute(onBack: () -> Unit, onOpenLicenses: () -> Unit) {
    val context = LocalContext.current
    // The version and device facts cannot change while the process lives, so read them once.
    val info = remember { readAboutInfo(context) }
    AboutScreen(info = info, onBack = onBack, onOpenLicenses = onOpenLicenses)
}

@Composable
internal fun AboutScreen(info: AboutInfo, onBack: () -> Unit, onOpenLicenses: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ScreenBackground)
            // Edge-to-edge (targetSdk 35): inset the content so it clears the status and
            // navigation bars, as the chat screen's `Scaffold` does.
            .windowInsetsPadding(WindowInsets.systemBars)
            .verticalScroll(rememberScrollState()),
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
                    .widthIn(min = 48.dp)
                    .semantics { contentDescription = "Back" },
            ) {
                Text("‹", color = PrimaryText, fontSize = 27.sp, lineHeight = 28.sp)
            }
            Text(
                "About",
                modifier = Modifier.weight(1f),
                color = PrimaryText,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                maxLines = 1,
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HeaderCard(info)

            SectionLabel("System", null)
            InfoCard {
                InfoRow("Android", "${info.androidRelease} (API ${info.sdkInt})")
                HorizontalDivider(color = PanelStroke)
                InfoRow("Device", info.device)
                HorizontalDivider(color = PanelStroke)
                InfoRow("Architecture", info.abi)
            }

            SectionLabel("Built with", null)
            InfoCard {
                info.libraries.forEachIndexed { index, library ->
                    if (index > 0) HorizontalDivider(color = PanelStroke)
                    InfoRow(library.name, library.version)
                }
            }

            SectionLabel("Open source", null)
            InfoCard {
                info.licenses.forEachIndexed { index, license ->
                    if (index > 0) HorizontalDivider(color = PanelStroke)
                    InfoRow(license.name, license.license)
                }
                HorizontalDivider(color = PanelStroke)
                Text(
                    "llama.cpp and ggml are © 2023–2026 The ggml authors, used under the MIT " +
                        "license; all other components are used under the Apache License 2.0.",
                    modifier = Modifier.padding(vertical = 11.dp),
                    color = MutedText,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                )
                HorizontalDivider(color = PanelStroke)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button, onClick = onOpenLicenses)
                        .padding(vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Full license texts",
                        modifier = Modifier.weight(1f),
                        color = PrimaryText,
                        fontSize = 13.sp,
                    )
                    Text("›", color = MutedText, fontSize = 16.sp)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("© 2026 PAPPY", color = MutedText, fontSize = 11.sp)
                Text("DroidLLM · on-device inference", color = MutedText.copy(alpha = 0.7f), fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun HeaderCard(info: AboutInfo) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .width(52.dp)
                .height(52.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(AccentBlue),
            contentAlignment = Alignment.Center,
        ) {
            Text("D", color = ScreenBackground, fontWeight = FontWeight.Bold, fontSize = 24.sp)
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text("DroidLLM", color = PrimaryText, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            Text("On-device inference", color = MutedText, fontSize = 11.sp)
            VersionChip("${info.versionName} (${info.versionCode})")
        }
    }
}

@Composable
private fun VersionChip(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(PanelRaised)
            .border(1.dp, PanelStroke, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(text, color = AccentMint, fontSize = 10.sp)
    }
}

/** A bordered panel that mirrors the repository, storage and settings cards. */
@Composable
private fun InfoCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(17.dp))
            .background(PanelBackground)
            .border(1.dp, PanelStroke, RoundedCornerShape(17.dp))
            .padding(horizontal = 14.dp, vertical = 4.dp),
    ) {
        content()
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            color = PrimaryText,
            fontSize = 13.sp,
        )
        Text(
            value,
            color = MutedText,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** Everything the About screen reports. Device facts are read from the framework at runtime. */
internal data class AboutInfo(
    val versionName: String,
    val versionCode: Long,
    val androidRelease: String,
    val sdkInt: Int,
    val device: String,
    val abi: String,
    val libraries: List<LibraryEntry>,
    val licenses: List<LicenseEntry>,
)

internal data class LibraryEntry(val name: String, val version: String)

/** An open-source project bundled in the shipped binary, with the license it is used under. */
internal data class LicenseEntry(val name: String, val license: String)

/**
 * The engine and libraries this build links against. Version values mirror
 * `gradle/libs.versions.toml`; the native pair is pinned in `engine/impl/build.gradle.kts`. Update
 * this list when a dependency is bumped.
 */
private val Libraries = listOf(
    LibraryEntry("llama.cpp (PrismML fork)", "41c86f7"),
    LibraryEntry("ggml · CPU + Vulkan", "bundled"),
    LibraryEntry("Vulkan-Headers", "1.3.275"),
    LibraryEntry("Kotlin", "2.2.0"),
    LibraryEntry("Jetpack Compose", "1.7.6"),
    LibraryEntry("Material 3", "1.3.1"),
    LibraryEntry("Navigation Compose", "2.8.5"),
    LibraryEntry("Lifecycle", "2.8.7"),
    LibraryEntry("Room", "2.7.2"),
    LibraryEntry("OkHttp", "4.12.1"),
    LibraryEntry("kotlinx.serialization", "1.9.0"),
    LibraryEntry("kotlinx.coroutines", "1.10.2"),
)

/**
 * The licenses of the open-source projects bundled in the shipped binary. The native engine
 * (llama.cpp's fork and ggml) is MIT; the Android, Kotlin and HTTP runtime pieces are Apache-2.0.
 * Kept in step with [Libraries] — add an entry when a bundled dependency changes license.
 */
private val Licenses = listOf(
    LicenseEntry("llama.cpp (PrismML fork)", "MIT"),
    LicenseEntry("ggml · CPU + Vulkan", "MIT"),
    LicenseEntry("Vulkan-Headers", "Apache-2.0"),
    LicenseEntry("Kotlin & kotlinx", "Apache-2.0"),
    LicenseEntry("AndroidX, Compose & Material 3", "Apache-2.0"),
    LicenseEntry("OkHttp", "Apache-2.0"),
)

private fun readAboutInfo(context: Context): AboutInfo {
    val pkg = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0)
    }.getOrNull()
    return AboutInfo(
        versionName = pkg?.versionName ?: "unknown",
        versionCode = pkg?.longVersionCode ?: 0L,
        androidRelease = Build.VERSION.RELEASE,
        sdkInt = Build.VERSION.SDK_INT,
        device = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
        libraries = Libraries,
        licenses = Licenses,
    )
}
