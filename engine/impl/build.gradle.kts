import org.gradle.api.file.RelativePath

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// The native runtime is the PrismML fork of llama.cpp (docs/05-native-build.md §1). Its sources are
// fetched as a tarball of the pinned commit into the module's build dir and wired in with CMake
// `add_subdirectory` — no submodules, so the build is reproducible from the commit SHA alone.
// Pin: tag `prism-b12368-cefef7c` (build 12368), the newest published PrismML release. Bumping it
// means re-running the native build; see docs/11-toolchain-upgrade.md for what changed and the
// on-device A/B procedure.
val llamaCppCommit = "cefef7c9d1415814ef2d00ca721ee1b8a6984d55"
val llamaCppUrl = "https://github.com/PrismML-Eng/llama.cpp/archive/$llamaCppCommit.tar.gz"

// The extraction directory is keyed by the commit SHA. Without that key a pin bump reuses the
// previous tree: the "already extracted" check below (`include/llama.h`) and the per-patch stamps all
// live inside this directory, so a new pin silently kept building the *old* sources and even
// `--rerun-tasks` compared the old engine against itself (docs/11-toolchain-upgrade.md).
val llamaCppDir = layout.buildDirectory.dir("thirdparty/llama.cpp/$llamaCppCommit")

// The LFM3/LFM3-VL port is applied to the fetched fork as a patch (docs/05-native-build.md §1). It
// adds LiquidAI's `lfm3` text arch and the `lfm3vl` vision projector on top of the pinned commit,
// which predates upstream PR #31252. Keeping it a patch avoids bumping the pin (and losing the
// PrismML quantizations) while staying reproducible from the commit SHA plus this file.
val llamaCppPatch = layout.projectDirectory.file("llamacpp-patches/lfm3.patch")

// The Unlimited-OCR-2 port (`unlimited-ocr2` text arch + `deepseekocr` vision projector) is applied
// the same way, on top of the LFM3 patch. It is applied *after* LFM3 because the two share a few
// files (`llama-arch.*`, `llama-model.cpp`, `models/models.h`, `mtmd-image.cpp`, `mtmd.cpp`); the
// order below is the one verified to apply cleanly.
val llamaCppOcr2Patch = layout.projectDirectory.file("llamacpp-patches/unlimited-ocr2.patch")

// The MiniCPM5-MoE port (`minicpm5_moe` text arch) is applied last, on top of the two patches above.
// It is ported from upstream PR #32644, which merged after the pinned commit; the graph helpers are
// adapted to the fork's signatures (the NVFP4 `*_s` weight-scale arguments).
val llamaCppMinicpm5Patch = layout.projectDirectory.file("llamacpp-patches/minicpm5-moe.patch")

// Build ggml's CPU backend once per ARM feature level and load the best one at runtime
// (docs/05-native-build.md §5). On by default for arm64-v8a; `-Pdroidllm.android.cpuVariants=false`
// falls back to a single baseline (armv8-a + NEON) build.
val cpuVariants = providers.gradleProperty("droidllm.android.cpuVariants")
    .map { it.toBoolean() }
    .orElse(true)

// Build ggml's Vulkan backend so the Adreno GPU can run the flagship low-bit models
// (docs/08-improvement-plan.md §2 A3). On by default; `-Pdroidllm.android.vulkan=false` leaves it
// out. The C++ Vulkan headers the NDK sysroot lacks come from Khronos Vulkan-Headers.
val vulkan = providers.gradleProperty("droidllm.android.vulkan")
    .map { it.toBoolean() }
    .orElse(true)

val vulkanHeadersTag = "v1.3.275"
val vulkanHeadersUrl = "https://github.com/KhronosGroup/Vulkan-Headers/archive/refs/tags/$vulkanHeadersTag.tar.gz"
val vulkanHeadersDir = layout.buildDirectory.dir("thirdparty/vulkan-headers")

val fetchLlamaCpp = tasks.register("fetchLlamaCpp") {
    description = "Downloads the pinned PrismML llama.cpp fork sources used by :engine:impl."
    group = "build"

    val destination = llamaCppDir
    val archive = layout.buildDirectory.file("thirdparty/download/llama.cpp-$llamaCppCommit.tar.gz")
    inputs.file(llamaCppPatch)
    inputs.file(llamaCppOcr2Patch)
    inputs.file(llamaCppMinicpm5Patch)
    outputs.dir(destination)

    doLast {
        val target = destination.get().asFile

        // Extract the pinned tree once. The presence of include/llama.h marks a completed download.
        if (!target.resolve("include/llama.h").isFile) {
            target.deleteRecursively()
            target.mkdirs()

            val tarball = archive.get().asFile
            tarball.parentFile.mkdirs()
            if (!tarball.isFile) {
                logger.lifecycle("Downloading $llamaCppUrl")
                uri(llamaCppUrl).toURL().openStream().use { input ->
                    tarball.outputStream().use { output -> input.copyTo(output) }
                }
            }

            copy {
                from(tarTree(resources.gzip(tarball)))
                into(target)
                // GitHub tarballs wrap the tree in a single "<repo>-<sha>/" directory.
                eachFile {
                    relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray())
                }
                includeEmptyDirs = false
            }
        }

        // Apply the port patches in order. The tree is immutable, so a stamp marks each patch as
        // applied; deleting the fetched tree (a re-fetch) also deletes the stamps, so they re-apply.
        fun applyPatch(patch: java.io.File, stampName: String) {
            val stamp = target.resolve(stampName)
            if (stamp.isFile) return
            logger.lifecycle("Applying ${patch.name} to the pinned llama.cpp fork")
            providers.exec {
                workingDir(target)
                // Without this, git finds the enclosing workspace repository and then resolves the
                // patch paths against its root, skipping every hunk as "outside the current
                // directory". The ceiling keeps git in non-repo mode, where paths are cwd-relative.
                environment("GIT_CEILING_DIRECTORIES", rootDir.absolutePath)
                // core.autocrlf=false keeps the patch's LF context lines matching the tarball.
                commandLine("git", "-c", "core.autocrlf=false", "apply", "--whitespace=nowarn",
                    patch.absolutePath)
            }.result.get().assertNormalExitValue()
            stamp.writeText("${patch.name}\n")
            // A port patch may add a new source file (e.g. `models/unlimitedocr2.cpp`), which the
            // fork only discovers through `file(GLOB models/*.cpp)` at CMake *configure* time. An
            // incremental build reuses the previous configure, so the new file never reaches
            // `build.ninja` and the link fails. Drop the CMake build dir so the next configure is
            // fresh; on a from-scratch build it does not exist and this is a no-op.
            project.projectDir.resolve(".cxx").deleteRecursively()
        }

        // Order matters: LFM3 first, then Unlimited-OCR-2, then MiniCPM5-MoE (see the patch
        // declarations above); this is the order verified to apply cleanly.
        applyPatch(llamaCppPatch.asFile, "droidllm-lfm3.patch.stamp")
        applyPatch(llamaCppOcr2Patch.asFile, "droidllm-unlimited-ocr2.patch.stamp")
        applyPatch(llamaCppMinicpm5Patch.asFile, "droidllm-minicpm5-moe.patch.stamp")
    }
}

val fetchVulkanHeaders = tasks.register("fetchVulkanHeaders") {
    description = "Downloads the Khronos Vulkan-Headers the ggml Vulkan backend needs."
    group = "build"

    val destination = vulkanHeadersDir
    val archive = layout.buildDirectory.file("thirdparty/download/Vulkan-Headers-$vulkanHeadersTag.tar.gz")
    outputs.dir(destination)

    doLast {
        val target = destination.get().asFile
        if (target.resolve("include/vulkan/vulkan.hpp").isFile) return@doLast

        target.deleteRecursively()
        target.mkdirs()

        val tarball = archive.get().asFile
        tarball.parentFile.mkdirs()
        if (!tarball.isFile) {
            logger.lifecycle("Downloading $vulkanHeadersUrl")
            uri(vulkanHeadersUrl).toURL().openStream().use { input ->
                tarball.outputStream().use { output -> input.copyTo(output) }
            }
        }

        copy {
            from(tarTree(resources.gzip(tarball)))
            into(target)
            // GitHub tarballs wrap the tree in a single "<repo>-<tag>/" directory.
            eachFile {
                relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray())
            }
            includeEmptyDirs = false
        }
    }
}

android {
    namespace = "com.droidllm.engine.impl"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 35

        // On-device tests (src/androidTest) drive the JNI engine directly, e.g. the A1 KV-cache
        // reuse spike in docs/08-improvement-plan.md §2.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // v1 ships arm64-v8a only (docs/05-native-build.md §4).
        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DLLAMA_CPP_DIR=${llamaCppDir.get().asFile.invariantSeparatorsPath}",
                    // 16 KB page-size support, required on Android 15+ (docs/05-native-build.md §3).
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    // Runtime-selected ggml CPU variants (docs/05-native-build.md §5).
                    "-DDROIDLLM_ANDROID_CPU_VARIANTS=${if (cpuVariants.get()) "ON" else "OFF"}",
                    // GPU acceleration through ggml's Vulkan backend (docs/05-native-build.md §5,
                    // docs/08-improvement-plan.md §2 A3).
                    "-DDROIDLLM_ANDROID_VULKAN=${if (vulkan.get()) "ON" else "OFF"}",
                    "-DDROIDLLM_VULKAN_HEADERS_DIR=" +
                        vulkanHeadersDir.get().asFile.resolve("include").invariantSeparatorsPath,
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

// CMake cannot configure until the fork sources exist on disk.
tasks.matching { it.name.startsWith("configureCMake") }.configureEach {
    dependsOn(fetchLlamaCpp)
    if (vulkan.get()) {
        dependsOn(fetchVulkanHeaders)
    }
}

dependencies {
    // `InferenceEngine` / `Session` / `Prompt` / `GenerateEvent` are this module's API surface.
    api(project(":engine:api"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // On-device tests that exercise the real native engine (docs/08-improvement-plan.md §2 A1).
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
