# DroidLLM

An on-device **GGUF inference runtime for Android**, built with Kotlin and a native
[llama.cpp](https://github.com/ggml-org/llama.cpp) engine. DroidLLM discovers, downloads, imports and
runs GGUF language models **locally on the phone** — text or vision — and automatically figures out
how to load a model from its metadata, so the user only ever picks a model, never an engine.

It also ships an optional **remote backend** so the same chat can talk to OpenAI-compatible services
(LiteLLM, Ollama, LM Studio, vLLM, OpenRouter, …).

- **Platform:** Android 15+ (min/target SDK 35), `arm64-v8a`
- **Language:** Kotlin 2.2 · C++ (JNI) · Jetpack Compose
- **Engine:** llama.cpp (pinned fork) + `libmtmd`, via CMake/NDK

---

## Features

### Model sources
- **Hugging Face** and **ModelScope** browsing, with optional gated-repo access tokens.
- **Local file import** through the Storage Access Framework — content URIs are read by passing a
  file descriptor into JNI, so no broad storage permission is needed.
- **Split / sharded GGUF** detection and grouping into one logical model.
- Resumable, integrity-checked downloads run in a foreground service, with an optional Wi-Fi-only gate.

### Automatic engine selection
- A **pure-Kotlin GGUF metadata parser** reads architecture, quantization types, chat template, context
  length and projector presence without loading the weights.
- A **router** classifies a model as text or vision, gates unsupported vision projectors with a clear
  message, and validates projector↔language-model pairing before load.

### On-device inference
- Single native build exposing `TextEngine` and `VisionEngine` behind one `InferenceEngine` API.
- Streaming tokens with cooperative cancellation, a memory estimator that runs before download, and
  graceful, plain-language failure surfaces.
- KV-cache reuse and quantized cache presets; runtime-selected CPU kernels and experimental GPU
  (Vulkan) offload; optional speculative decoding where the model supports it; thermal monitoring.

### Multimodal chat
- Compose chat: streaming responses with collapsible reasoning, image / document / PDF
  attachments with OCR, read-aloud, edit-and-retry, and usage stats.
- Shared conversation history across local and remote backends.

### Remote providers
- Add OpenAI-compatible providers from a preset catalog or manually; credentials are stored in the
  Android Keystore. TLS is enforced everywhere except loopback hosts.

---

## Architecture

Multi-module Gradle project; each layer may depend only on the layers below it.

| Module | Type | Responsibility |
|---|---|---|
| `:app` | Android app | Navigation, DI wiring, foreground services |
| `:core:model` | Kotlin/JVM | Domain types (`LocalModel`, `GgufInfo`, `EnginePlan`, conversations, prompts, errors) |
| `:core:gguf` | Kotlin/JVM | GGUF header / metadata / tensor-table parser (no Android dependency) |
| `:data:store` | Android lib | Room entities/DAOs, model library, pairing, chat history, settings, secret store |
| `:data:sources` | Android lib | Hugging Face / ModelScope / local-file sources, downloader |
| `:engine:api` | Kotlin/JVM | `InferenceEngine`, `Session`, prompts, `GenerateEvent`, `EngineError` |
| `:engine:impl` | Android lib | JNI bindings to the native engine (`TextEngine`, `VisionEngine`) |
| `:engine:remote` | Android lib | OpenAI-compatible remote chat backend |
| `:feature:chat` | Android lib | Chat, history, attachments, runtime settings, speech |
| `:feature:library` | Android lib | Model repository, local library, storage manager, providers, settings |

Data flows: **source → parser → store → router → engine → `Flow<GenerateEvent>` → UI**.

---

## Tech stack

| Area | Choice |
|---|---|
| Language / UI | Kotlin 2.2, Jetpack Compose (Material 3), Navigation Compose |
| Async / data | Kotlin Coroutines, kotlinx.serialization, OkHttp |
| Persistence | Room 2.7 (+ KSP), Android Keystore-backed secret store |
| Native | C++/JNI, llama.cpp (pinned fork) + `libmtmd`, CMake 3.31, NDK r28, Ninja |
| Acceleration | Runtime CPU kernel variants · experimental Vulkan GPU offload |
| Build | Gradle 8.13 (wrapper), AGP 8.9, JVM 17, `compileSdk`/`minSdk`/`targetSdk` 35 |
| Tests | JUnit 5 (JVM modules), Robolectric, MockWebServer, AndroidX instrumented tests |

---

## Building

### Prerequisites
- Android Studio with **JDK 17**
- Android SDK **35** and NDK **28.2.13676358**
- **CMake 3.31.6** and **Ninja**
- `git` on `PATH` (the native build applies port patches with `git apply`)
- Network access on first build (the pinned engine sources and Vulkan headers are fetched and cached)

### Commands

```bash
# Debug APK
./gradlew :app:assembleDebug

# Unit tests
./gradlew test

# Release APK (R8 minification, resource + native symbol stripping)
./gradlew :app:assembleRelease
```

Native build options (see `:engine:impl`):

```bash
./gradlew :app:assembleDebug -Pdroidllm.android.vulkan=false        # skip the Vulkan backend
./gradlew :app:assembleDebug -Pdroidllm.android.cpuVariants=false   # single baseline CPU build
```

> The release variant currently signs with the local Android **debug** keystore so builds stay
> installable; swap in a production keystore before distributing.

---

## Requirements

- An **arm64-v8a** device running **Android 15 (API 35)** or newer.
- Enough RAM for the target model — DroidLLM shows an estimated footprint before downloading and
  recommends smaller models on constrained devices.

---

## Status

Early development (`0.1.0`). The source layer, GGUF parser, local store, engine router, native text
and vision engines, on-device chat, and the remote-provider backend are implemented and tested;
release hardening is in progress.

## License

No license file is included yet. Licensing is being finalized before public distribution.
