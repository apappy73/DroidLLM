import org.gradle.api.file.RelativePath

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// The native runtime is the PrismML fork of llama.cpp (docs/05-native-build.md §1). Its sources are
// fetched as a tarball of the pinned commit into the module's build dir and wired in with CMake
// `add_subdirectory` — no submodules, so the build is reproducible from the commit SHA alone.
val llamaCppCommit = "d7b28968306207fd176e7ff10796ccb6be607865"
val llamaCppUrl = "https://github.com/PrismML-Eng/llama.cpp/archive/$llamaCppCommit.tar.gz"
val llamaCppDir = layout.buildDirectory.dir("thirdparty/llama.cpp")

// Build ggml's CPU backend once per ARM feature level and load the best one at runtime
// (docs/05-native-build.md §5). On by default for arm64-v8a; `-Pdroidllm.android.cpuVariants=false`
// falls back to a single baseline (armv8-a + NEON) build.
val cpuVariants = providers.gradleProperty("droidllm.android.cpuVariants")
    .map { it.toBoolean() }
    .orElse(true)

val fetchLlamaCpp = tasks.register("fetchLlamaCpp") {
    description = "Downloads the pinned PrismML llama.cpp fork sources used by :engine:impl."
    group = "build"

    val destination = llamaCppDir
    val archive = layout.buildDirectory.file("thirdparty/download/llama.cpp-$llamaCppCommit.tar.gz")
    outputs.dir(destination)

    doLast {
        val target = destination.get().asFile
        if (target.resolve("include/llama.h").isFile) return@doLast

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
}

android {
    namespace = "com.droidllm.engine.impl"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 35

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
}

dependencies {
    // `InferenceEngine` / `Session` / `Prompt` / `GenerateEvent` are this module's API surface.
    api(project(":engine:api"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
